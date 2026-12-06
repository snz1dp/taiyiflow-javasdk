package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S-7 (decision D1): schedule tools are opt-in on DigitalWorker. When enabled, every flow
 * agent gets ScheduleTools stamped with the worker's trusted collaboration route (S-4);
 * the platform desktop default is never used. Default off keeps the conservative posture;
 * PRIMARY_CLI is rejected at build time because the backend never dispatches schedule
 * tasks to primary_cli connections (_find_local_worker_connection).
 */
class DigitalWorkerScheduleToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static DigitalWorker.Builder builder(Path workspace) {
        return DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:1")
                .auth(WorkerAuth.apiKey("test-key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { });
    }

    private static TaiyiAgent newAgent(DigitalWorker worker, String flowId) throws Exception {
        // clientId/deviceId are resolved in start(); mirror that resolution for a build-only
        // test without opening a collaboration connection.
        set(worker, "clientId", "client-1");
        set(worker, "deviceId", "device-1");
        Method method = DigitalWorker.class.getDeclaredMethod("newAgent", String.class);
        method.setAccessible(true);
        return (TaiyiAgent) method.invoke(worker, flowId);
    }

    private static void set(DigitalWorker worker, String name, Object value) throws Exception {
        Field field = DigitalWorker.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(worker, value);
    }

    private static boolean field(DigitalWorker worker, String name) throws Exception {
        Field field = DigitalWorker.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(worker);
    }

    @Test
    void enabledWorkerRegistersScheduleToolsWithTrustedRoute(@TempDir Path workspace) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!body.isBlank()) {
                bodies.add(MAPPER.readTree(body));
            }
            byte[] response = "{\"id\":\"schedule-1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        // The recording server is the worker baseUrl: agent RestClient (and thus
        // ScheduleTools) is constructed against it inside newAgent.
        DigitalWorker worker = DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .auth(WorkerAuth.apiKey("test-key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .enableScheduleTools()
                .build();
        TaiyiAgent agent = null;
        try {
            assertTrue(field(worker, "scheduleToolsEnabled"));
            agent = newAgent(worker, "flow-1");
            for (String tool : List.of("schedule_list", "schedule_create", "schedule_update",
                    "schedule_delete", "schedule_toggle", "schedule_runs")) {
                assertTrue(agent.getPluginManager().hasHandler(tool), tool + " must be registered");
            }
            // Create a schedule: the trusted worker route must be stamped and forged
            // tool arguments (client_type/client_id) overridden (S-4).
            ObjectNode arguments = MAPPER.createObjectNode()
                    .put("name", "n").put("schedule_type", "interval")
                    .put("interval_seconds", 60).put("prompt", "p")
                    .put("client_type", "desktop").put("client_id", "forged");
            ToolResult result = agent.getPluginManager().execute(
                    ToolExecutionContext.builder("flow-1", "session-1").build(),
                    new ToolCall("call-1", "schedule_create", arguments));
            assertTrue(result.isSuccess(), result::getError);
            assertEquals(1, bodies.size());
            JsonNode sent = bodies.get(0);
            assertEquals("cli", sent.path("client_type").asText());
            assertEquals("client-1", sent.path("client_id").asText());
            assertEquals("device-1", sent.path("device_id").asText());
        } finally {
            server.stop(0);
            if (agent != null) {
                agent.shutdown();
            }
            worker.stop();
        }
    }

    @Test
    void defaultWorkerDoesNotRegisterScheduleTools(@TempDir Path workspace) throws Exception {
        // Counter-proof: without the explicit opt-in the tools stay absent (D1 conservative default).
        DigitalWorker worker = builder(workspace).build();
        TaiyiAgent agent = null;
        try {
            assertFalse(field(worker, "scheduleToolsEnabled"));
            agent = newAgent(worker, "flow-1");
            assertFalse(agent.getPluginManager().hasHandler("schedule_create"));
            assertFalse(agent.getPluginManager().hasHandler("schedule_list"));
        } finally {
            if (agent != null) {
                agent.shutdown();
            }
            worker.stop();
        }
    }

    @Test
    void scheduleToolsDoNotRequireBuiltinShellTools(@TempDir Path workspace) throws Exception {
        // The schedule switch is independent from enableBuiltinTools: REST-only schedule
        // management must work on a worker without any shell/file sandbox.
        DigitalWorker worker = builder(workspace).enableScheduleTools().build();
        TaiyiAgent agent = null;
        try {
            agent = newAgent(worker, "flow-1");
            assertTrue(agent.getPluginManager().hasHandler("schedule_create"));
            assertFalse(agent.getPluginManager().hasHandler("shell"));
        } finally {
            if (agent != null) {
                agent.shutdown();
            }
            worker.stop();
        }
    }

    @Test
    void primaryCliWithScheduleToolsIsRejectedAtBuild(@TempDir Path workspace) throws Exception {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> builder(workspace).role(WorkerRole.PRIMARY_CLI).enableScheduleTools().build());
        assertTrue(error.getMessage().contains("COLLABORATION_WORKER"));
        // Counter-proof: PRIMARY_CLI without the switch builds fine.
        DigitalWorker worker = builder(workspace).role(WorkerRole.PRIMARY_CLI).build();
        try {
            assertFalse(field(worker, "scheduleToolsEnabled"));
        } finally {
            worker.stop();
        }
    }
}