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

    private ToolResult execute(String name, JsonNode arguments) {
        return plugins.execute(context, new ToolCall(name, name, arguments));
    }
}