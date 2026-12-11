package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Metadata key/limit comparison against backend services/mcp_tool/suspend.py:
 * CORRELATION_ID_KEY/RESULT_TOKEN_KEY/APPROVERS_KEY/DEADLINE_KEY/APPROVAL_KEY/NOTIFY_KEY,
 * MAX_CORRELATION_ID_LENGTH=128, MAX_SUSPEND_APPROVERS=64, APPROVAL_MODES=(any,all,quorum).
 */
class SuspendMetadataTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void metadataKeysMatchBackendConstants() throws Exception {
        SuspendMetadata metadata = SuspendMetadata.create()
                .correlationId("order-42")
                .resultToken("provider-secret")
                .approvers("100000", "100001")
                .approval(ApprovalRule.quorum(2, 1))
                .notify(false)
                .deadline(OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.ofHours(8)))
                .put("summary", "purchase approval");

        JsonNode result = metadata.build();

        assertEquals("order-42", result.get("correlation_id").asText());
        assertEquals("provider-secret", result.get("result_token").asText());
        assertEquals(2, result.get("approvers").size());
        assertEquals("100000", result.get("approvers").get(0).asText());
        assertEquals("quorum", result.get("approval").get("mode").asText());
        assertEquals(2, result.get("approval").get("min").asInt());
        assertEquals(1, result.get("approval").get("reject_min").asInt());
        assertFalse(result.get("notify").asBoolean());
        assertEquals("2026-12-01T09:00:00+08:00", result.get("deadline").asText());
        assertEquals("purchase approval", result.get("summary").asText());
    }

    @Test
    void approvalRuleModesMatchBackend() throws Exception {
        JsonNode any = mapper.valueToTree(ApprovalRule.any());
        assertEquals("any", any.get("mode").asText());
        assertEquals(1, any.get("reject_min").asInt());
        assertFalse(any.has("min"));

        JsonNode all = mapper.valueToTree(ApprovalRule.all(2));
        assertEquals("all", all.get("mode").asText());
        assertEquals(2, all.get("reject_min").asInt());
        assertFalse(all.has("min"));

        JsonNode quorum = mapper.valueToTree(ApprovalRule.quorum(3, 2));
        assertEquals("quorum", quorum.get("mode").asText());
        assertEquals(3, quorum.get("min").asInt());
        assertEquals(2, quorum.get("reject_min").asInt());
    }

    @Test
    void approvalRuleRejectsNonPositiveValues() {
        assertThrows(IllegalArgumentException.class, () -> ApprovalRule.all(0));
        assertThrows(IllegalArgumentException.class, () -> ApprovalRule.quorum(0, 1));
        assertThrows(IllegalArgumentException.class, () -> ApprovalRule.quorum(1, -1));
    }

    @Test
    void correlationIdLimitMatchesBackend128() {
        SuspendMetadata.create().correlationId("x".repeat(128));
        assertThrows(IllegalArgumentException.class,
                () -> SuspendMetadata.create().correlationId("x".repeat(129)));
    }

    @Test
    void approversLimitMatchesBackend64() {
        List<String> ok = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            ok.add("user-" + i);
        }
        SuspendMetadata.create().approvers(ok);

        ok.add("user-64");
        assertThrows(IllegalArgumentException.class, () -> SuspendMetadata.create().approvers(ok));
    }

    @Test
    void approversDeduplicateAndStringifyIntegers() {
        JsonNode result = SuspendMetadata.create()
                .approvers(List.of("100000", 100000, "100001", " 100001 "))
                .build();
        assertEquals(2, result.get("approvers").size());
        assertEquals("100000", result.get("approvers").get(0).asText());
        assertEquals("100001", result.get("approvers").get(1).asText());
    }

    @Test
    void approversRejectNonStringIntegerEntries() {
        assertThrows(IllegalArgumentException.class,
                () -> SuspendMetadata.create().approvers(List.of(3.14)));
    }

    @Test
    void fromPreservesBusinessKeysAndTracksExistingToken() {
        JsonNode base = mapper.createObjectNode()
                .put("business", "keep")
                .put("result_token", "embedded-secret");
        SuspendMetadata metadata = SuspendMetadata.from(base).correlationId("c-1");

        assertEquals("keep", metadata.build().get("business").asText());
        assertEquals("embedded-secret", metadata.getResultToken());
        // Deep copy: mutating the builder must not touch the caller's node.
        metadata.put("business", "changed");
        assertEquals("keep", base.get("business").asText());
    }

    @Test
    void fromRejectsNonObjectResult() {
        assertThrows(IllegalArgumentException.class, () -> SuspendMetadata.from(mapper.createArrayNode()));
    }

    @Test
    void typedSettersGuardReservedKeys() {
        assertThrows(IllegalArgumentException.class,
                () -> SuspendMetadata.create().put("result_token", "x"));
        assertThrows(IllegalArgumentException.class,
                () -> SuspendMetadata.create().put("approval", "x"));
    }

    @Test
    void toStringNeverRendersResultToken() {
        SuspendMetadata metadata = SuspendMetadata.create()
                .resultToken("super-secret")
                .correlationId("c-1");
        String text = metadata.toString();
        assertFalse(text.contains("super-secret"));
        assertTrue(text.contains("<redacted>"));
        assertTrue(text.contains("correlation_id"));
    }

    @Test
    void toPayloadWrapsBuiltResult() {
        ToolSuspendPayload payload = SuspendMetadata.create()
                .correlationId("c-2")
                .toPayload("等待审批", OffsetDateTime.of(2026, 12, 2, 0, 0, 0, 0, ZoneOffset.UTC));
        assertEquals("c-2", payload.getResult().get("correlation_id").asText());
        assertEquals("等待审批", payload.getResponse());
        assertEquals("2026-12-02T00:00:00Z", payload.getDeadline());
    }

    // ---- AT-A: typed attention descriptor (mirrors Electron buildRequestUserActionSuspend) ----

    @Test
    void attentionBuildsKindAndOptionalUrlInsideResult() {
        JsonNode result = SuspendMetadata.create()
                .attention("login", "https://portal.example/login?redirect=%2Fhome")
                .build();
        assertEquals("login", result.get("attention").get("kind").asText());
        assertEquals("https://portal.example/login?redirect=%2Fhome",
                result.get("attention").get("url").asText());

        // url omitted when null/blank (Electron: only set when non-empty).
        JsonNode noUrl = SuspendMetadata.create().attention("login", null).build();
        assertEquals("login", noUrl.get("attention").get("kind").asText());
        assertFalse(noUrl.get("attention").has("url"));
        assertFalse(SuspendMetadata.create().attention("login", "  ").build()
                .get("attention").has("url"));
    }

    @Test
    void attentionKindRequiredAndNullRemovesKey() {
        assertThrows(IllegalArgumentException.class,
                () -> SuspendMetadata.create().attention("  ", null));
        SuspendMetadata metadata = SuspendMetadata.create().attention("login", null);
        metadata.attention(null, null);
        assertFalse(metadata.build().has("attention"));
    }

    @Test
    void attentionIsReservedAgainstGenericPut() {
        // Counter-proof: the generic business-key setter must not overwrite attention.
        assertThrows(IllegalArgumentException.class,
                () -> SuspendMetadata.create().put("attention", "x"));
    }

    @Test
    void attentionToStringStaysRedacted() {
        SuspendMetadata metadata = SuspendMetadata.create()
                .attention("login", "https://portal.example/login?token=secret-query");
        String text = metadata.toString();
        assertFalse(text.contains("secret-query"));
        assertTrue(text.contains("attention"));
    }

    @Test
    void nullSettersRemoveKeys() {
        SuspendMetadata metadata = SuspendMetadata.create()
                .correlationId("c").resultToken("t").approvers("a")
                .approval(ApprovalRule.any()).notify(false)
                .deadline(OffsetDateTime.now());
        metadata.correlationId(null).resultToken(null).approvers((List<?>) null)
                .approval(null).deadline(null);
        JsonNode result = metadata.build();
        assertFalse(result.has("correlation_id"));
        assertFalse(result.has("result_token"));
        assertFalse(result.has("approvers"));
        assertFalse(result.has("approval"));
        assertFalse(result.has("deadline"));
        // notify has no null form on the backend; false stays until explicitly changed.
        assertFalse(result.get("notify").asBoolean());
    }
}