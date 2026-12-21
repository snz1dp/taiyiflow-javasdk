package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.codemode.CodeMode;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Captures the first frame and the tool discovery query of a run against a stub server. */
class AgentSessionCodeModeSupplyTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class StubServer implements AutoCloseable {
        final HttpServer server;
        final AtomicReference<JsonNode> body = new AtomicReference<>();
        final AtomicReference<String> listQuery = new AtomicReference<>();
        final List<String> paths = new ArrayList<>();

        StubServer() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/run/flow/stream", exchange -> {
                paths.add("stream");
                body.set(MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                byte[] response = "event: close\ndata: {\"run_finished\":true}\n\n".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.createContext("/api/v1/run/flow/metadata", exchange -> {
                byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.createContext("/api/v1/agents/client/tool/list", exchange -> {
                paths.add("list");
                listQuery.set(exchange.getRequestURI().getRawQuery());
                ObjectNode tool = MAPPER.createObjectNode().put("name", "p_search").put("description", "服务端搜索");
                tool.putObject("parameters").put("type", "object");
                ObjectNode payload = MAPPER.createObjectNode().put("code", 0);
                payload.putArray("tools").add(tool);
                byte[] response = MAPPER.writeValueAsBytes(payload);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static TaiyiAgent agent(StubServer stub, boolean codeMode) {
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl(stub.baseUrl()).apiKey("key").flowId("flow")
                .streamProtocol(StreamProtocol.SSE).codeModeEnabled(codeMode).build();
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        agent.getPluginManager().register(
                new io.taiyiflow.sdk.transport.envelope.ToolDefinition("read_file", "读文件", schema, null, null),
                call -> io.taiyiflow.sdk.transport.envelope.ToolResult.success(call.getId(), MAPPER.createObjectNode()));
        ObjectNode docs = MAPPER.createObjectNode().put("name", "search").put("description", "文档搜索");
        agent.getClientToolGroups().put("docs", List.of(docs));
        return agent;
    }

    private static ChatRequest request() {
        ChatRequest request = new ChatRequest("hello", "session");
        request.setRequestType("agent");
        request.setClientType("electron");
        request.setKnowledgeScopes(MAPPER.createArrayNode().add("scope-a"));
        request.setClientInstructions(MAPPER.getNodeFactory().textNode("base"));
        return request;
    }

    private static List<String> toolNames(JsonNode tools) {
        List<String> names = new ArrayList<>();
        tools.forEach(item -> names.add(item.isTextual() ? item.asText() : item.path("name").asText()));
        return names;
    }

    @Test
    void codeModeSupplyListsScriptNamesKeepsRunCodeDirectAndDiscoversServerTools() throws Exception {
        try (StubServer stub = new StubServer()) {
            TaiyiAgent agent = agent(stub, true);
            try {
                AgentSession session = agent.newSession("session");
                CountDownLatch closed = new CountDownLatch(1);
                session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                    @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
                });
                ChatRequest request = request();
                session.chat(request);
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                JsonNode sent = stub.body.get();

                List<String> available = toolNames(sent.required("available_tools"));
                assertTrue(available.containsAll(List.of("c_local_read_file", "c_docs_search", "c_local_run_code")), available.toString());
                assertFalse(available.contains("read_file"), "bare local names are replaced by their script form");
                assertFalse(available.contains("ask_user"), "conversation controls are direct-call only");
                assertEquals(1, available.stream().filter("c_local_run_code"::equals).count());

                JsonNode local = sent.required("client_mcp_servers").required("local");
                List<String> direct = toolNames(local);
                assertTrue(direct.contains("run_code"));
                assertFalse(direct.contains("read_file"), direct.toString());
                JsonNode runCode = null;
                for (JsonNode item : local) {
                    if ("run_code".equals(item.path("name").asText())) {
                        runCode = item;
                    }
                }
                assertNotNull(runCode);
                assertTrue(runCode.path("waiting_for_response").asBoolean());
                assertEquals("object", runCode.path("input_schema").path("type").asText());
                assertEquals("code", runCode.path("input_schema").path("required").get(0).asText());
                assertFalse(sent.required("client_mcp_servers").has("docs"),
                        "script-callable groups are not sent as direct tools");

                String query = stub.listQuery.get();
                assertNotNull(query);
                assertTrue(query.contains("client_type=electron"), query);
                assertTrue(query.contains("client_tools=c_local_read_file"), query);
                assertTrue(query.contains("client_tools=c_docs_search"), query);
                assertTrue(query.contains("knowledge_scopes=scope-a"), query);

                JsonNode instructions = sent.required("client_instructions");
                assertTrue(instructions.path("merged").asText().startsWith(
                        "base\n\n[Instructions from code-mode (code_mode, priority 14)]\n## 代码模式\n"),
                        instructions.path("merged").asText());
                JsonNode layer = instructions.path("layers").get(0);
                assertEquals("code-mode", layer.path("file_path").asText());
                String content = layer.path("content").asText();
                assertTrue(content.contains("### 脚本可调的客户端工具"), content);
                assertTrue(content.contains("- c_local_read_file："), content);
                assertFalse(content.contains("- c_local_ask_user："), content);
                assertTrue(content.contains("### 可调的服务端工具"), content);
                assertTrue(content.contains("- p_search：服务端搜索（参数："), content);
                assertEquals(List.of("list", "stream"), stub.paths, "discovery runs before the first frame");
            } finally {
                agent.shutdown();
            }
        }
    }

    @Test
    void withoutCodeModeTheRegularSupplyIsSentAndNoDiscoveryHappens() throws Exception {
        try (StubServer stub = new StubServer()) {
            TaiyiAgent agent = agent(stub, false);
            try {
                AgentSession session = agent.newSession("session");
                CountDownLatch closed = new CountDownLatch(1);
                session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                    @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
                });
                session.chat(request());
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                JsonNode sent = stub.body.get();

                List<String> available = toolNames(sent.required("available_tools"));
                assertTrue(available.contains("c_local_read_file"), available.toString());
                assertFalse(available.contains("c_local_run_code"), available.toString());
                List<String> direct = toolNames(sent.required("client_mcp_servers").required("local"));
                assertTrue(direct.contains("read_file"), direct.toString());
                assertFalse(direct.contains(CodeMode.RUN_CODE_TOOL_NAME), direct.toString());
                assertTrue(sent.path("client_instructions").isTextual());
                assertEquals("base", sent.path("client_instructions").asText());
                assertEquals(List.of("stream"), stub.paths);
            } finally {
                agent.shutdown();
            }
        }
    }

    @Test
    void askModeKeepsTheRegularSupplyEvenWhenCodeModeIsOn() throws Exception {
        try (StubServer stub = new StubServer()) {
            TaiyiAgent agent = agent(stub, true);
            try {
                AgentSession session = agent.newSession("session");
                CountDownLatch closed = new CountDownLatch(1);
                session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                    @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
                });
                ChatRequest request = request();
                request.setRequestType("ask");
                session.chat(request);
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                List<String> available = toolNames(stub.body.get().required("available_tools"));
                assertTrue(available.contains("c_local_read_file"), available.toString());
                assertFalse(available.contains("c_local_run_code"), available.toString());
                assertEquals(List.of("stream"), stub.paths);
            } finally {
                agent.shutdown();
            }
        }
    }
}
