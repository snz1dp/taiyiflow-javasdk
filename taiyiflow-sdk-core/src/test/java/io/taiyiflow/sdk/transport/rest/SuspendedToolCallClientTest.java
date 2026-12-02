package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire-contract comparison against backend api/v1/schemas.py:1541–1601
 * (SuspendedToolResultItem / SubmitRequest / SubmitResponse / SuspendedToolCallResponse /
 * DecisionRequest / DecisionResponse) and api/v1/endpoints.py:475–585 routes.
 */
class SuspendedToolCallClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SUBMIT_RESPONSE = "{\"checkpoint_id\":\"cp-1\",\"run_id\":\"run-1\","
            + "\"session_id\":\"session-1\",\"status\":\"ready\",\"changed\":true,\"ready\":true,"
            + "\"waiting_call_ids\":[],\"uncertain_call_ids\":[]}";

    private static final String WAITING_CALL = "{\"run_id\":\"run-1\",\"call_id\":\"call-1\","
            + "\"session_id\":\"session-1\",\"session_title\":\"报销审批会话\",\"flow_id\":\"flow-1\","
            + "\"tool_name\":\"approve_payment\","
            + "\"requester_user_id\":\"u9\",\"requester_name\":\"张三\",\"requester_kind\":\"agentbot\","
            + "\"status\":\"waiting\",\"correlation_id\":\"corr-1\","
            + "\"result\":{\"amount\":100},\"response\":\"等待审批\","
            + "\"suspended_at\":\"2026-11-30T12:00:00+08:00\",\"deadline\":\"2026-12-01T12:00:00+08:00\","
            + "\"approver_user_ids\":[\"u1\",\"u2\"],"
            + "\"approval\":{\"mode\":\"quorum\",\"min\":2,\"reject_min\":1},\"notify\":true,"
            + "\"tally\":{\"approved_by\":[\"u1\"],\"rejected_by\":[],\"pending\":[\"u2\"],"
            + "\"approve_threshold\":2,\"reject_min\":1,\"outcome\":\"pending\",\"reason\":null}}";

    @Test
    void submitResultsPostsBackendContractAndParsesResponse() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/sessions/session-1/tool-results", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, SUBMIT_RESPONSE);
        });
        server.start();
        try {
            SuspendedToolCallClient client = client(server);
            SubmitRequest request = new SubmitRequest("sub-1", "run-1", null, List.of(
                    SubmitItem.success("call-1", null, MAPPER.createObjectNode().put("approved", true)),
                    SubmitItem.byCorrelationId("corr-2", false, null, "审批未通过")));
            SubmitResult result = client.submitResults("session-1", request);

            assertEquals("cp-1", result.checkpointId());
            assertEquals("ready", result.status());
            assertTrue(result.changed());
            assertTrue(result.ready());
            assertEquals(List.of(), result.waitingCallIds());
            assertEquals("Bearer key", auth.get());

            JsonNode wire = MAPPER.readTree(body.get());
            assertEquals("sub-1", wire.get("submission_id").asText());
            assertEquals("run-1", wire.get("run_id").asText());
            assertFalse(wire.has("correlation_id"));
            JsonNode first = wire.get("tool_results").get(0);
            assertEquals("call-1", first.get("call_id").asText());
            assertTrue(first.get("success").asBoolean());
            assertTrue(first.get("result").get("approved").asBoolean());
            assertFalse(first.has("run_id"));
            assertFalse(first.has("error"));
            JsonNode second = wire.get("tool_results").get(1);
            assertEquals("corr-2", second.get("correlation_id").asText());
            assertFalse(second.get("success").asBoolean());
            assertEquals("审批未通过", second.get("error").asText());
            assertFalse(second.has("call_id"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void listWaitingSendsPagedQueryAndParsesTally() throws Exception {
        List<String> queries = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/tool-calls/waiting", exchange -> {
            queries.add(exchange.getRequestURI().getRawQuery());
            respond(exchange, 200, "[" + WAITING_CALL + "]");
        });
        server.start();
        try {
            List<SuspendedToolCall> calls = client(server).listWaiting(50, 10);
            assertEquals(1, calls.size());
            SuspendedToolCall call = calls.get(0);
            assertEquals("call-1", call.callId());
            assertEquals("corr-1", call.correlationId());
            // D-SUSPEND-FIELDS (D3=A): backend 839f34b7ed display fields pass through.
            assertEquals("报销审批会话", call.sessionTitle());
            assertEquals("u9", call.requesterUserId());
            assertEquals("张三", call.requesterName());
            assertEquals("agentbot", call.requesterKind());
            assertTrue(call.isWaiting());
            assertEquals("quorum", call.approvalMode());
            assertEquals(List.of("u1", "u2"), call.approverUserIds());
            assertTrue(call.notifyEnabled());
            assertEquals(100, call.result().get("amount").asInt());
            assertEquals(List.of("u1"), call.tally().getApprovedBy());
            assertEquals(List.of("u2"), call.tally().getPending());
            assertEquals(2, call.tally().getApproveThreshold());
            assertEquals("pending", call.tally().getOutcome());
            assertNull(call.tally().getReason());

            Map<String, String> query = parseQuery(queries.get(0));
            assertEquals("50", query.get("limit"));
            assertEquals("10", query.get("offset"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void getUsesEscapedPathSegments() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/tool-calls/", exchange -> {
            path.set(exchange.getRequestURI().getRawPath());
            respond(exchange, 200, WAITING_CALL);
        });
        server.start();
        try {
            SuspendedToolCall call = client(server).get("run 1", "call/1");
            assertEquals("call-1", call.callId());
            assertEquals("/api/v1/run/tool-calls/run%201/call%2F1", path.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void castDecisionPostsVoteContract() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/tool-calls/run-1/call-1/decisions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"decision\":\"approve\",\"outcome\":\"approved\","
                    + "\"tally\":{\"approved_by\":[\"u1\",\"u2\"],\"rejected_by\":[],\"pending\":[],"
                    + "\"approve_threshold\":2,\"reject_min\":1,\"outcome\":\"approved\",\"reason\":null},"
                    + "\"changed\":true,\"ready\":true}");
        });
        server.start();
        try {
            DecisionResult result = client(server).castDecision("run-1", "call-1", "approve",
                    "同意", MAPPER.createObjectNode().put("final", true));
            assertEquals("approve", result.decision());
            assertEquals("approved", result.outcome());
            assertTrue(result.changed());
            assertTrue(result.ready());
            assertEquals(List.of("u1", "u2"), result.tally().getApprovedBy());

            JsonNode wire = MAPPER.readTree(body.get());
            assertEquals("approve", wire.get("decision").asText());
            assertEquals("同意", wire.get("comment").asText());
            assertTrue(wire.get("result").get("final").asBoolean());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void structuredErrorCodesSurfaceWithoutServerText() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/sessions/session-1/tool-results", exchange ->
                respond(exchange, 409, "{\"detail\":{\"code\":\"agent_loop_submit_rejected\","
                        + "\"message\":\"提交标识冲突 secret-token-should-not-leak\"}}"));
        server.createContext("/api/v1/run/tool-calls/run-1/call-1/decisions", exchange ->
                respond(exchange, 409, "{\"detail\":{\"code\":\"approval_already_voted\","
                        + "\"message\":\"该审批人已投票，不能改投\"}}"));
        server.createContext("/api/v1/run/tool-calls/run-1/call-1", exchange ->
                respond(exchange, 403, "{\"detail\":{\"code\":\"tool_call_forbidden\","
                        + "\"message\":\"无权查看该工具调用\"}}"));
        server.start();
        try {
            SuspendedToolCallClient client = client(server);
            SubmitRequest request = new SubmitRequest("sub-1",
                    List.of(SubmitItem.success("call-1", "run-1", null)));

            SuspendedToolCallException submit = assertThrows(SuspendedToolCallException.class,
                    () -> client.submitResults("session-1", request));
            assertEquals("agent_loop_submit_rejected", submit.getCode());
            assertEquals(409, submit.getHttpStatus());
            assertFalse(submit.getMessage().contains("secret-token-should-not-leak"));

            SuspendedToolCallException vote = assertThrows(SuspendedToolCallException.class,
                    () -> client.castDecision("run-1", "call-1", "approve", null, null));
            assertEquals("approval_already_voted", vote.getCode());
            assertEquals(409, vote.getHttpStatus());

            SuspendedToolCallException detail = assertThrows(SuspendedToolCallException.class,
                    () -> client.get("run-1", "call-1"));
            assertEquals("tool_call_forbidden", detail.getCode());
            assertEquals(403, detail.getHttpStatus());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void idempotentReplayParsesChangedFalse() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/sessions/session-1/tool-results", exchange ->
                respond(exchange, 200, SUBMIT_RESPONSE.replace("\"changed\":true", "\"changed\":false")));
        server.start();
        try {
            SubmitResult result = client(server).submitResults("session-1",
                    new SubmitRequest("sub-1", List.of(SubmitItem.success("call-1", "run-1", null))));
            assertFalse(result.changed());
            assertTrue(result.ready());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localValidationRejectsIllegalRequestsBeforeAnyNetworkCall() {
        SuspendedToolCallClient client = new SuspendedToolCallClient(new RestClient(
                "http://127.0.0.1:1", "key", Duration.ofSeconds(1)));
        SubmitRequest valid = new SubmitRequest("sub-1",
                List.of(SubmitItem.success("call-1", "run-1", null)));

        assertThrows(IllegalArgumentException.class, () -> client.listWaiting(0, 0));
        assertThrows(IllegalArgumentException.class, () -> client.listWaiting(201, 0));
        assertThrows(IllegalArgumentException.class, () -> client.listWaiting(50, -1));
        assertThrows(IllegalArgumentException.class, () -> client.submitResults(" ", valid));
        assertThrows(IllegalArgumentException.class, () -> client.submitResults("session-1", null));
        assertThrows(IllegalArgumentException.class, () -> client.get(null, "call-1"));
        assertThrows(IllegalArgumentException.class,
                () -> client.castDecision("run-1", "call-1", "maybe", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> client.castDecision("run-1", "call-1", "reject", " ", null));
        assertThrows(IllegalArgumentException.class,
                () -> client.castDecision("run-1", "call-1", "reject", "x".repeat(2001), null));
    }

    @Test
    void submitModelsValidateBackendLimits() {
        assertThrows(IllegalArgumentException.class, () -> new SubmitRequest(null,
                List.of(SubmitItem.success("call-1", "run-1", null))));
        assertThrows(IllegalArgumentException.class, () -> new SubmitRequest(" ",
                List.of(SubmitItem.success("call-1", "run-1", null))));
        assertThrows(IllegalArgumentException.class, () -> new SubmitRequest("x".repeat(65),
                List.of(SubmitItem.success("call-1", "run-1", null))));
        assertThrows(IllegalArgumentException.class, () -> new SubmitRequest("sub-1", List.of()));
        // call_id / correlation_id are mutually exclusive locators.
        assertThrows(IllegalArgumentException.class,
                () -> SubmitItem.byCallId(null, "run-1", true, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> SubmitItem.byCorrelationId(" ", true, null, null));
        // success=false requires error text.
        assertThrows(IllegalArgumentException.class,
                () -> SubmitItem.failure("call-1", "run-1", " "));
        // success omitted with error is allowed: the platform infers failure.
        SubmitItem inferred = SubmitItem.byCallId("call-1", "run-1", null, null, "boom");
        ObjectNode node = inferred.toNode();
        assertFalse(node.has("success"));
        assertEquals("boom", node.get("error").asText());
    }

    @Test
    void anyModeCallWithoutTallyParses() throws Exception {
        String anyCall = "{\"call_id\":\"call-2\",\"status\":\"waiting\","
                + "\"approval\":{\"mode\":\"any\",\"min\":null,\"reject_min\":1},"
                + "\"notify\":false,\"tally\":null}";
        SuspendedToolCall call = SuspendedToolCall.from(MAPPER.readTree(anyCall));
        assertEquals("any", call.approvalMode());
        assertFalse(call.notifyEnabled());
        assertNull(call.tally());
        assertEquals(List.of(), call.approverUserIds());
        // Older backends without 839f34b7ed omit the display fields: all null.
        assertNull(call.sessionTitle());
        assertNull(call.requesterUserId());
        assertNull(call.requesterName());
        assertNull(call.requesterKind());
    }

    @Test
    void unknownRequesterKindPassesThroughUnchanged() throws Exception {
        // requester_kind is the account default principal kind and evolves with the
        // backend (virtual_person → agentbot); clients must not close it into an enum.
        String futureCall = "{\"call_id\":\"call-3\",\"status\":\"waiting\","
                + "\"requester_kind\":\"future_kind\",\"requester_name\":\"李四\"}";
        SuspendedToolCall call = SuspendedToolCall.from(MAPPER.readTree(futureCall));
        assertEquals("future_kind", call.requesterKind());
        assertEquals("李四", call.requesterName());
        assertNull(call.sessionTitle());
        assertNull(call.requesterUserId());
    }

    private static SuspendedToolCallClient client(HttpServer server) {
        return new SuspendedToolCallClient(new RestClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5)));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> values = new LinkedHashMap<>();
        if (rawQuery == null) {
            return values;
        }
        for (String pair : rawQuery.split("&")) {
            int separator = pair.indexOf('=');
            values.put(URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8));
        }
        return values;
    }
}