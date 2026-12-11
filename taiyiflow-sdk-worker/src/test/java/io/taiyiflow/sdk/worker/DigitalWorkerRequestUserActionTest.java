package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AT-A (decision AT-D6): request_user_action is opt-in on DigitalWorker, default off.
 * Unlike schedule tools it does not require a collaboration route — PRIMARY_CLI may
 * enable it too. Execution is gated on /config feature_flags.support_suspend.
 */
class DigitalWorkerRequestUserActionTest {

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
        Method method = DigitalWorker.class.getDeclaredMethod("newAgent", String.class);
        method.setAccessible(true);
        return (TaiyiAgent) method.invoke(worker, flowId);
    }

    private static boolean field(DigitalWorker worker, String name) throws Exception {
        Field field = DigitalWorker.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(worker);
    }

    @Test
    void defaultWorkerDoesNotRegisterRequestUserAction(@TempDir Path workspace) throws Exception {
        // Counter-proof: without the explicit opt-in the tool stays absent.
        DigitalWorker worker = builder(workspace).build();
        TaiyiAgent agent = null;
        try {
            assertFalse(field(worker, "requestUserActionEnabled"));
            agent = newAgent(worker, "flow-1");
            assertFalse(agent.getPluginManager().hasHandler("request_user_action"));
        } finally {
            if (agent != null) agent.shutdown();
            worker.stop();
        }
    }

    @Test
    void enabledWorkerRegistersToolAndDegradesWhenPlatformUnsupported(@TempDir Path workspace) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/config", exchange -> {
            byte[] response = "{\"feature_flags\":{\"support_suspend\":false}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        DigitalWorker worker = DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .auth(WorkerAuth.apiKey("test-key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .enableRequestUserAction()
                .build();
        TaiyiAgent agent = null;
        try {
            assertTrue(field(worker, "requestUserActionEnabled"));
            agent = newAgent(worker, "flow-1");
            assertTrue(agent.getPluginManager().hasHandler("request_user_action"));
            ToolResult result = agent.getPluginManager().execute(
                    ToolExecutionContext.builder("flow-1", "session-1").build(),
                    new ToolCall("call-1", "request_user_action", MAPPER.createObjectNode()
                            .put("title", "登录某某平台").put("reason", "需要本人登录")));
            assertFalse(result.isSuspended());
            assertEquals(io.taiyiflow.sdk.plugins.interaction.RequestUserActionPlugin.UNSUPPORTED_MESSAGE,
                    result.getError());
        } finally {
            server.stop(0);
            if (agent != null) agent.shutdown();
            worker.stop();
        }
    }

    @Test
    void enabledWorkerSuspendsWhenPlatformSupports(@TempDir Path workspace) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/config", exchange -> {
            byte[] response = "{\"feature_flags\":{\"support_suspend\":true}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        DigitalWorker worker = DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .auth(WorkerAuth.apiKey("test-key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .enableRequestUserAction()
                .build();
        TaiyiAgent agent = null;
        try {
            agent = newAgent(worker, "flow-1");
            ToolResult result = agent.getPluginManager().execute(
                    ToolExecutionContext.builder("flow-1", "session-1").build(),
                    new ToolCall("call-1", "request_user_action", MAPPER.createObjectNode()
                            .put("title", "登录某某平台").put("reason", "需要本人登录")
                            .put("url", "https://portal.example/login")));
            assertTrue(result.isSuspended(), result::getError);
            assertEquals("login", result.getSuspend().getResult().path("attention").path("kind").asText());
            assertEquals("https://portal.example/login",
                    result.getSuspend().getResult().path("attention").path("url").asText());
        } finally {
            server.stop(0);
            if (agent != null) agent.shutdown();
            worker.stop();
        }
    }

    @Test
    void primaryCliMayEnableRequestUserAction(@TempDir Path workspace) throws Exception {
        // AT-D6: unlike schedule tools, no collaboration route is required — PRIMARY_CLI builds fine.
        DigitalWorker worker = builder(workspace).role(WorkerRole.PRIMARY_CLI)
                .enableRequestUserAction().build();
        TaiyiAgent agent = null;
        try {
            assertTrue(field(worker, "requestUserActionEnabled"));
            agent = newAgent(worker, "flow-1");
            assertTrue(agent.getPluginManager().hasHandler("request_user_action"));
        } finally {
            if (agent != null) agent.shutdown();
            worker.stop();
        }
    }

    @Test
    void requestUserActionDoesNotRequireBuiltinShellTools(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = builder(workspace).enableRequestUserAction().build();
        TaiyiAgent agent = null;
        try {
            agent = newAgent(worker, "flow-1");
            assertTrue(agent.getPluginManager().hasHandler("request_user_action"));
            assertFalse(agent.getPluginManager().hasHandler("shell"));
        } finally {
            if (agent != null) agent.shutdown();
            worker.stop();
        }
    }
}