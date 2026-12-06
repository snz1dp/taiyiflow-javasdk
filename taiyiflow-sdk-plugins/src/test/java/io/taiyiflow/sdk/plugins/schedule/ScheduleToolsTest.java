package io.taiyiflow.sdk.plugins.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.core.subtask.SubtaskCapabilitySnapshot;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScheduleToolsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ScheduleRoute ROUTE = ScheduleRoute.worker("client-1", "device-1");
    private HttpServer server;
    private PluginManager plugins;
    private ToolExecutionContext context;
    private final List<String> requests = new ArrayList<>();
    private final List<JsonNode> bodies = new ArrayList<>();
    /** metadata_payload returned by GET /schedules/{id} for the read-merge-write path. */
    private volatile JsonNode savedMetadata = MAPPER.createObjectNode();
    /** Top-level session_id returned by GET /schedules/{id} for final-state validation. */
    private volatile String savedSessionId;
    /** Saved action_kind/notice_payload/prompt for S-14 update transitions. */
    private volatile String savedActionKind = "agent_prompt";
    private volatile JsonNode savedNoticePayload;
    private volatile String savedPrompt;

    @BeforeEach
    void setUp() throws Exception {
        startServer(ROUTE);
        context = ToolExecutionContext.builder("trusted-flow", "session-1").build();
    }

    private void startServer(ScheduleRoute route) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            synchronized (requests) {
                requests.add(request);
                bodies.add(body.isBlank() ? MAPPER.nullNode() : MAPPER.readTree(body));
            }
            String path = exchange.getRequestURI().getPath();
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
            } else {
                JsonNode response;
                if (path.endsWith("/runs")) {
                    response = MAPPER.createArrayNode().addObject().put("id", "run-1");
                } else if ("GET".equals(exchange.getRequestMethod()) && !path.endsWith("/schedules")) {
                    ObjectNode detail = MAPPER.createObjectNode().put("id", "schedule-1");
                    detail.set("metadata_payload", savedMetadata.deepCopy());
                    if (savedSessionId != null) detail.put("session_id", savedSessionId);
                    detail.put("action_kind", savedActionKind);
                    if (savedNoticePayload != null) detail.set("notice_payload", savedNoticePayload.deepCopy());
                    if (savedPrompt != null) detail.put("prompt", savedPrompt);
                    response = detail;
                } else {
                    response = MAPPER.createObjectNode().put("id", "schedule-1");
                }
                byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        plugins = new PluginManager();
        ScheduleTools.register(plugins, new RestClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "test", Duration.ofSeconds(2)), route);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void delegatesAllScheduleOperationsToPlatformWithTrustedFlow() {
        ToolResult listed = execute("schedule_list", MAPPER.createObjectNode());
        assertTrue(listed.isSuccess(), listed::getError);
        assertTrue(requests.get(0).contains("/api/v1/agents/client/schedules?"));
        assertTrue(requests.get(0).contains("flow_id=trusted-flow"));

        ToolResult created = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "hourly").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "continue").put("flow_id", "forged-flow"));
        assertTrue(created.isSuccess(), created::getError);
        assertEquals("trusted-flow", bodies.get(1).path("flow_id").asText());

        ToolResult updated = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule 1").put("schedule_type", "interval").put("interval_seconds", 120));
        assertTrue(updated.isSuccess(), updated::getError);
        assertTrue(requests.get(2).contains("/schedules/schedule%201"));
        assertFalse(bodies.get(2).has("schedule_id"));

        assertTrue(execute("schedule_toggle", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("disabled", true)).isSuccess());
        assertTrue(requests.get(3).endsWith("/schedules/schedule-1/disable?client_id=client-1&device_id=device-1"));
        assertTrue(execute("schedule_runs", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("limit", 5)).isSuccess());
        assertTrue(requests.get(4).contains("/schedules/schedule-1/runs?"));
        assertTrue(execute("schedule_delete", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1")).isSuccess());
        assertEquals(6, requests.size());
    }

    @Test
    void invalidScheduleDoesNotProduceAnyPlatformSideEffect() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "bad").put("schedule_type", "cron").put("cron_expr", "* * *")
                .put("prompt", "continue"));
        assertFalse(result.isSuccess());
        assertTrue(requests.isEmpty());
    }

    // ---- S-1: extension options converge into metadata_payload ----

    @Test
    void createMovesExtensionOptionsIntoMetadataPayload() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "nightly").put("schedule_type", "cron").put("cron_expr", "0 9 * * 1-5")
                .put("prompt", "report").put("session_mode", "always_new").put("timeout_seconds", 600)
                .set("skill_names", MAPPER.createArrayNode().add("verify")));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(0);
        // Backend ClientScheduleTaskCreate has no columns for these fields: they must not stay top-level.
        assertFalse(body.has("session_mode"));
        assertFalse(body.has("timeout_seconds"));
        assertFalse(body.has("mcp_server_ids"));
        assertFalse(body.has("skill_names"));
        JsonNode metadata = body.path("metadata_payload");
        assertEquals("always_new", metadata.path("session_mode").asText());
        assertEquals(600, metadata.path("timeout_seconds").asInt());
        assertEquals("verify", metadata.path("skill_names").get(0).asText());
        assertFalse(metadata.has("mcp_server_ids"));
    }

    @Test
    void createDropsEmptyOptionValuesLikeElectronPickScheduleOptions() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("timeout_seconds", 0).put("session_mode", "")
                .set("mcp_server_ids", MAPPER.createArrayNode()));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode metadata = bodies.get(0).path("metadata_payload");
        assertFalse(metadata.has("timeout_seconds"));
        assertFalse(metadata.has("session_mode"));
        assertFalse(metadata.has("mcp_server_ids"));
    }

    // ---- S-2: reasoning/model persisted from capability snapshot with explicit override ----

    @Test
    void createPersistsReasoningAndModelFromSessionCapabilities() {
        context = ToolExecutionContext.builder("trusted-flow", "session-1")
                .capabilities(new SubtaskCapabilitySnapshot(true, null, null, null,
                        List.of(), List.of(), List.of(), null, "model-x"))
                .build();
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60).put("prompt", "p"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode metadata = bodies.get(0).path("metadata_payload");
        assertTrue(metadata.path("reasoning").asBoolean());
        assertEquals("model-x", metadata.path("model").asText());
    }

    @Test
    void createDefaultsReasoningFalseAndOmitsModelWithoutCapabilities() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60).put("prompt", "p"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode metadata = bodies.get(0).path("metadata_payload");
        assertTrue(metadata.has("reasoning"));
        assertFalse(metadata.path("reasoning").asBoolean());
        assertFalse(metadata.has("model"));
    }

    @Test
    void createExplicitArgumentsOverrideCapabilitySnapshot() {
        context = ToolExecutionContext.builder("trusted-flow", "session-1")
                .capabilities(new SubtaskCapabilitySnapshot(true, null, null, null,
                        List.of(), List.of(), List.of(), null, "model-x"))
                .build();
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("reasoning", false).put("model", "model-y"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode metadata = bodies.get(0).path("metadata_payload");
        assertFalse(metadata.path("reasoning").asBoolean());
        assertEquals("model-y", metadata.path("model").asText());
        assertFalse(bodies.get(0).has("reasoning"));
        assertFalse(bodies.get(0).has("model"));
    }

    // ---- S-3: update reads saved metadata and merges before whole-column replacement ----

    @Test
    void updateMergesSavedMetadataBeforeReplacingWholeColumn() {
        savedMetadata = MAPPER.createObjectNode().put("reasoning", true).put("model", "model-x")
                .put("session_mode", "new_once").put("timeout_seconds", 300)
                .set("skill_names", MAPPER.createArrayNode().add("verify"));
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("timeout_seconds", 900));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals(2, requests.size());
        assertTrue(requests.get(0).startsWith("GET "));
        assertTrue(requests.get(0).contains("/schedules/schedule-1"));
        assertTrue(requests.get(1).startsWith("PATCH "));
        JsonNode metadata = bodies.get(1).path("metadata_payload");
        assertEquals(900, metadata.path("timeout_seconds").asInt());
        // Untouched options and capability snapshot survive the whole-column replacement.
        assertTrue(metadata.path("reasoning").asBoolean());
        assertEquals("model-x", metadata.path("model").asText());
        assertEquals("new_once", metadata.path("session_mode").asText());
        assertEquals("verify", metadata.path("skill_names").get(0).asText());
        assertFalse(bodies.get(1).has("timeout_seconds"));
    }

    @Test
    void updateWithoutExtensionOptionsDoesNotReadOrTouchMetadata() {
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("name", "renamed"));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).startsWith("PATCH "));
        assertFalse(bodies.get(0).has("metadata_payload"));
    }

    @Test
    void updateReasoningAndModelMergeIntoSavedMetadata() {
        savedMetadata = MAPPER.createObjectNode().put("reasoning", true).put("model", "model-x")
                .put("session_mode", "always_new");
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("reasoning", false).put("model", "model-y"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode metadata = bodies.get(1).path("metadata_payload");
        assertFalse(metadata.path("reasoning").asBoolean());
        assertEquals("model-y", metadata.path("model").asText());
        assertEquals("always_new", metadata.path("session_mode").asText());
    }

    @Test
    void updateWithOnlyExtensionOptionsIsAccepted() {
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("session_mode", "existing").put("session_id", "sess-9"));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals("existing", bodies.get(1).path("metadata_payload").path("session_mode").asText());
        assertEquals("sess-9", bodies.get(1).path("session_id").asText());
    }

    @Test
    void existingSessionModeRequiresSessionId() {
        ToolResult created = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("session_mode", "existing"));
        assertFalse(created.isSuccess());
        ToolResult updated = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("session_mode", "existing"));
        assertFalse(updated.isSuccess());
        // Final-state validation needs the saved task: exactly one read-only GET, no write.
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).startsWith("GET "));
    }

    // ---- S-4: trusted route stamped on create/update/list; missing route rejects writes ----

    @Test
    void createAndUpdateCarryTrustedRouteIdentity() {
        assertTrue(execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("client_type", "desktop").put("client_id", "forged")).isSuccess());
        JsonNode created = bodies.get(0);
        assertEquals("cli", created.path("client_type").asText());
        assertEquals("client-1", created.path("client_id").asText());
        assertEquals("device-1", created.path("device_id").asText());

        assertTrue(execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("name", "renamed")).isSuccess());
        assertEquals("cli", bodies.get(1).path("client_type").asText());
        assertEquals("client-1", bodies.get(1).path("client_id").asText());

        assertTrue(execute("schedule_list", MAPPER.createObjectNode()).isSuccess());
        assertTrue(requests.get(2).contains("client_id=client-1"));
        assertTrue(requests.get(2).contains("device_id=device-1"));
    }

    @Test
    void createWithoutTrustedRouteIsRejectedBeforeAnyPlatformCall() throws Exception {
        server.stop(0);
        requests.clear();
        bodies.clear();
        startServer(null);
        ToolResult created = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60).put("prompt", "p"));
        assertFalse(created.isSuccess());
        assertTrue(created.getError().contains("route"));
        ToolResult updated = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("name", "renamed"));
        assertFalse(updated.isSuccess());
        assertTrue(requests.isEmpty());
        // Read-only operations remain usable without a route.
        assertTrue(execute("schedule_list", MAPPER.createObjectNode()).isSuccess());
        assertFalse(requests.get(0).contains("client_id="));
    }

    @Test
    void incompleteRouteIsRejected() throws Exception {
        server.stop(0);
        requests.clear();
        startServer(new ScheduleRoute("cli", null, null));
        ToolResult created = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60).put("prompt", "p"));
        assertFalse(created.isSuccess());
        assertTrue(requests.isEmpty());
    }

    // ---- Review fixes: final-state existing validation, timeout rounding, strict option types ----

    @Test
    void updateSwitchingToExistingModeUsesSuppliedSessionIdEvenWithoutOtherOptions() {
        savedMetadata = MAPPER.createObjectNode().put("session_mode", "always_new");
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("session_mode", "existing").put("session_id", "sess-9"));
        assertTrue(result.isSuccess(), result::getError);
        // touchesSession forces a GET so the final state can be validated. The PATCH carries
        // session_id plus the (untouched-content) metadata read back for validation.
        assertTrue(requests.get(0).startsWith("GET "));
        assertEquals("sess-9", bodies.get(1).path("session_id").asText());
    }

    @Test
    void updateClearingSessionIdWhileSavedModeIsExistingIsRejected() {
        savedMetadata = MAPPER.createObjectNode().put("session_mode", "existing");
        savedSessionId = "sess-9";
        // Explicit null clears session_id on the backend (_nullable_clearable_fields); the saved
        // existing mode would then have no session to locate. Must fail before any PATCH.
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").putNull("session_id"));
        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("session_id"));
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).startsWith("GET "));
    }

    @Test
    void updateClearingSessionIdWithSavedExistingModeAndBlankStringIsRejected() {
        savedMetadata = MAPPER.createObjectNode().put("session_mode", "existing");
        savedSessionId = "sess-9";
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("session_id", ""));
        assertFalse(result.isSuccess());
        assertEquals(1, requests.size());
    }

    @Test
    void updateClearingSessionIdIsAllowedWhenModeAlsoLeavesExisting() {
        savedMetadata = MAPPER.createObjectNode().put("session_mode", "existing");
        savedSessionId = "sess-9";
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("session_mode", "always_new").putNull("session_id"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode metadata = bodies.get(1).path("metadata_payload");
        assertEquals("always_new", metadata.path("session_mode").asText());
        assertTrue(bodies.get(1).path("session_id").isNull());
    }

    @Test
    void updateKeepingSavedExistingModeAndSavedSessionIdIsAccepted() {
        savedMetadata = MAPPER.createObjectNode().put("session_mode", "existing").put("timeout_seconds", 300);
        savedSessionId = "sess-9";
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("timeout_seconds", 600));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals("existing", bodies.get(1).path("metadata_payload").path("session_mode").asText());
    }

    @Test
    void timeoutSecondsRoundsLikeElectronMathRound() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("timeout_seconds", 30.6));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals(31, bodies.get(0).path("metadata_payload").path("timeout_seconds").asInt());
    }

    @Test
    void timeoutSecondsAcceptsNumericStringLikeElectron() {
        savedMetadata = MAPPER.createObjectNode().put("timeout_seconds", 300);
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("timeout_seconds", "45"));
        assertTrue(result.isSuccess(), result::getError);
        // Must not silently delete the saved timeout (previous else-branch behaviour).
        assertEquals(45, bodies.get(1).path("metadata_payload").path("timeout_seconds").asInt());
    }

    @Test
    void timeoutSecondsNullClearsSavedValue() {
        savedMetadata = MAPPER.createObjectNode().put("timeout_seconds", 300);
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").putNull("timeout_seconds"));
        assertTrue(result.isSuccess(), result::getError);
        assertFalse(bodies.get(1).path("metadata_payload").has("timeout_seconds"));
    }

    @Test
    void wrongTypedOptionsAreRejectedInsteadOfSilentlyClearingSavedValues() {
        savedMetadata = MAPPER.createObjectNode().put("session_mode", "always_new")
                .set("skill_names", MAPPER.createArrayNode().add("verify"));
        ToolResult badMode = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("session_mode", true));
        assertFalse(badMode.isSuccess());
        ToolResult badArray = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("skill_names", "verify"));
        assertFalse(badArray.isSuccess());
        ToolResult badTimeout = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("timeout_seconds", "abc"));
        assertFalse(badTimeout.isSuccess());
        ToolResult badReasoning = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("reasoning", "yes"));
        assertFalse(badReasoning.isSuccess());
        // Every rejection happens after GET but before PATCH: no saved value was overwritten.
        assertTrue(requests.stream().noneMatch(request -> request.startsWith("PATCH ")));
    }

    @Test
    void createRejectsWrongTypedReasoningAndModel() {
        ToolResult badReasoning = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("reasoning", "yes"));
        assertFalse(badReasoning.isSuccess());
        ToolResult badModel = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("model", 42));
        assertFalse(badModel.isSuccess());
        assertTrue(requests.isEmpty());
    }

    // ---- S-14 (PN-D): notice / voice_broadcast schedules ----

    @Test
    void noticeCreateSendsActionKindAndNormalizedPayloadWithPromptFallback() {
        ObjectNode notice = MAPPER.createObjectNode().put("text", "记得提交周报")
                .put("target_principal_id", "p-target").put("title", "周报提醒")
                .put("channel", "inbox").put("intent", "reminder")
                .put("ttl_seconds", 3600).put("deliver_when_offline", false)
                .put("dedup_key", "weekly-report")
                // Unknown keys must be dropped: the backend router never consumes them.
                .put("target_client_id", "c-9").put("use_llm", true);
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "weekly").put("schedule_type", "cron").put("cron_expr", "0 9 * * 1-5")
                .put("action_kind", "notice").set("notice_payload", notice));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(0);
        assertEquals("notice", body.path("action_kind").asText());
        // Backend requires a non-blank prompt column; the notice text fills it.
        assertEquals("记得提交周报", body.path("prompt").asText());
        JsonNode sent = body.path("notice_payload");
        assertEquals("记得提交周报", sent.path("text").asText());
        assertEquals("p-target", sent.path("target_principal_id").asText());
        assertEquals("周报提醒", sent.path("title").asText());
        assertEquals("inbox", sent.path("channel").asText());
        assertEquals("reminder", sent.path("intent").asText());
        assertEquals(3600, sent.path("ttl_seconds").asInt());
        assertFalse(sent.path("deliver_when_offline").asBoolean());
        assertEquals("weekly-report", sent.path("dedup_key").asText());
        assertFalse(sent.has("target_client_id"));
        assertFalse(sent.has("use_llm"));
        // principal_id comes only from the trusted route; tool arguments cannot forge it.
        assertFalse(body.has("principal_id"));
    }

    @Test
    void voiceBroadcastCreateKeepsExplicitPrompt() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "standup").put("schedule_type", "interval").put("interval_seconds", 3600)
                .put("action_kind", "voice_broadcast").put("prompt", "播报正文")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "播报正文")));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals("voice_broadcast", bodies.get(0).path("action_kind").asText());
        assertEquals("播报正文", bodies.get(0).path("prompt").asText());
    }

    @Test
    void agentPromptCreateDropsNoticePayloadAndForgedPrincipalId() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("principal_id", "forged-principal")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "x")));
        assertTrue(result.isSuccess(), result::getError);
        assertFalse(bodies.get(0).has("notice_payload"));
        assertFalse(bodies.get(0).has("principal_id"));
        assertFalse(bodies.get(0).has("action_kind"));
    }

    @Test
    void routePrincipalIdIsStampedOnCreatePayload() throws Exception {
        server.stop(0);
        requests.clear();
        bodies.clear();
        startServer(new ScheduleRoute("cli", "client-1", "device-1", "p-source"));
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "t")));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals("p-source", bodies.get(0).path("principal_id").asText());
    }

    @Test
    void invalidNoticePayloadsAreRejectedBeforeAnyPlatformCall() {
        ToolResult missing = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice"));
        assertFalse(missing.isSuccess());
        ToolResult blankText = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice")
                .set("notice_payload", MAPPER.createObjectNode().put("text", " ")));
        assertFalse(blankText.isSuccess());
        ToolResult badKind = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("action_kind", "email"));
        assertFalse(badKind.isSuccess());
        ToolResult badChannel = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "t").put("channel", "sms")));
        assertFalse(badChannel.isSuccess());
        ToolResult badIntent = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "t").put("intent", "urgent")));
        assertFalse(badIntent.isSuccess());
        ToolResult badTtl = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "t").put("ttl_seconds", 0)));
        assertFalse(badTtl.isSuccess());
        ToolResult badOffline = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("action_kind", "notice")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "t")
                        .put("deliver_when_offline", "yes")));
        assertFalse(badOffline.isSuccess());
        assertTrue(requests.isEmpty(), "invalid notice schedules must not reach the platform");
    }

    @Test
    void updateToNoticeNormalizesSavedPayloadWhenOnlyKindChanges() {
        savedActionKind = "notice";
        savedNoticePayload = MAPPER.createObjectNode().put("text", "旧正文").put("channel", "auto");
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("action_kind", "voice_broadcast"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(1);
        assertEquals("voice_broadcast", body.path("action_kind").asText());
        assertEquals("旧正文", body.path("notice_payload").path("text").asText());
    }

    @Test
    void updateToAgentPromptClearsNoticeAndRestoresSavedPrompt() {
        savedActionKind = "notice";
        savedNoticePayload = MAPPER.createObjectNode().put("text", "旧正文");
        savedPrompt = "saved prompt";
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("action_kind", "agent_prompt"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(1);
        assertEquals("agent_prompt", body.path("action_kind").asText());
        assertTrue(body.has("notice_payload"));
        assertTrue(body.get("notice_payload").isNull());
        assertEquals("saved prompt", body.path("prompt").asText());
    }

    @Test
    void updateToAgentPromptWithoutAnyPromptIsRejected() {
        savedActionKind = "notice";
        savedNoticePayload = MAPPER.createObjectNode().put("text", "旧正文");
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("action_kind", "agent_prompt"));
        assertFalse(result.isSuccess());
        assertTrue(requests.stream().noneMatch(request -> request.startsWith("PATCH ")));
    }

    @Test
    void updateRejectsNoticePayloadOnAgentPromptTask() {
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1")
                .set("notice_payload", MAPPER.createObjectNode().put("text", "t")));
        assertFalse(result.isSuccess());
        assertTrue(requests.stream().noneMatch(request -> request.startsWith("PATCH ")));
    }

    // ---- S-6: mutually exclusive scheduling parameters cleaned per schedule_type ----

    @Test
    void createCleansOtherTypeParametersLikeElectronCleanScheduleParams() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "switch").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p").put("run_at", "2026-12-07T09:00:00+08:00")
                .put("cron_expr", "0 9 * * 1-5").put("delay_seconds", 30));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(0);
        assertEquals(60, body.path("interval_seconds").asInt());
        // Null (not removed) mirrors Electron; the backend validator counts null as unset.
        assertTrue(body.path("run_at").isNull());
        assertTrue(body.path("cron_expr").isNull());
        assertTrue(body.path("delay_seconds").isNull());
    }

    @Test
    void createOnceAcceptsDelaySecondsWithoutRunAt() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "later").put("schedule_type", "once").put("delay_seconds", 120)
                .put("prompt", "p"));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(0);
        assertEquals(120, body.path("delay_seconds").asInt());
        assertTrue(body.path("interval_seconds").isNull());
        assertTrue(body.path("cron_expr").isNull());
        assertFalse(body.has("run_at"));
    }

    @Test
    void createOnceRejectsBothRunAtAndDelaySeconds() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "both").put("schedule_type", "once")
                .put("run_at", "2026-12-07T09:00:00+08:00").put("delay_seconds", 120)
                .put("prompt", "p"));
        assertFalse(result.isSuccess());
        assertTrue(requests.isEmpty());
    }

    @Test
    void createOnceRejectsNonPositiveDelaySeconds() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "zero").put("schedule_type", "once").put("delay_seconds", 0)
                .put("prompt", "p"));
        assertFalse(result.isSuccess());
        assertTrue(requests.isEmpty());
    }

    @Test
    void createOnceWithoutRunAtAndDelayIsRejected() {
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "empty").put("schedule_type", "once").put("prompt", "p"));
        assertFalse(result.isSuccess());
        assertTrue(requests.isEmpty());
    }

    @Test
    void updateTypeSwitchNullsOtherTypeParameters() {
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("schedule_type", "cron")
                .put("cron_expr", "0 9 * * 1-5")
                .put("run_at", "2026-12-07T09:00:00+08:00").put("interval_seconds", 60));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(0);
        assertEquals("0 9 * * 1-5", body.path("cron_expr").asText());
        assertTrue(body.path("run_at").isNull());
        assertTrue(body.path("interval_seconds").isNull());
        assertTrue(body.path("delay_seconds").isNull());
    }

    @Test
    void updateWithoutTypeChangeDoesNotCleanParameters() {
        // Counter-proof: without schedule_type the payload must pass through untouched so a
        // plain interval_seconds refresh is not expanded into null-clearing of other columns.
        ToolResult result = execute("schedule_update", MAPPER.createObjectNode()
                .put("schedule_id", "schedule-1").put("interval_seconds", 300));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode body = bodies.get(0);
        assertEquals(300, body.path("interval_seconds").asInt());
        assertFalse(body.has("run_at"));
        assertFalse(body.has("cron_expr"));
        assertFalse(body.has("delay_seconds"));
        assertFalse(body.has("schedule_type"));
    }

    // ---- S-5: working_directory defaults to the current session workspace ----

    @Test
    void createDefaultsWorkingDirectoryToSessionWorkspace() {
        ToolExecutionContext withWorkspace = ToolExecutionContext.builder("trusted-flow", "session-1")
                .workspace(java.nio.file.Path.of("/tmp/schedule-workspace")).build();
        ToolResult result = plugins.execute(withWorkspace, new ToolCall("schedule_create", "schedule_create",
                MAPPER.createObjectNode().put("name", "n").put("schedule_type", "interval")
                        .put("interval_seconds", 60).put("prompt", "p")));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals("/tmp/schedule-workspace", bodies.get(0).path("working_directory").asText());
    }

    @Test
    void createKeepsExplicitWorkingDirectoryOverWorkspace() {
        ToolExecutionContext withWorkspace = ToolExecutionContext.builder("trusted-flow", "session-1")
                .workspace(java.nio.file.Path.of("/tmp/schedule-workspace")).build();
        ToolResult result = plugins.execute(withWorkspace, new ToolCall("schedule_create", "schedule_create",
                MAPPER.createObjectNode().put("name", "n").put("schedule_type", "interval")
                        .put("interval_seconds", 60).put("prompt", "p")
                        .put("working_directory", "/data/explicit")));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals("/data/explicit", bodies.get(0).path("working_directory").asText());
    }

    @Test
    void createWithoutWorkspaceOmitsWorkingDirectory() {
        // Counter-proof: the default context has no workspace; nothing must be invented.
        ToolResult result = execute("schedule_create", MAPPER.createObjectNode()
                .put("name", "n").put("schedule_type", "interval").put("interval_seconds", 60)
                .put("prompt", "p"));
        assertTrue(result.isSuccess(), result::getError);
        assertFalse(bodies.get(0).has("working_directory"));
    }

    @Test
    void updateDoesNotInjectWorkspaceDirectory() {
        // S-5 is create-only (Electron parity): update must not overwrite the saved directory.
        ToolExecutionContext withWorkspace = ToolExecutionContext.builder("trusted-flow", "session-1")
                .workspace(java.nio.file.Path.of("/tmp/schedule-workspace")).build();
        ToolResult result = plugins.execute(withWorkspace, new ToolCall("schedule_update", "schedule_update",
                MAPPER.createObjectNode().put("schedule_id", "schedule-1").put("name", "renamed")));
        assertTrue(result.isSuccess(), result::getError);
        assertFalse(bodies.get(0).has("working_directory"));
    }

    private ToolResult execute(String name, JsonNode arguments) {
        return plugins.execute(context, new ToolCall(name, name, arguments));
    }
}