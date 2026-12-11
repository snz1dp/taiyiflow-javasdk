package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire-contract comparison against backend api/v1/schemas.py ToolSuspendPayload
 * (extra="forbid": only result/response/deadline) and MCPClientCallResult
 * (suspend present → success/result/error_message ignored).
 */
class ToolSuspendPayloadTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void serializesOnlyNonNullFieldsWithBackendKeyNames() throws Exception {
        ToolSuspendPayload payload = new ToolSuspendPayload(
                mapper.createObjectNode().put("summary", "waiting approval"),
                "已提交审批，等待外部结果",
                OffsetDateTime.of(2026, 11, 30, 12, 0, 0, 0, ZoneOffset.ofHours(8)));

        JsonNode json = mapper.readTree(mapper.writeValueAsString(payload));

        assertEquals(3, json.size());
        assertTrue(json.has("result"));
        assertEquals("waiting approval", json.get("result").get("summary").asText());
        assertEquals("已提交审批，等待外部结果", json.get("response").asText());
        assertEquals("2026-11-30T12:00:00+08:00", json.get("deadline").asText());
    }

    @Test
    void omitsNullFieldsEntirely() throws Exception {
        ToolSuspendPayload payload = new ToolSuspendPayload();
        payload.setResponse("only response");

        JsonNode json = mapper.readTree(mapper.writeValueAsString(payload));

        assertEquals(1, json.size());
        assertEquals("only response", json.get("response").asText());
        assertFalse(json.has("result"));
        assertFalse(json.has("deadline"));
    }

    @Test
    void emptyPayloadSerializesToEmptyObject() throws Exception {
        JsonNode json = mapper.readTree(mapper.writeValueAsString(new ToolSuspendPayload()));
        assertEquals(0, json.size());
    }

    @Test
    void roundTripPreservesFields() throws Exception {
        ToolSuspendPayload payload = new ToolSuspendPayload(
                mapper.createObjectNode().put("k", 1), "resp",
                OffsetDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC));
        ToolSuspendPayload parsed = mapper.readValue(mapper.writeValueAsString(payload),
                ToolSuspendPayload.class);
        assertEquals(1, parsed.getResult().get("k").asInt());
        assertEquals("resp", parsed.getResponse());
        assertEquals("2026-12-01T00:00:00Z", parsed.getDeadline());
    }

    @Test
    void toStringNeverRendersResultContent() {
        ToolSuspendPayload payload = new ToolSuspendPayload(
                mapper.createObjectNode().put("result_token", "super-secret-token"),
                "resp", null);
        String text = payload.toString();
        assertFalse(text.contains("super-secret-token"));
        assertTrue(text.contains("<redacted>"));
    }

    @Test
    void toolResultSuspendFactoryAndOmissionSemantics() throws Exception {
        ToolResult result = ToolResult.suspend("call-9",
                new ToolSuspendPayload(mapper.createObjectNode().put("a", 1), "waiting", null));

        assertTrue(result.isSuspended());
        assertEquals("call-9", result.getToolCallId());

        // ToolResult JSON keeps suspend; success stays a local primitive default and is
        // never sent on the wire (buildPayload omits it for suspended results).
        JsonNode json = mapper.readTree(mapper.writeValueAsString(result));
        assertTrue(json.has("suspend"));
        assertEquals("waiting", json.get("suspend").get("response").asText());

        ToolResult parsed = mapper.readValue(mapper.writeValueAsString(result), ToolResult.class);
        assertTrue(parsed.isSuspended());
        assertEquals("waiting", parsed.getSuspend().getResponse());
    }

    @Test
    void toolResultWithoutSuspendOmitsSuspendKey() throws Exception {
        JsonNode json = mapper.readTree(mapper.writeValueAsString(
                ToolResult.success("call-1", mapper.createObjectNode())));
        assertFalse(json.has("suspend"));
    }

    @Test
    void suspendFactoryRejectsNullPayload() {
        assertThrows(IllegalArgumentException.class, () -> ToolResult.suspend("call-1", null));
    }

    @Test
    void toolResultToStringRedactsSuspendResult() {
        ToolResult result = ToolResult.suspend("call-9",
                new ToolSuspendPayload(mapper.createObjectNode().put("result_token", "secret"), null, null));
        String text = result.toString();
        assertFalse(text.contains("secret"));
        assertTrue(text.contains("<suspended>"));
    }

    @Test
    void attentionInsideResultRoundTripsWithoutChangingTheThreeKeyContract() throws Exception {
        // AT-A protocol lock: attention is a business key inside result; the backend
        // extra="forbid" contract (result/response/deadline only) stays untouched.
        ToolSuspendPayload payload = SuspendMetadata.create()
                .attention("login", "https://portal.example/login?redirect=%2Fhome")
                .toPayload("登录某某平台\n需要用户本人完成登录",
                        OffsetDateTime.of(2026, 12, 11, 12, 0, 0, 0, ZoneOffset.UTC));

        JsonNode json = mapper.readTree(mapper.writeValueAsString(payload));
        assertEquals(3, json.size());
        assertEquals("login", json.get("result").get("attention").get("kind").asText());
        assertEquals("https://portal.example/login?redirect=%2Fhome",
                json.get("result").get("attention").get("url").asText());
        assertEquals("登录某某平台\n需要用户本人完成登录", json.get("response").asText());
        assertEquals("2026-12-11T12:00:00Z", json.get("deadline").asText());

        ToolSuspendPayload parsed = mapper.readValue(mapper.writeValueAsString(payload),
                ToolSuspendPayload.class);
        assertEquals("login", parsed.getResult().get("attention").get("kind").asText());
    }

    @Test
    void nonSuspendResultToStringUnchanged() {
        ToolResult result = ToolResult.error("call-2", "denied");
        assertNull(result.getSuspend());
        assertFalse(result.isSuspended());
        assertTrue(result.toString().contains("denied"));
    }
}