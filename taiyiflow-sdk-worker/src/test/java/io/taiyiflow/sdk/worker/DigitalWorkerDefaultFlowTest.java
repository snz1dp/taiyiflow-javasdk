package io.taiyiflow.sdk.worker;

import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.transport.rest.ConfigClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.transport.rest.ServiceConfig;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Default-flow fallback wiring: explicit value reaches the task handler at build time;
 * SERVER_DEFAULT resolves /config default_flow_id at start() and degrades to fail-fast
 * (never guesses) when /config is unavailable or lacks the field.
 */
class DigitalWorkerDefaultFlowTest {

    private static DigitalWorker worker(Path workspace, String defaultFlowId) {
        DigitalWorker.Builder builder = DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:1")
                .auth(WorkerAuth.apiKey("test-key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { });
        if (defaultFlowId != null) {
            builder.defaultFlowId(defaultFlowId);
        }
        return builder.build();
    }

    private static String handlerDefaultFlow(DigitalWorker worker) throws Exception {
        Field handlerField = DigitalWorker.class.getDeclaredField("agentSessionTaskHandler");
        handlerField.setAccessible(true);
        AgentSessionTaskHandler handler = (AgentSessionTaskHandler) handlerField.get(worker);
        Field flowField = AgentSessionTaskHandler.class.getDeclaredField("defaultFlowId");
        flowField.setAccessible(true);
        return (String) flowField.get(handler);
    }

    private static ServiceConfig serviceConfig(String json) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/config", exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            RestClient rest = new RestClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    "key", Duration.ofSeconds(2));
            return new ConfigClient(rest).getServiceConfig();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitDefaultFlowReachesTaskHandlerAtBuildTime(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, "fallback-flow");
        try {
            assertEquals("fallback-flow", handlerDefaultFlow(worker));
            // SERVER_DEFAULT resolution must not overwrite an explicit fallback.
            worker.resolveServerDefaultFlow(serviceConfig("{\"default_flow_id\":\"server-flow\"}"));
            assertEquals("fallback-flow", handlerDefaultFlow(worker));
        } finally {
            worker.stop();
        }
    }

    @Test
    void serverDefaultResolvesFromConfigAtStart(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, DigitalWorker.USE_SERVER_DEFAULT_FLOW);
        try {
            // Before start(): the sentinel is NOT handed to the handler as a flow id.
            assertNull(handlerDefaultFlow(worker));
            worker.resolveServerDefaultFlow(serviceConfig("{\"default_flow_id\":\"server-flow\"}"));
            assertEquals("server-flow", handlerDefaultFlow(worker));
        } finally {
            worker.stop();
        }
    }

    @Test
    void serverDefaultWithoutConfigKeepsFailFast(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, DigitalWorker.USE_SERVER_DEFAULT_FLOW);
        try {
            // /config unavailable (null) → fallback stays unset, no guessing.
            worker.resolveServerDefaultFlow(null);
            assertNull(handlerDefaultFlow(worker));
            // /config present but default_flow_id missing → requiredText throws; degrade to fail-fast.
            worker.resolveServerDefaultFlow(serviceConfig("{}"));
            assertNull(handlerDefaultFlow(worker));
        } finally {
            worker.stop();
        }
    }

    @Test
    void noDefaultConfiguredKeepsFailFast(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, null);
        try {
            assertNull(handlerDefaultFlow(worker));
            worker.resolveServerDefaultFlow(serviceConfig("{\"default_flow_id\":\"server-flow\"}"));
            // Counter-proof: without an opted-in fallback the server default is never adopted.
            assertNull(handlerDefaultFlow(worker));
        } finally {
            worker.stop();
        }
    }

    @Test
    void blankDefaultFlowIsRejectedAtBuilder() {
        assertThrows(IllegalArgumentException.class,
                () -> DigitalWorker.builder().defaultFlowId(" "));
    }

}