package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.ToolDefinition;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-TOOLS regression: client tools bind to the model only through client_mcp_servers;
 * available_tools must carry the derived c_{server}_{tool} names (Electron
 * buildAvailableToolsList), never definition objects (the backend's server-side MCP
 * tool-ID selector silently drops those).
 */
class AgentSessionClientToolBindingTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void firstFrameBindsClientToolsThroughClientMcpServersAndNames() throws Exception {
        AtomicReference<JsonNode> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/flow/metadata", exchange -> {
            byte[] response = "{\"id\":\"flow\",\"features\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/api/v1/run/flow/stream", exchange -> {
            body.set(MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] response = "event: close\ndata: {\"run_finished\":true}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE)
                // H1 fail-closed READONLY hides unclassified custom tools; this test exercises
                // tool binding/execution, so run under AUTO like an executing digital worker.
                .permissionPolicy(io.taiyiflow.sdk.hooks.PermissionPolicy.AUTO).build();
        var schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("text").put("type", "string");
        schema.putArray("required").add("text");
        agent.getPluginManager().register(
                new ToolDefinition("echo_text", "Echo text back", schema),
                call -> ToolResult.success(call.getId(), MAPPER.createObjectNode().put("echo", "ok")));
        try {
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = new CountDownLatch(1);
            session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
            });
            session.chat("hello");
            assertTrue(closed.await(5, TimeUnit.SECONDS));

            JsonNode sent = body.get();
            // client_mcp_servers carries the definitions grouped under the local server.
            JsonNode servers = sent.required("client_mcp_servers");
            assertTrue(servers.has("local"));
            JsonNode def = servers.get("local").get(0);
            assertEquals("echo_text", def.required("name").asText());
            assertEquals("Echo text back", def.required("description").asText());
            assertTrue(def.required("input_schema").isObject());
            // available_tools carries only the c_{server}_{tool} names, not definitions.
            JsonNode names = sent.required("available_tools");
            assertEquals(1, names.size());
            assertEquals("c_local_echo_text", names.get(0).asText());
            assertTrue(names.get(0).isTextual());
            // RunContext retains both for drift-free attach/resume/retry/repeat.
            RunContext context = ((AgentSessionImpl) session).getRunContext();
            assertEquals("c_local_echo_text", context.getAvailableTools().get(0).asText());
            assertEquals("echo_text", context.getClientMcpServers().get("local").get(0).path("name").asText());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    /** D9: platform MCP tool groups (raw tool names) merge with the local group in the first frame. */
    @Test
    void agentClientToolGroupsMergeWithLocalTools() throws Exception {
        AtomicReference<JsonNode> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/flow/stream", exchange -> {
            body.set(MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] response = "event: close\ndata: {\"run_finished\":true}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE).build();
        try {
            var lookup = MAPPER.createObjectNode().put("name", "lookup").put("description", "Lookup");
            lookup.putObject("input_schema").put("type", "object");
            agent.getClientToolGroups().put("weather", new java.util.ArrayList<>(List.of(lookup)));
            agent.getClientToolGroups().put("empty", new java.util.ArrayList<>());
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = new CountDownLatch(1);
            session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
            });
            session.chat("hello");
            assertTrue(closed.await(5, TimeUnit.SECONDS));

            JsonNode servers = body.get().required("client_mcp_servers");
            // No local tool is registered: the empty local group is dropped, platform groups stay.
            assertFalse(servers.has("local"));
            assertFalse(servers.has("empty"));
            assertEquals("lookup", servers.get("weather").get(0).path("name").asText());
            JsonNode names = body.get().required("available_tools");
            assertEquals(1, names.size());
            assertEquals("c_weather_lookup", names.get(0).asText());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void explicitCallerClientMcpServersIsPreservedWithoutRewrapping() throws Exception {
        AtomicReference<JsonNode> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/flow/stream", exchange -> {
            body.set(MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] response = "event: close\ndata: {\"run_finished\":true}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE)
                // H1 fail-closed READONLY hides unclassified custom tools; this test exercises
                // tool binding/execution, so run under AUTO like an executing digital worker.
                .permissionPolicy(io.taiyiflow.sdk.hooks.PermissionPolicy.AUTO).build();
        try {
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = new CountDownLatch(1);
            session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
            });
            ChatRequest request = new ChatRequest("hello", "session");
            var custom = MAPPER.createObjectNode();
            custom.putArray("device").addObject().put("name", "probe");
            request.setClientMcpServers(custom);
            request.setAvailableTools(List.of(MAPPER.getNodeFactory().textNode("c_device_probe")));
            session.chat(request);
            assertTrue(closed.await(5, TimeUnit.SECONDS));

            JsonNode sent = body.get();
            // Caller-supplied server grouping and names pass through untouched.
            assertEquals("probe", sent.required("client_mcp_servers").get("device").get(0).path("name").asText());
            assertEquals("c_device_probe", sent.required("available_tools").get(0).asText());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }
}