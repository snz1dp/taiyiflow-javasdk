package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.RequestDefaults;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgentSessionRequestDefaultsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @TempDir Path temp;

    private HttpServer capturingServer(List<JsonNode> bodies) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/run/flow/stream", exchange -> {
            bodies.add(MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] response = "event: close\ndata: {\"run_finished\":true}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static CountDownLatch closedLatch(AgentSession session) {
        CountDownLatch closed = new CountDownLatch(1);
        session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
            @Override public void onClose(String sessionId, String reason) { closed.countDown(); }
        });
        return closed;
    }

    @Test
    void firstFrameCarriesDefaultsAndExplicitInstructions() throws Exception {
        Files.writeString(temp.resolve("AGENTS.md"), "project rule");
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = capturingServer(bodies);
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE)
                .requestDefaults(RequestDefaults.builder().model("qwen-max").build())
                .instructionDirectories(List.of(temp))
                .build();
        try {
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = closedLatch(session);
            session.chat("hello");
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            JsonNode sent = bodies.get(0);
            assertEquals("chat", sent.required("input_type").asText());
            assertEquals("chat", sent.required("output_type").asText());
            assertFalse(sent.required("agent_auto_loop_enabled").asBoolean());
            assertEquals("qwen-max", sent.required("model").asText());
            assertFalse(sent.has("image_generation_enabled"));
            String merged = sent.required("client_instructions").required("merged").asText();
            assertTrue(merged.contains("[Instructions from AGENTS.md (project, priority 20)]\nproject rule"));
            assertFalse(merged.contains(temp.toAbsolutePath().toString()));
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void extraInstructionsFollowTheInstructionFilesAndStayOutOfTheMessage() throws Exception {
        Files.writeString(temp.resolve("AGENTS.md"), "project rule");
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = capturingServer(bodies);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        TaiyiAgent withFiles = TaiyiAgent.builder().baseUrl(baseUrl).apiKey("key").flowId("flow")
                .streamProtocol(StreamProtocol.SSE).instructionDirectories(List.of(temp))
                .extraClientInstructions("deliver hint").build();
        TaiyiAgent bare = TaiyiAgent.builder().baseUrl(baseUrl).apiKey("key").flowId("flow")
                .streamProtocol(StreamProtocol.SSE).extraClientInstructions("deliver hint").build();
        try {
            AgentSession session = withFiles.newSession("session");
            CountDownLatch closed = closedLatch(session);
            session.chat("hello");
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            JsonNode pkg = bodies.get(0).required("client_instructions");
            assertEquals(1, pkg.required("layers").size());
            assertEquals(1, pkg.required("layers").size());
            assertTrue(pkg.required("merged").asText().endsWith("project rule\n\ndeliver hint"));
            assertEquals("hello", bodies.get(0).required("input_value").asText());

            AgentSession bareSession = bare.newSession("session");
            CountDownLatch bareClosed = closedLatch(bareSession);
            bareSession.chat("hello");
            assertTrue(bareClosed.await(5, TimeUnit.SECONDS));
            assertEquals("deliver hint", bodies.get(1).required("client_instructions").asText());
            assertEquals("hello", bodies.get(1).required("input_value").asText());
        } finally {
            withFiles.shutdown();
            bare.shutdown();
            server.stop(0);
        }
    }

    @Test
    void instructionsDisabledByDefaultAndPerRequestPackageWins() throws Exception {
        Files.writeString(temp.resolve("AGENTS.md"), "project rule");
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = capturingServer(bodies);
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE)
                .build();
        try {
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = closedLatch(session);
            session.chat("hello");
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            assertFalse(bodies.get(0).has("client_instructions"));

            AgentSession explicit = agent.newSession("session-2");
            CountDownLatch closed2 = closedLatch(explicit);
            ChatRequest request = new ChatRequest("hello", "session-2");
            request.setClientInstructions(MAPPER.readTree("{\"layers\":[],\"merged\":\"explicit\"}"));
            explicit.chat(request);
            assertTrue(closed2.await(5, TimeUnit.SECONDS));
            assertEquals("explicit", bodies.get(1).required("client_instructions").required("merged").asText());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void clientTypeDefaultsToDeviceAndHonorsOverrides() throws Exception {
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = capturingServer(bodies);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        TaiyiAgent defaultAgent = TaiyiAgent.builder().baseUrl(baseUrl)
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE).build();
        TaiyiAgent desktopAgent = TaiyiAgent.builder().baseUrl(baseUrl)
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE).clientType("desktop").build();
        try {
            assertEquals("device", defaultAgent.getClientType());
            AgentSession first = defaultAgent.newSession("s1");
            first.chat("a");
            assertTrue(first.await(java.time.Duration.ofSeconds(5)));
            assertEquals("device", bodies.get(0).required("client_type").asText());

            AgentSession second = desktopAgent.newSession("s2");
            second.chat("b");
            assertTrue(second.await(java.time.Duration.ofSeconds(5)));
            assertEquals("desktop", bodies.get(1).required("client_type").asText());

            AgentSession third = desktopAgent.newSession("s3");
            ChatRequest request = new ChatRequest("c", "s3");
            request.setClientType("custom");
            third.chat(request);
            assertTrue(third.await(java.time.Duration.ofSeconds(5)));
            assertEquals("custom", bodies.get(2).required("client_type").asText());
        } finally {
            defaultAgent.shutdown();
            desktopAgent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void firstFrameCarriesClientEnvironmentHintAndOverridesCallerKey() throws Exception {
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = capturingServer(bodies);
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE).workspace(temp)
                .clientKind("assistant").build();
        try {
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = closedLatch(session);
            ChatRequest request = new ChatRequest("hello", "session");
            java.util.Map<String, JsonNode> tweaks = new java.util.LinkedHashMap<>();
            tweaks.put("custom", MAPPER.readTree("1"));
            tweaks.put("taiyiflow_environment", MAPPER.readTree("\"caller\""));
            request.setTweaks(tweaks);
            session.chat(request);
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            JsonNode sent = bodies.get(0).required("tweaks");
            assertEquals(1, sent.required("custom").asInt());
            String hint = sent.required("taiyiflow_environment").asText();
            assertTrue(hint.startsWith("<taiyiflow_environment>\n"));
            assertTrue(hint.endsWith("\n</taiyiflow_environment>"));
            assertTrue(hint.contains("\n执行目标: client\n客户端类型: assistant\n"));
            assertTrue(hint.contains("\n工作目录: " + agent.workspaceFor("flow", "session") + "\n"));
            assertTrue(hint.contains("\n操作系统: " + io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.goos() + "\n"));
            assertTrue(hint.contains("\nCPU架构: " + io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.goarch() + "\n"));
            for (String line : hint.split("\n")) {
                if (line.startsWith("可用工具: ")) {
                    assertTrue(line.matches("可用工具: (node [^,]+(, )?|python3 [^,]+(, )?|rg [^,]+(, )?|uv [^,]+(, )?)*"));
                }
            }
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void clientEnvironmentHintBuildsWithoutToolsAndWithoutWorkingDir() {
        String hint = io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.build(null, "", "");
        assertEquals("<taiyiflow_environment>\n"
                + "操作系统: " + io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.goos() + "\n"
                + "CPU架构: " + io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.goarch() + "\n"
                + "工作目录: (未设置)\n"
                + "执行目标: client\n"
                + "</taiyiflow_environment>", hint);
        assertTrue(io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.build(temp, "node v20.19.4", "")
                .endsWith("工作目录: " + temp + "\n执行目标: client\n可用工具: node v20.19.4\n</taiyiflow_environment>"));
        for (String kind : List.of("assistant", "agentbot", "text")) {
            assertTrue(io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.build(temp, "", kind)
                    .endsWith("工作目录: " + temp + "\n执行目标: client\n客户端类型: " + kind + "\n</taiyiflow_environment>"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> TaiyiAgent.builder().clientKind("desktop"));
    }

    @Test
    void retryReusesRequestOptionsSnapshot() throws Exception {
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = capturingServer(bodies);
        TaiyiAgent agent = TaiyiAgent.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key").flowId("flow").streamProtocol(StreamProtocol.SSE)
                .requestDefaults(RequestDefaults.builder()
                        .model("qwen-max")
                        .groupId("group-1")
                        .relationSessions(List.of("related-1"))
                        .imageGeneration(RequestDefaults.ImageGeneration.ON)
                        .build())
                .build();
        try {
            AgentSession session = agent.newSession("session");
            CountDownLatch closed = closedLatch(session);
            session.chat("hello");
            assertTrue(closed.await(5, TimeUnit.SECONDS));

            CountDownLatch retried = closedLatch(session);
            session.retry();
            assertTrue(retried.await(5, TimeUnit.SECONDS));
            JsonNode second = bodies.get(1);
            assertEquals("qwen-max", second.required("model").asText());
            assertEquals("group-1", second.required("group_id").asText());
            assertEquals("related-1", second.required("relation_sessions").get(0).asText());
            assertTrue(second.required("image_generation_enabled").asBoolean());
            assertEquals("chat", second.required("input_type").asText());
            assertFalse(second.required("agent_auto_loop_enabled").asBoolean());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }
}