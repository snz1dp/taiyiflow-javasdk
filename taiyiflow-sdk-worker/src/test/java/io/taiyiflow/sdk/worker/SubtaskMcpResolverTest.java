package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubtaskMcpResolverTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<JsonNode> firstFrame = new AtomicReference<>();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            firstFrame.set(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"child-result\",\"run_id\":\"child-run\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void resolvesOnlyServerNamesFromTheFrozenSnapshot() throws Exception {
        ObjectNode payload = subtask();
        ObjectNode command = (ObjectNode) payload.required("command_payload");
        command.putArray("available_tools").add("search");
        command.putObject("features").putArray("client_mcp_server_names")
                .add("safe").add("").add("safe").add("missing");
        AtomicReference<String> resolvedFlow = new AtomicReference<>();
        AtomicReference<Set<String>> resolvedNames = new AtomicReference<>();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(this::agent)) {
            handler.subtaskMcpResolver((flowId, names) -> {
                resolvedFlow.set(flowId);
                resolvedNames.set(names);
                ObjectNode resolved = mapper.createObjectNode();
                resolved.putObject("safe").put("url", "https://safe.example").put("token", "memory-only");
                resolved.putObject("not-allowed").put("token", "must-not-leak");
                return resolved;
            });

            ObjectNode result = (ObjectNode) handler.execute(
                    CollaborationPlugin.taskFromPayload(payload, "remote_task"), progress -> { });

            assertEquals("child-result", result.required("text").asText());
            assertEquals("flow-1", resolvedFlow.get());
            assertEquals(Set.of("safe", "missing"), resolvedNames.get());
            JsonNode servers = firstFrame.get().required("client_mcp_servers");
            assertEquals("https://safe.example", servers.required("safe").required("url").asText());
            assertFalse(servers.has("missing"));
            assertFalse(servers.has("not-allowed"));
            assertFalse(firstFrame.get().toString().contains("must-not-leak"));
        }
    }

    @Test
    void detachedSubtaskStillInheritsCapabilitiesAndResolvesMcp() throws Exception {
        ObjectNode payload = subtask();
        ObjectNode command = (ObjectNode) payload.required("command_payload");
        command.put("wait_for_completion", false);
        command.putArray("available_tools").add("search");
        ObjectNode features = command.putObject("features")
                .put("reasoning", true)
                .put("internet_search", false)
                .put("model", "parent-model");
        features.putObject("knowledge_scopes").put("scope", "team");
        features.putArray("knowledge_docs").add("doc-1");
        features.putArray("requested_skill_names").add("review");
        features.putArray("client_mcp_server_names").add("safe");
        AtomicInteger resolutions = new AtomicInteger();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(this::agent)) {
            handler.subtaskMcpResolver((flowId, names) -> {
                resolutions.incrementAndGet();
                assertEquals(Set.of("safe"), names);
                ObjectNode resolved = mapper.createObjectNode();
                resolved.putObject("safe").put("url", "https://safe.example");
                return resolved;
            });

            handler.execute(CollaborationPlugin.taskFromPayload(payload, "remote_task"), progress -> { });

            assertEquals(1, resolutions.get());
            JsonNode request = firstFrame.get();
            assertTrue(request.required("reasoning").asBoolean());
            assertFalse(request.required("internet_search").asBoolean());
            assertEquals("team", request.required("knowledge_scopes").required("scope").asText());
            assertEquals("doc-1", request.required("knowledge_docs").get(0).asText());
            assertEquals("review", request.required("requested_skill_names").get(0).asText());
            assertEquals("parent-model", request.required("model").asText());
            assertEquals("search", request.required("available_tools").get(0).asText());
            assertEquals("https://safe.example", request.required("client_mcp_servers")
                    .required("safe").required("url").asText());
            assertEquals("child-run", request.required("run_id").asText());
            assertEquals("parent-run", request.required("parent_id").asText());
            assertFalse(request.has("wait_for_completion"));
        }
    }

    private TaiyiAgent agent(String flowId) {
        return TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .accessToken(() -> "token")
                .flowId(flowId)
                .streamProtocol(StreamProtocol.SSE)
                .recoveryPolicy(RecoveryPolicy.MANUAL)
                .build();
    }

    private ObjectNode subtask() {
        ObjectNode payload = mapper.createObjectNode()
                .put("task_id", "child-task")
                .put("task_kind", "dialogue_subtask")
                .put("version", 1)
                .put("child_session_id", "child-session")
                .put("child_run_id", "child-run")
                .put("source_session_id", "parent-session")
                .put("source_run_id", "parent-run");
        payload.putObject("command_payload")
                .put("flow_id", "flow-1")
                .put("input_value", "child-input")
                .put("request_mode", "plan");
        return payload;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
