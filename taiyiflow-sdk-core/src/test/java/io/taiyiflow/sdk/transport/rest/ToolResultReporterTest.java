package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.transport.envelope.ApprovalRule;
import io.taiyiflow.sdk.transport.envelope.SuspendMetadata;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.envelope.ToolSuspendPayload;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolResultReporterTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void postsBackendContractAndRetriesThreeTimes() throws Exception {
        StubRestClient restClient = new StubRestClient();
        restClient.failuresBeforeSuccess = 3;
        ToolResultReporter reporter = new ToolResultReporter(restClient, 3, Duration.ofMillis(1));
        ToolCall call = call();
        ToolResult result = ToolResult.success("call-1", mapper.readTree("{\"content\":\"done\"}"));

        reporter.report(call, result);

        assertEquals(4, restClient.calls);
        assertEquals("/api/v1/agents/client/call/result", restClient.path);
        JsonNode body = restClient.body;
        assertEquals("flow-1", body.get("flow_id").asText());
        assertEquals("session-1", body.get("session_id").asText());
        assertEquals("message-1", body.get("message_id").asText());
        assertEquals("run-1", body.get("run_id").asText());
        assertEquals("call-1", body.get("call_id").asText());
        assertTrue(body.get("success").asBoolean());
        assertEquals("done", body.get("result").get("content").asText());
        assertTrue(body.get("error_message").isNull());
    }

    @Test
    void postsErrorMessageAndThrowsAfterRetryBudget() {
        StubRestClient restClient = new StubRestClient();
        restClient.failuresBeforeSuccess = 4;
        ToolResultReporter reporter = new ToolResultReporter(restClient, 3, Duration.ofMillis(1));

        assertThrows(ToolResultReporter.ToolResultReportException.class,
                () -> reporter.report(call(), ToolResult.error("call-1", "denied")));

        assertEquals(4, restClient.calls);
        assertTrue(restClient.body.get("result").isNull());
        assertEquals("denied", restClient.body.get("error_message").asText());
    }

    @Test
    void postsSuspendDeclarationWithoutSuccessResultError() throws Exception {
        StubRestClient restClient = new StubRestClient();
        ToolResultReporter reporter = new ToolResultReporter(restClient, 0, Duration.ofMillis(1));
        ToolSuspendPayload suspend = SuspendMetadata.create()
                .correlationId("order-42")
                .resultToken("provider-secret")
                .approvers("100000")
                .approval(ApprovalRule.any())
                .toPayload("等待审批", null);

        reporter.report(call(), ToolResult.suspend("call-1", suspend));

        assertEquals(1, restClient.calls);
        assertEquals("/api/v1/agents/client/call/result", restClient.path);
        JsonNode body = restClient.body;
        // Backend MCPClientCallResult: suspend present → success/result/error_message omitted.
        assertFalse(body.has("success"));
        assertFalse(body.has("result"));
        assertFalse(body.has("error_message"));
        JsonNode suspendNode = body.get("suspend");
        assertEquals("等待审批", suspendNode.get("response").asText());
        assertEquals("order-42", suspendNode.get("result").get("correlation_id").asText());
        assertEquals("provider-secret", suspendNode.get("result").get("result_token").asText());
        assertFalse(suspendNode.has("deadline"));
    }

    @Test
    void suspendDeadlineSerializedAsIsoOffset() {
        ToolSuspendPayload suspend = new ToolSuspendPayload(null, null,
                java.time.OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, java.time.ZoneOffset.ofHours(8)));
        ObjectNode payload = ToolResultReporter.buildPayload(call(), ToolResult.suspend("call-1", suspend));
        assertEquals("2026-12-01T09:00:00+08:00", payload.get("suspend").get("deadline").asText());
        assertFalse(payload.get("suspend").has("result"));
        assertFalse(payload.get("suspend").has("response"));
    }

    @Test
    void invalidSuspendPayload400IsDeadLetteredWithBackendCodeVisible() {
        StubRestClient restClient = new StubRestClient();
        restClient.rejectWith = new RestClient.RestException(400,
                "{\"detail\":{\"code\":\"invalid_suspend_payload\",\"message\":\"审批人数 65 超过上限 64\"}}");
        ToolResultReporter reporter = new ToolResultReporter(restClient, 3, Duration.ofMillis(1));

        ToolResultReporter.ToolResultReportException thrown = assertThrows(
                ToolResultReporter.ToolResultReportException.class,
                () -> reporter.report(call(), ToolResult.suspend("call-1",
                        new ToolSuspendPayload(null, "x", null))));

        // Deterministic 400: no retry storm; the structured backend code stays inspectable.
        assertEquals(1, restClient.calls);
        RestClient.RestException rest = (RestClient.RestException) thrown.getCause();
        assertEquals(400, rest.getStatusCode());
        assertEquals("invalid_suspend_payload", rest.getDetailCode());
    }

    @Test
    void invalidApprovalRule400IsDeadLetteredWithBackendCodeVisible() {
        StubRestClient restClient = new StubRestClient();
        restClient.rejectWith = new RestClient.RestException(400,
                "{\"detail\":{\"code\":\"invalid_approval_rule\",\"message\":\"会签规则不合法\"}}");
        ToolResultReporter reporter = new ToolResultReporter(restClient, 3, Duration.ofMillis(1));

        ToolResultReporter.ToolResultReportException thrown = assertThrows(
                ToolResultReporter.ToolResultReportException.class,
                () -> reporter.report(call(), ToolResult.suspend("call-1",
                        new ToolSuspendPayload(null, "x", null))));

        assertEquals(1, restClient.calls);
        assertEquals("invalid_approval_rule",
                ((RestClient.RestException) thrown.getCause()).getDetailCode());
    }

    private ToolCall call() {
        ToolCall call = new ToolCall("call-1", "tool", mapper.createObjectNode());
        call.setFlowId("flow-1");
        call.setSessionId("session-1");
        call.setRunId("run-1");
        call.setMessageId("message-1");
        return call;
    }

    private static final class StubRestClient extends RestClient {
        private int failuresBeforeSuccess;
        private int calls;
        private String path;
        private JsonNode body;
        private RestException rejectWith;

        private StubRestClient() {
            super("http://localhost", "key", Duration.ofSeconds(1));
        }

        @Override
        public JsonNode post(String path, JsonNode body) throws Exception {
            calls++;
            this.path = path;
            this.body = body.deepCopy();
            if (rejectWith != null) {
                throw rejectWith;
            }
            if (calls <= failuresBeforeSuccess) {
                throw new IOException("offline");
            }
            return new ObjectMapper().createObjectNode().put("code", 0);
        }
    }
}
