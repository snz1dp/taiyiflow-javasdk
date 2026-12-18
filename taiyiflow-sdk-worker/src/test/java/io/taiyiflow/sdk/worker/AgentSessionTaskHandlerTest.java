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
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.hooks.StreamHook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentSessionTaskHandlerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(serverExecutor);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    @Test
    void collectsResultAndReusesResolvedSessionWithLatestToken() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        List<String> authorizations = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            int currentTurn = turn.incrementAndGet();
            if (currentTurn == 1) {
                exchange.getResponseHeaders().set("X-TaiyiFlow-Session-id", "server-session");
            }
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"result-" + currentTurn
                    + "\",\"run_id\":\"run-" + currentTurn + "\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();
        AtomicReference<String> token = new AtomicReference<>("old-token");
        AtomicInteger agents = new AtomicInteger();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> {
            agents.incrementAndGet();
            return agent(flowId, token::get);
        })) {
            ObjectNode first = (ObjectNode) handler.execute(task("first"), progress -> { });
            token.set("new-token");
            ObjectNode second = (ObjectNode) handler.execute(task("second"), progress -> { });

            assertEquals("result-1", first.required("text").asText());
            assertEquals("run-1", first.required("run_id").asText());
            assertEquals("server-session", first.required("session_id").asText());
            assertEquals("result-2", second.required("text").asText());
            assertEquals("run-2", second.required("run_id").asText());
            assertEquals(1, agents.get());
            assertEquals(List.of("Bearer old-token", "Bearer new-token"), authorizations);
            assertEquals("client-session", requests.get(0).required("session_id").asText());
            assertEquals("server-session", requests.get(1).required("session_id").asText());
            assertEquals("second", requests.get(1).required("input_value").asText());
        }
    }

    @Test
    void protocolErrorIsNotReportedAsSuccessfulResult() throws Exception {
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: error\ndata: {\"error\":\"boom\"}\n\n"));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> handler.execute(task("run"), progress -> { }));
            assertTrue(error.getMessage().contains("boom"));
        }
    }

    @Test
    void pauseAndResumeUseRealSessionControls() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch workingReceived = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        AtomicInteger turn = new AtomicInteger();
        AtomicInteger pauseCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (turn.incrementAndGet() == 1) {
                holdFirstStream(exchange, firstRequest, streamRelease);
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            pauseCalls.incrementAndGet();
            respond(exchange, 202, "{\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"status\":\"paused\",\"checkpoint_id\":\"checkpoint-1\"}");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        AtomicReference<TaskControl> control = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.MANUAL)
                        .onStream(new StreamHook() {
                            @Override
                            public void onChunk(String ignored, String chunk) {
                                if ("working".equals(chunk)) {
                                    workingReceived.countDown();
                                }
                            }
                        })
                        .build())) {
            handler.onControl((task, value) -> control.set(value), (task, value) -> value.invalidate());
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(firstRequest.await(2, TimeUnit.SECONDS));
            // The mock resume stream does not re-deliver events, so pause must wait until the
            // client consumed "working"; the server-side flush alone does not guarantee that.
            assertTrue(workingReceived.await(2, TimeUnit.SECONDS));

            control.get().pause();
            streamRelease.countDown();
            control.get().resume();

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("workingresumed", completed.required("text").asText());
            assertEquals(1, pauseCalls.get());
            assertEquals(2, requests.size());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
            assertEquals("checkpoint-1", requests.get(1).required("checkpoint_id").asText());
            control.get().resume();
            assertEquals(2, requests.size());
        } finally {
            streamRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void cancelTerminatesRunAndInvalidatesStaleControl() throws Exception {
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        AtomicInteger cancelCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            holdFirstStream(exchange, firstRequest, streamRelease);
        });
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            cancelCalls.incrementAndGet();
            respond(exchange, 202, "{\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"status\":\"cancel_requested\"}");
        });
        server.start();
        AtomicReference<TaskControl> control = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.onControl((task, value) -> control.set(value), (task, value) -> value.invalidate());
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(firstRequest.await(2, TimeUnit.SECONDS));

            control.get().cancel();
            streamRelease.countDown();

            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof TaskCancelledException);
            assertEquals(1, cancelCalls.get());
            control.get().cancel();
            assertEquals(1, cancelCalls.get());
        } finally {
            streamRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void pendingCancelAtControlRegistrationPreventsStreamStart() throws Exception {
        AtomicInteger streamCalls = new AtomicInteger();
        AtomicInteger cancelCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            streamCalls.incrementAndGet();
            respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            cancelCalls.incrementAndGet();
            respond(exchange, 202, "{\"status\":\"cancel_requested\"}");
        });
        server.start();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            // Simulates TaskExecutor.registerControl replaying a cancel that arrived before start.
            handler.onControl((task, control) -> {
                try {
                    control.cancel();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, (task, control) -> control.invalidate());

            assertThrows(TaskCancelledException.class, () -> handler.execute(task("run"), progress -> { }));
            assertEquals(0, streamCalls.get());
            assertEquals(0, cancelCalls.get(), "no run exists yet, so no remote cancel is issued");
        }
    }

    @Test
    void dialogueSubtaskUsesFrozenCapabilitiesAndFiltersMcpResolver() throws Exception {
        AtomicReference<JsonNode> request = new AtomicReference<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            request.set(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"child-result\",\"run_id\":\"child-run\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.subtaskMcpResolver((flowId, names) -> {
                ObjectNode resolved = mapper.createObjectNode();
                resolved.putObject("safe").put("url", "https://safe.example").put("token", "memory-only");
                resolved.putObject("not-allowed").put("token", "must-not-leak");
                return resolved;
            });
            ObjectNode result = (ObjectNode) handler.execute(subtask("plan"), progress -> { });

            assertEquals("child-result", result.path("text").asText());
            assertEquals("child-session", request.get().path("session_id").asText());
            assertEquals("child-run", request.get().path("run_id").asText());
            assertEquals("parent-run", request.get().path("parent_id").asText());
            assertEquals("plan", request.get().path("request_type").asText());
            assertEquals("search", request.get().path("available_tools").get(0).asText());
            assertEquals("review", request.get().path("requested_skill_names").get(0).asText());
            assertTrue(request.get().path("client_mcp_servers").has("safe"));
            assertFalse(request.get().path("client_mcp_servers").has("not-allowed"));
            assertFalse(request.get().toString().contains("must-not-leak"));
        }
    }

    @Test
    void dialogueSubtaskRejectsInvalidModeBeforeStartingRun() throws Exception {
        AtomicInteger streams = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            streams.incrementAndGet();
            respond(exchange, 500, "unexpected");
        });
        server.start();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> handler.execute(subtask("invalid"), progress -> { }));
            assertTrue(error.getMessage().contains("request_mode"));
            assertEquals(0, streams.get());
        }
    }

    @Test
    void platformResumeNotificationResumesCheckpointAndAcksAcceptedOnFirstEvent() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            int currentTurn = turn.incrementAndGet();
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"turn-" + currentTurn
                    + "\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        AtomicInteger agents = new AtomicInteger();
        List<String> acks = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> {
            agents.incrementAndGet();
            return agent(flowId, () -> "token");
        })) {
            handler.execute(task("first"), progress -> { });

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);

            awaitValue(() -> !acks.isEmpty());
            assertEquals(List.of("accepted"), acks);
            assertEquals(1, agents.get());
            awaitValue(() -> requests.size() == 2);
            JsonNode resume = requests.get(1);
            assertEquals("resume", resume.required("execution_mode").asText());
            assertEquals("checkpoint-1", resume.required("checkpoint_id").asText());
            assertEquals(3, resume.required("checkpoint_version").asInt());
            assertEquals("run-1", resume.required("run_id").asText());
            assertEquals("client-session", resume.required("session_id").asText());
        }
    }

    @Test
    void resumeAckIsNotSentBeforeTheFirstStreamEvent() throws Exception {
        CountDownLatch resumeEntered = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        AtomicInteger turn = new AtomicInteger();
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            int currentTurn = turn.incrementAndGet();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().flush();
            if (currentTurn == 2) {
                resumeEntered.countDown();
                try {
                    streamRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.getResponseBody().write(("event: message\ndata: {\"chunk\":\"turn-" + currentTurn
                    + "\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            exchange.close();
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.execute(task("first"), progress -> { });

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            assertTrue(resumeEntered.await(2, TimeUnit.SECONDS));
            // The resumed stream is held before its first event: no ack may have been sent yet.
            assertTrue(acks.isEmpty());

            streamRelease.countDown();
            awaitValue(() -> !acks.isEmpty());
            assertEquals(List.of("accepted"), acks);
            awaitValue(() -> requests.size() == 2);
        } finally {
            streamRelease.countDown();
        }
    }

    @Test
    void platformResumeNotificationAcksStaleWhenVersionNoLongerResumable() throws Exception {
        AtomicInteger streams = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            streams.incrementAndGet();
            respond(exchange, 500, "unexpected");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":4}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);

            assertEquals(List.of("ignored_stale"), acks);
            assertEquals(0, streams.get());
        }
    }

    @Test
    void platformResumeNotificationAcksAlreadyRunningWhileTaskExecutes() throws Exception {
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(("event: message\ndata: {\"chunk\":\"working\","
                    + "\"run_id\":\"run-1\",\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            firstRequest.countDown();
            try {
                streamRelease.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            exchange.getResponseBody().write("event: close\ndata: {\"run_finished\":true}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            exchange.close();
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(firstRequest.await(2, TimeUnit.SECONDS));

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);

            assertEquals(List.of("already_running"), acks);
            assertEquals(0, checkpointCalls.get());
            streamRelease.countDown();
            result.get(5, TimeUnit.SECONDS);
        } finally {
            streamRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void reconnectRoundResumesDisconnectedSessionsAndIsolatesFailures() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        Map<String, AtomicInteger> streamTurns = new ConcurrentHashMap<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            requests.add(request);
            String sessionId = request.required("session_id").asText();
            int turn = streamTurns.computeIfAbsent(sessionId, ignored -> new AtomicInteger())
                    .incrementAndGet();
            String message = "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-" + turn + "\",\"event_id\":\"event-" + turn + "\"}\n\n";
            if (turn > 1 && !"session-c".equals(sessionId)) {
                respond(exchange, 200, message + "event: close\ndata: {\"run_finished\":true}\n\n");
            } else {
                // EOF without a close event drops the session into DISCONNECTED under MANUAL.
                respond(exchange, 200, message);
            }
        });
        Map<String, AtomicInteger> checkpointCalls = new ConcurrentHashMap<>();
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            String sessionId = queryParam(exchange, "session_id");
            int call = checkpointCalls.computeIfAbsent(sessionId, ignored -> new AtomicInteger())
                    .incrementAndGet();
            if (call > 1 && "session-c".equals(sessionId)) {
                respond(exchange, 200, "[]");
                return;
            }
            respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"" + sessionId
                    + "\",\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]");
        });
        // S-12: session-c has no checkpoint after the disconnect; the ladder probes the
        // session execution state each round. The server loop is still executing, so the
        // ladder must keep waiting (never resume blind, never cancel the server run).
        AtomicInteger sessionStateCalls = new AtomicInteger();
        AtomicInteger cancelCalls = new AtomicInteger();
        server.createContext("/api/v1/agents/flows/flow-1/sessions/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                exchange.getRequestBody().readAllBytes();
                cancelCalls.incrementAndGet();
                respond(exchange, 202, "{\"status\":\"cancel_requested\"}");
                return;
            }
            sessionStateCalls.incrementAndGet();
            respond(exchange, 200, "{\"session_id\":\"session-c\",\"run_status\":\"running\","
                    + "\"executing\":true,\"executing_run_id\":\"run-1\"}");
        });
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.recoveryDelayScale(0.002);
            for (String sessionId : List.of("session-a", "session-b", "session-c")) {
                CollaborationPlugin.ResumeRequest request = resumeRequest("checkpoint-1", 3);
                request.sessionId = sessionId;
                handler.resumeAgentLoop(request, acks::add);
            }
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 3);
            assertEquals(3, acks.size());

            handler.recoverDisconnectedSessions();
            assertDoesNotThrow(handler::recoverDisconnectedSessions);

            awaitValue(() -> requests.size() == 5);
            awaitValue(() -> handler.countSessionsInState(SessionState.DONE) == 2);
            // S-12: session-c exhausts the 10-round ladder (server loop still executing,
            // no checkpoint) and gives up LOCALLY as INTERRUPTED — not ERROR, and the
            // platform run is never cancelled.
            awaitValue(() -> handler.countSessionsInState(SessionState.INTERRUPTED) == 1);
            assertEquals(0, cancelCalls.get(), "ladder exhaustion must never cancel the server run");
            assertTrue(sessionStateCalls.get() >= AgentSessionTaskHandler.RECOVERY_ROUNDS,
                    "every round must probe the session state before continuing");
            for (String sessionId : List.of("session-a", "session-b")) {
                List<JsonNode> sessionRequests = requests.stream()
                        .filter(request -> sessionId.equals(request.required("session_id").asText()))
                        .toList();
                assertEquals(2, sessionRequests.size());
                JsonNode resume = sessionRequests.get(1);
                assertEquals("resume", resume.required("execution_mode").asText());
                assertEquals("checkpoint-1", resume.required("checkpoint_id").asText());
                assertEquals(3, resume.required("checkpoint_version").asInt());
                assertEquals("run-1", resume.required("run_id").asText());
            }
        }
    }

    @Test
    void toolSuspendFreezeKeepsTaskRunningUntilPlatformResume() throws Exception {
        // G6: a tool_suspend freeze must NOT be reported as task success. The task stays
        // executing (WAITING) until the platform resume notification arrives after the
        // checkpoint became ready, then completes normally.
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        CountDownLatch freezeConsumed = new CountDownLatch(1);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"working\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                        + "event: message\ndata: {\"name\":\"agent_loop_checkpoint_created\","
                        + "\"session_id\":\"client-session\",\"run_id\":\"run-1\",\"checkpoint_id\":\"checkpoint-1\","
                        + "\"checkpoint_status\":\"waiting\",\"pause_reason\":\"tool_suspend\","
                        + "\"requires_user_resume\":false}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.MANUAL)
                        .onStream(new StreamHook() {
                            @Override
                            public void onClose(String ignored, String reason) {
                                if (reason != null && reason.contains("external tool results")) {
                                    freezeConsumed.countDown();
                                }
                            }
                        })
                        .build())) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(freezeConsumed.await(5, TimeUnit.SECONDS));
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);

            // The freeze must not settle the task: no result, no failure, still executing.
            assertFalse(result.isDone());
            assertEquals(1, handler.countSessionsInState(SessionState.WAITING));

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("workingresumed", completed.required("text").asText());
            awaitValue(() -> !acks.isEmpty());
            assertEquals(List.of("accepted"), acks);
            assertEquals(2, requests.size());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
            assertEquals("checkpoint-1", requests.get(1).required("checkpoint_id").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void waitingSessionIgnoresStaleResumeAndCanBeCancelled() throws Exception {
        // While WAITING the task is still executing: a resume notification whose checkpoint is
        // not (yet) resumable must be answered ignored_stale, never spawn a second run. A task
        // cancel must still release the frozen run (cancelled, never success).
        AtomicInteger turns = new AtomicInteger();
        CountDownLatch freezeConsumed = new CountDownLatch(1);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            turns.incrementAndGet();
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"working\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                    + "event: message\ndata: {\"name\":\"agent_loop_checkpoint_created\","
                    + "\"session_id\":\"client-session\",\"run_id\":\"run-1\",\"checkpoint_id\":\"checkpoint-1\","
                    + "\"checkpoint_status\":\"waiting\",\"pause_reason\":\"tool_suspend\","
                    + "\"requires_user_resume\":false}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            // Waiting checkpoints are not listed by /checkpoints/resumable (backend crud.py).
            respond(exchange, 200, "[]");
        });
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 202, "{\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"status\":\"cancel_requested\"}");
        });
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        AtomicReference<TaskControl> control = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.MANUAL)
                        .onStream(new StreamHook() {
                            @Override
                            public void onClose(String ignored, String reason) {
                                if (reason != null && reason.contains("external tool results")) {
                                    freezeConsumed.countDown();
                                }
                            }
                        })
                        .build())) {
            handler.onControl((task, value) -> control.set(value), (task, value) -> value.invalidate());
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(freezeConsumed.await(5, TimeUnit.SECONDS));
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            assertEquals(List.of("ignored_stale"), acks);
            assertEquals(1, checkpointCalls.get());
            assertEquals(1, turns.get());
            assertFalse(result.isDone());

            // Cancel releases the frozen run; the task ends as cancelled, never success.
            control.get().cancel();
            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof TaskCancelledException);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void waitingFreezeNotifiesLocalHookOnceWithoutPlatformProgress() throws Exception {
        // TS-D / decision D4: entering WAITING fires WorkerHook.onTaskWaiting locally
        // (once per freeze) with the observed waiting call ids; no platform progress is
        // reported and the task stays executing until the platform resume notification.
        AtomicInteger turn = new AtomicInteger();
        AtomicBoolean resumeNotified = new AtomicBoolean();
        CountDownLatch freezeConsumed = new CountDownLatch(1);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"working\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                        + "event: message\ndata: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"tool_call\":{\"call_id\":\"call-1\","
                        + "\"run_id\":\"run-1\",\"session_id\":\"client-session\",\"tool_name\":\"approve_me\","
                        + "\"status\":\"waiting\",\"wait_reason\":\"tool_suspend\","
                        + "\"suspend_metadata\":{\"correlation_id\":\"corr-1\"}}}\n\n"
                        + "event: message\ndata: {\"name\":\"agent_loop_checkpoint_created\","
                        + "\"session_id\":\"client-session\",\"run_id\":\"run-1\",\"checkpoint_id\":\"checkpoint-1\","
                        + "\"checkpoint_status\":\"waiting\",\"pause_reason\":\"tool_suspend\","
                        + "\"requires_user_resume\":false}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"tool_call\":{\"call_id\":\"call-1\","
                        + "\"run_id\":\"run-1\",\"session_id\":\"client-session\",\"tool_name\":\"approve_me\","
                        + "\"status\":\"success\"}}\n\n"
                        + "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                // Mirror the backend: waiting checkpoints are not listed; only after the
                // external backfill (simulated by the resume notification) does it become ready.
                respond(exchange, 200, resumeNotified.get()
                        ? "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                            + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"
                        : "[]"));
        server.start();
        List<String> waitingTaskIds = new CopyOnWriteArrayList<>();
        List<List<String>> waitingCalls = new CopyOnWriteArrayList<>();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.MANUAL)
                        .onStream(new StreamHook() {
                            @Override
                            public void onClose(String ignored, String reason) {
                                if (reason != null && reason.contains("external tool results")) {
                                    freezeConsumed.countDown();
                                }
                            }
                        })
                        .build())) {
            handler.onTaskWaiting((taskId, callIds) -> {
                waitingTaskIds.add(taskId);
                waitingCalls.add(callIds);
            });
            CollaborationPlugin.TaskDispatch dispatch = task("run");
            dispatch.taskId = "task-waiting";
            Future<Object> result = caller.submit(() -> handler.execute(dispatch, progress -> {
                throw new AssertionError("No platform progress may be reported while WAITING");
            }));
            assertTrue(freezeConsumed.await(5, TimeUnit.SECONDS));
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);
            awaitValue(() -> !waitingTaskIds.isEmpty());
            assertEquals(List.of("task-waiting"), waitingTaskIds);
            assertEquals(List.of("call-1"), waitingCalls.get(0));
            assertFalse(result.isDone());

            resumeNotified.set(true);
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("workingresumed", completed.required("text").asText());
            // One notification per freeze, not per 200ms poll iteration.
            assertEquals(1, waitingTaskIds.size());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void waitingObserverFailureDoesNotBreakTaskExecution() throws Exception {
        AtomicInteger turn = new AtomicInteger();
        CountDownLatch freezeConsumed = new CountDownLatch(1);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"working\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                        + "event: message\ndata: {\"name\":\"agent_loop_checkpoint_created\","
                        + "\"session_id\":\"client-session\",\"run_id\":\"run-1\",\"checkpoint_id\":\"checkpoint-1\","
                        + "\"checkpoint_status\":\"waiting\",\"pause_reason\":\"tool_suspend\","
                        + "\"requires_user_resume\":false}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.MANUAL)
                        .onStream(new StreamHook() {
                            @Override
                            public void onClose(String ignored, String reason) {
                                if (reason != null && reason.contains("external tool results")) {
                                    freezeConsumed.countDown();
                                }
                            }
                        })
                        .build())) {
            handler.onTaskWaiting((taskId, callIds) -> {
                throw new IllegalStateException("observer boom");
            });
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(freezeConsumed.await(5, TimeUnit.SECONDS));
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("workingresumed", completed.required("text").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void restartReconciliationAdoptsWaitingTaskWithoutReplay() throws Exception {
        // TS-D item 3: after a restart the local registry is empty. A platform-RUNNING task
        // whose session still has waiting suspensions is adopted as a passive WAITING session:
        // no chat stream is opened, nothing is replayed, and the later platform resume
        // notification drives the recovery on this instance.
        AtomicInteger turns = new AtomicInteger();
        AtomicInteger waitingQueries = new AtomicInteger();
        AtomicBoolean backfilled = new AtomicBoolean();
        server.createContext("/api/v1/run/tool-calls/waiting", exchange -> {
            waitingQueries.incrementAndGet();
            respond(exchange, 200, backfilled.get() ? "[]"
                    : "[{\"run_id\":\"run-1\",\"call_id\":\"call-1\",\"session_id\":\"client-session\","
                        + "\"flow_id\":\"flow-1\",\"tool_name\":\"approve_me\",\"status\":\"waiting\"}]");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, backfilled.get()
                        ? "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                            + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"
                        : "[]"));
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            JsonNode body = mapper.readTree(exchange.getRequestBody());
            turns.incrementAndGet();
            assertEquals("resume", body.path("execution_mode").asText());
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();
        List<String> waitingTaskIds = new CopyOnWriteArrayList<>();
        List<List<String>> waitingCalls = new CopyOnWriteArrayList<>();
        List<String> acks = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> agent(flowId, () -> "token"))) {
            handler.onTaskWaiting((taskId, callIds) -> {
                waitingTaskIds.add(taskId);
                waitingCalls.add(callIds);
            });
            CollaborationPlugin.TaskDispatch snapshotTask = task("run");
            snapshotTask.taskId = "task-restart";
            handler.adoptWaitingTask(snapshotTask);

            assertEquals(1, waitingQueries.get());
            assertEquals(0, turns.get());
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);
            assertEquals(List.of("task-restart"), waitingTaskIds);
            assertEquals(List.of("call-1"), waitingCalls.get(0));

            // Repeated snapshots must not create a second session or re-probe.
            handler.adoptWaitingTask(snapshotTask);
            assertEquals(1, waitingQueries.get());

            backfilled.set(true);
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            awaitValue(() -> handler.countSessionsInState(SessionState.DONE) == 1
                    || handler.countSessionsInState(SessionState.ERROR) == 1
                    || handler.countSessionsInState(SessionState.DISCONNECTED) == 1
                    || handler.countSessionsInState(SessionState.WAITING) == 1);
            assertEquals(1, handler.countSessionsInState(SessionState.DONE),
                    "acks=" + acks + " turns=" + turns.get()
                    + " waiting=" + handler.countSessionsInState(SessionState.WAITING)
                    + " resuming=" + handler.countSessionsInState(SessionState.RESUMING)
                    + " streaming=" + handler.countSessionsInState(SessionState.STREAMING)
                    + " error=" + handler.countSessionsInState(SessionState.ERROR)
                    + " disconnected=" + handler.countSessionsInState(SessionState.DISCONNECTED));
            assertEquals(List.of("accepted"), acks);
            assertEquals(1, turns.get());
        }
    }

    @Test
    void adoptedTaskReportsTerminalSuccessAfterPlatformResume() throws Exception {
        // TS-7c: the original execute() loop unwound during the previous instance's local
        // detach. After adoption + platform resume drives the session to DONE, the adopted
        // outcome watch must report success exactly once with the resumed text.
        AtomicBoolean backfilled = new AtomicBoolean();
        server.createContext("/api/v1/run/tool-calls/waiting", exchange ->
                respond(exchange, 200, backfilled.get() ? "[]"
                        : "[{\"run_id\":\"run-1\",\"call_id\":\"call-1\",\"session_id\":\"client-session\","
                            + "\"flow_id\":\"flow-1\",\"tool_name\":\"approve_me\",\"status\":\"waiting\"}]"));
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, backfilled.get()
                        ? "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                            + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"
                        : "[]"));
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"adopted-done\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();
        List<Object> successes = new CopyOnWriteArrayList<>();
        List<String> failures = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> agent(flowId, () -> "token"))) {
            handler.onAdoptedTaskOutcome((task, result) -> successes.add(result),
                    (task, error) -> failures.add(error));
            CollaborationPlugin.TaskDispatch snapshotTask = task("run");
            snapshotTask.taskId = "task-adopted";
            handler.adoptWaitingTask(snapshotTask);
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);
            assertTrue(successes.isEmpty(), "No outcome before the platform resume");

            backfilled.set(true);
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), ack -> { });
            awaitValue(() -> !successes.isEmpty());
            assertEquals(1, successes.size());
            assertTrue(failures.isEmpty());
            JsonNode result = mapper.valueToTree(successes.get(0));
            assertEquals("adopted-done", result.path("text").asText());
            assertEquals("run-1", result.path("run_id").asText());
            // Repeated resume notifications must not double-report.
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), ack -> { });
            Thread.sleep(300);
            assertEquals(1, successes.size());
        }
    }

    @Test
    void restartReconciliationLeavesNonWaitingRunningTaskUntouched() throws Exception {
        AtomicInteger waitingQueries = new AtomicInteger();
        server.createContext("/api/v1/run/tool-calls/waiting", exchange -> {
            waitingQueries.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            throw new AssertionError("Reconciliation must never start an execution");
        });
        server.start();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> agent(flowId, () -> "token"))) {
            CollaborationPlugin.TaskDispatch snapshotTask = task("run");
            snapshotTask.taskId = "task-unknown";
            handler.adoptWaitingTask(snapshotTask);
            assertEquals(1, waitingQueries.get());
            assertEquals(0, handler.countSessionsInState(SessionState.WAITING));
        }
    }

    @Test
    void executeWaitsThroughDisconnectUntilRecoveryRoundCompletes() throws Exception {
        // 反证用例（断连假失败审查 §5.4）：MANUAL 策略下 execute() 驱动任务遇 EOF 断连
        // 必须保持等待（不抛异常、不回报 failed）；connection.ready 恢复轮把会话推到
        // DONE 后，execute() 正常返回结果。修复前 run() 循环立即抛
        // "Agent session ended in state DISCONNECTED"。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            String message = "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n";
            if (turn.incrementAndGet() == 1) {
                // EOF without a close event drops the session into DISCONNECTED under MANUAL.
                respond(exchange, 200, message);
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            // The disconnect must not settle the task: no result, no failure, still waiting.
            Thread.sleep(300);
            assertFalse(result.isDone(), "execute() must wait through DISCONNECTED, not report failure");

            handler.recoverDisconnectedSessions();

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals("run-1", completed.required("run_id").asText());
            assertEquals(2, requests.size());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
            assertEquals("checkpoint-1", requests.get(1).required("checkpoint_id").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void disconnectedExecuteAnswersResumeNotificationAlreadyRunning() throws Exception {
        // DISCONNECTED 期间 execute() 循环仍在等待恢复（任务 RUNNING）：平台 resume 通知
        // 必须回 already_running，不得替换 sessions 注册项造成孤儿执行；恢复仍由恢复轮驱动。
        AtomicInteger turn = new AtomicInteger();
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                    + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]");
        });
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            assertEquals(List.of("already_running"), acks);
            assertEquals(0, checkpointCalls.get());
            assertFalse(result.isDone());

            handler.recoverDisconnectedSessions();
            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals(2, turn.get());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void cancelReleasesExecuteWhileWaitingThroughDisconnect() throws Exception {
        // DISCONNECTED 等待中 cancel 必须仍能生效：任务以 cancelled 收口，绝不回报 success。
        AtomicInteger cancelCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
        });
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            cancelCalls.incrementAndGet();
            respond(exchange, 202, "{\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"status\":\"cancel_requested\"}");
        });
        server.start();
        AtomicReference<TaskControl> control = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.onControl((task, value) -> control.set(value), (task, value) -> value.invalidate());
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);
            assertFalse(result.isDone());

            control.get().cancel();

            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof TaskCancelledException);
            assertEquals(1, cancelCalls.get());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void detachReleasesExecuteWhileWaitingThroughDisconnect() throws Exception {
        // 本地 shutdown detach（约束 8）在 DISCONNECTED 等待中必须仍能解绕 run 循环：
        // TaskDetachedException → REPORT_UNKNOWN，不向平台回报任何终态。
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
        });
        server.start();
        AtomicReference<TaskControl> control = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.onControl((task, value) -> control.set(value), (task, value) -> value.invalidate());
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);
            assertFalse(result.isDone());

            control.get().detach();

            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof TaskDetachedException);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void autoRecoveryExhaustionStillReportsDeterministicFailure() throws Exception {
        // 确定性失败语义保留：AUTO 恢复耗尽（failRecovery → ERROR）后 execute() 仍须
        // 抛异常回报 failed；等待分支只豁免传输态 DISCONNECTED，不豁免 ERROR。
        AtomicInteger turns = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            turns.incrementAndGet();
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[]"));
        server.createContext("/api/v1/agents/flows/flow-1/sessions/client-session", exchange ->
                respond(exchange, 200, "{\"session_id\":\"client-session\",\"run_status\":\"running\","
                        + "\"executing\":true,\"executing_run_id\":\"other-run\"}"));
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.AUTO)
                        .recoveryMaxAttempts(1)
                        .recoveryBackoff(java.time.Duration.ofMillis(10), java.time.Duration.ofMillis(20))
                        .build())) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(10, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof IllegalStateException);
            assertTrue(error.getCause().getMessage().contains("ended in state ERROR"),
                    "actual: " + error.getCause().getMessage());
            awaitValue(() -> handler.countSessionsInState(SessionState.ERROR) == 1);
            assertTrue(turns.get() >= 1);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void missingPayloadFlowFallsBackToConfiguredDefaultFlow() throws Exception {
        List<String> flows = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            flows.add(path.substring("/api/v1/run/".length(), path.length() - "/stream".length()));
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.defaultFlowId("default-flow");
            CollaborationPlugin.TaskDispatch task = task("fallback-input");
            task.flowId = null;
            ObjectNode result = (ObjectNode) handler.execute(task, progress -> { });
            assertEquals("ok", result.required("text").asText());
            assertEquals(List.of("default-flow"), flows);
            // The resolved flow is written back so session keys and reports share one identity.
            assertEquals("default-flow", task.flowId);
        }
    }

    @Test
    void explicitPayloadFlowAlwaysWinsOverDefaultFlow() throws Exception {
        List<String> flows = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            flows.add(path.substring("/api/v1/run/".length(), path.length() - "/stream".length()));
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.defaultFlowId("default-flow");
            CollaborationPlugin.TaskDispatch task = task("explicit-input");
            task.flowId = "flow-1";
            handler.execute(task, progress -> { });
            assertEquals(List.of("flow-1"), flows);
            assertEquals("flow-1", task.flowId);
        }
    }

    @Test
    void missingPayloadFlowWithoutDefaultStillFailsFast() {
        AtomicInteger agents = new AtomicInteger();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> {
            agents.incrementAndGet();
            return agent(flowId, () -> "token");
        })) {
            CollaborationPlugin.TaskDispatch task = task("no-flow");
            task.flowId = " ";
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> handler.execute(task, progress -> { }));
            assertTrue(error.getMessage().contains("flowId"));
            // Counter-proof: no agent is created and no chat is started on the failure path.
            assertEquals(0, agents.get());
        }
    }

    @Test
    void blankDefaultFlowIsIgnoredAndFailFastStays() {
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.defaultFlowId("  ");
            CollaborationPlugin.TaskDispatch task = task("no-flow");
            task.flowId = null;
            assertThrows(IllegalArgumentException.class, () -> handler.execute(task, progress -> { }));
        }
    }

    // ---- GS-C: server-initiated network freeze (graceful shutdown) full worker chain ----

    private static final String GS_FREEZE_EVENT =
            "event: message\ndata: {\"name\":\"agent_loop_network_freeze_requested\","
                    + "\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"run_status\":\"network_freezing\","
                    + "\"pause_reason\":\"network\",\"requires_user_resume\":false,\"retry_after\":1,"
                    + "\"checkpoint_id\":null,\"request_id\":null}\n\n";

    private static final String GS_NETWORK_CHECKPOINT =
            "event: message\ndata: {\"name\":\"agent_loop_checkpoint_created\","
                    + "\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"checkpoint_id\":\"checkpoint-1\",\"checkpoint_status\":\"ready\","
                    + "\"pause_reason\":\"network\",\"requires_user_resume\":false}\n\n";

    @Test
    void executeWaitsThroughNetworkFreezeCloseWithRunFinishedUntilRecoveryRound() throws Exception {
        // GS-C 反证：服务端优雅停机主动冻结（freeze + network checkpoint + close 带
        // run_finished:true）时，execute() 驱动任务绝不能把冻结 close 误判任务成功；
        // 必须保持 DISCONNECTED 等待，恢复轮 resume 后才回报真实结果。
        // core 冻结分支缺失时本用例失败（false DONE → 提前回报 "part"）。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            String working = "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n";
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, working + GS_FREEZE_EVENT + GS_NETWORK_CHECKPOINT
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            Thread.sleep(300);
            assertFalse(result.isDone(),
                    "freeze close with run_finished=true must not settle the task as success");

            handler.recoverDisconnectedSessions();

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals(2, requests.size());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
            assertEquals("checkpoint-1", requests.get(1).required("checkpoint_id").asText());
            assertEquals("", requests.get(1).required("input_value").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void networkFreezeWithoutRunFinishedAlsoWaitsAndResumesViaRecoveryRound() throws Exception {
        // 原始流冻结 close 不带 run_finished（后端承诺形态）：同样 DISCONNECTED 等待，
        // 恢复轮驱动 resume，不重放 start。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            String working = "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n";
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, working + GS_FREEZE_EVENT + GS_NETWORK_CHECKPOINT);
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);
            assertFalse(result.isDone());

            handler.recoverDisconnectedSessions();

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals(2, requests.size());
            assertEquals("start", requests.get(0).required("execution_mode").asText());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void cancelReleasesExecuteWhileWaitingThroughNetworkFreeze() throws Exception {
        // 冻结 DISCONNECTED 等待中 cancel 出口保持可达：任务 cancelled 收口，绝不回报 success。
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                    + GS_FREEZE_EVENT + GS_NETWORK_CHECKPOINT
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 202, "{\"session_id\":\"client-session\",\"run_id\":\"run-1\","
                    + "\"status\":\"cancel_requested\"}");
        });
        server.start();
        AtomicReference<TaskControl> control = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.onControl((task, value) -> control.set(value), (task, value) -> value.invalidate());
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);
            assertFalse(result.isDone());

            control.get().cancel();

            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof TaskCancelledException);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void resumeNotificationDuringNetworkFreezeAnswersAlreadyRunningThenRecoveryRoundResumes() throws Exception {
        // 冻结 DISCONNECTED 期间平台 resume 通知与本地恢复轮竞争：通知回 already_running
        // （不建立第二个 resume），恢复轮独占推进；最终只有一条 resume 请求。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                        + GS_FREEZE_EVENT + GS_NETWORK_CHECKPOINT
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            assertEquals(List.of("already_running"), acks);
            assertFalse(result.isDone());

            handler.recoverDisconnectedSessions();
            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals(2, requests.size(), "exactly one resume, no duplicate execution");
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void resumeRedeliveryReusesCoreRegisteredSessionWhenHandlerEntryWasEvicted() throws Exception {
        // D-GS-RESUME-REG 反证：handler 注册项被移除但 core SessionManager 仍持有该会话
        // （DISCONNECTED）时，平台重投的 resume 通知必须复用已注册会话完成恢复，而不是
        // newSession 撞 "Session ID is already registered" 把 checkpoint 永久搁浅。
        // 修复前本用例在 resumeAgentLoop 抛 IllegalStateException。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (turn.incrementAndGet() == 1) {
                // EOF without close → DISCONNECTED under MANUAL; core keeps the registration.
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        AtomicReference<TaiyiAgent> agentRef = new AtomicReference<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> {
            TaiyiAgent agent = agent(flowId, () -> "token");
            agentRef.set(agent);
            return agent;
        })) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);
            assertFalse(result.isDone());

            // Simulate the handler-map eviction while the core registration survives
            // (the exact r2f stranding shape observed on the real platform).
            TaiyiAgent agent = agentRef.get();
            assertNotNull(agent.getSessionManager().getSession("client-session"));
            java.lang.reflect.Field sessionsField = AgentSessionTaskHandler.class.getDeclaredField("sessions");
            sessionsField.setAccessible(true);
            ((Map<?, ?>) sessionsField.get(handler)).clear();

            assertDoesNotThrow(() -> handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add));

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            awaitValue(() -> !acks.isEmpty());
            assertEquals(List.of("accepted"), acks);
            assertEquals(2, requests.size());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
            assertEquals("checkpoint-1", requests.get(1).required("checkpoint_id").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void resumeRedeliveryEvictsStaleCoreRegistrationBeforeCreatingFreshSession() throws Exception {
        // D-GS-RESUME-REG：core 注册项处于不可收养状态（非 IDLE/DISCONNECTED/ERROR/frozen）
        // 且 handler 无注册项时，必须先移除陈旧注册再新建会话，绝不能撞注册表异常。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        AtomicReference<TaiyiAgent> agentRef = new AtomicReference<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> {
            TaiyiAgent agent = agent(flowId, () -> "token");
            agentRef.set(agent);
            return agent;
        })) {
            // Force the handler to create its agent, then plant a stale core registration
            // in a non-adoptable state (STREAMING) with no handler entry.
            CollaborationPlugin.TaskDispatch probe = task("probe");
            probe.sessionId = "other-session";
            handler.execute(probe, progress -> { });
            TaiyiAgent agent = agentRef.get();
            io.taiyiflow.sdk.AgentSession stale = agent.newSession("client-session");
            java.lang.reflect.Field stateField =
                    io.taiyiflow.sdk.core.session.AgentSessionImpl.class.getDeclaredField("state");
            stateField.setAccessible(true);
            @SuppressWarnings("unchecked")
            AtomicReference<SessionState> state =
                    (AtomicReference<SessionState>) stateField.get(stale);
            state.set(SessionState.STREAMING);

            assertDoesNotThrow(() -> handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add));

            awaitValue(() -> !acks.isEmpty());
            assertEquals(List.of("accepted"), acks);
            // The fresh session reaches DONE (the probe task on other-session is DONE too);
            // the evicted stale registration must be gone from the core registry.
            awaitValue(() -> handler.countSessionsInState(SessionState.DONE) == 2);
            assertNull(agent.getSessionManager().getSession("client-session"),
                    "stale core registration must be evicted, not collide with the fresh session");
            assertEquals(1, requests.stream()
                    .filter(request -> "client-session".equals(request.required("session_id").asText())
                            && "resume".equals(request.path("execution_mode").asText()))
                    .count());
        }
    }

    // ---- S-12: disconnect recovery ladder ----

    @Test
    void recoveryLadderParametersMirrorElectronPolicy() {
        // Electron agent-loop-recovery-policy: 首查立即，之后 1/2/5/10/20/30×4 秒，共 10 轮。
        assertEquals(10, AgentSessionTaskHandler.RECOVERY_ROUNDS);
        assertArrayEquals(new long[]{1000, 2000, 5000, 10000, 20000, 30000, 30000, 30000, 30000},
                AgentSessionTaskHandler.RECOVERY_RETRY_DELAYS_MS);
        assertEquals(1000, AgentSessionTaskHandler.recoveryDelayMs(1));
        assertEquals(2000, AgentSessionTaskHandler.recoveryDelayMs(2));
        assertEquals(20000, AgentSessionTaskHandler.recoveryDelayMs(5));
        assertEquals(30000, AgentSessionTaskHandler.recoveryDelayMs(6));
        assertEquals(30000, AgentSessionTaskHandler.recoveryDelayMs(9));
        // 超出档位取末档；非法轮次收敛到首档。
        assertEquals(30000, AgentSessionTaskHandler.recoveryDelayMs(99));
        assertEquals(1000, AgentSessionTaskHandler.recoveryDelayMs(0));
    }

    @Test
    void recoveryLadderWaitsForCheckpointWhileServerLoopExecutes() throws Exception {
        // S-12 核心语义：断连后服务端循环仍在执行、检查点尚未到安全点时，阶梯必须逐轮
        // 等待（每轮先查会话状态），检查点出现后才 resume——绝不盲目续跑、绝不放弃过早。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            // 前 3 轮检查点未出现（服务端 ~2s 冻结宽限 + 模型在途），第 4 轮 ready。
            if (checkpointCalls.incrementAndGet() < 4) {
                respond(exchange, 200, "[]");
            } else {
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]");
            }
        });
        AtomicInteger sessionStateCalls = new AtomicInteger();
        server.createContext("/api/v1/agents/flows/flow-1/sessions/client-session", exchange -> {
            sessionStateCalls.incrementAndGet();
            respond(exchange, 200, "{\"session_id\":\"client-session\",\"run_status\":\"running\","
                    + "\"executing\":true,\"executing_run_id\":\"run-1\"}");
        });
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.recoveryDelayScale(0.01);
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.recoverDisconnectedSessions();

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals(4, checkpointCalls.get(), "ladder must keep probing until the checkpoint appears");
            assertEquals(3, sessionStateCalls.get(), "each checkpoint-less round probes the session state");
            assertEquals(2, requests.size());
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void recoveryProbeFailuresDoNotConsumeLadderRounds() throws Exception {
        // S-12 反证（查询失败不计轮）：检查点查询连续失败 5 次后才成功，阶梯不得把这 5 次
        // 失败计入 10 轮预算——修复前单轮语义下一次失败即 ERROR 假失败。
        AtomicInteger checkpointCalls = new AtomicInteger();
        AtomicInteger turn = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            if (checkpointCalls.incrementAndGet() <= 5) {
                respond(exchange, 500, "{\"detail\":\"transient probe failure\"}");
            } else {
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]");
            }
        });
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.recoveryDelayScale(0.01);
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.recoverDisconnectedSessions();

            ObjectNode completed = (ObjectNode) result.get(5, TimeUnit.SECONDS);
            assertEquals("partrecovered", completed.required("text").asText());
            assertEquals(6, checkpointCalls.get());
            assertEquals(0, handler.countSessionsInState(SessionState.ERROR));
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void recoveryLadderExhaustionGivesUpLocallyWithoutServerCancel() throws Exception {
        // S-12 反证（放弃不取消服务端）：10 轮用尽仍无检查点且服务端循环在执行时，本地
        // 以 INTERRUPTED 收口（execute() 回报 cancelled），绝不调用平台 cancel——服务端
        // run 可能仍在执行，平台保持权威（约束 8）。
        AtomicInteger cancelCalls = new AtomicInteger();
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            mapper.readTree(exchange.getRequestBody());
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        server.createContext("/api/v1/agents/flows/flow-1/sessions/client-session", exchange ->
                respond(exchange, 200, "{\"session_id\":\"client-session\",\"run_status\":\"running\","
                        + "\"executing\":true,\"executing_run_id\":\"run-1\"}"));
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            cancelCalls.incrementAndGet();
            respond(exchange, 202, "{\"status\":\"cancel_requested\"}");
        });
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.recoveryDelayScale(0.002);
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.recoverDisconnectedSessions();

            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof TaskCancelledException,
                    "ladder exhaustion settles locally as cancelled, not a false success");
            assertEquals(AgentSessionTaskHandler.RECOVERY_ROUNDS, checkpointCalls.get(),
                    "exactly the bounded 10 rounds, no infinite retry");
            assertEquals(0, cancelCalls.get(), "giving up must NEVER cancel the platform run");
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void recoveryLadderLeavesWaitingCheckpointToPlatformResume() throws Exception {
        // S-12：waiting 检查点（外部工具结果未回填）绝不 resume/重放——阶梯退出，等待
        // 平台 resume 通知唤醒（与 core isWaitingCheckpoint 语义一致）。
        AtomicInteger turn = new AtomicInteger();
        AtomicInteger resumeCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            if ("resume".equals(request.path("execution_mode").asText())) {
                resumeCalls.incrementAndGet();
            }
            if (turn.incrementAndGet() == 1) {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                        + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"recovered\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"waiting\",\"version\":3,"
                        + "\"waiting_call_ids\":[\"call-1\"]}]"));
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.recoveryDelayScale(0.01);
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.recoverDisconnectedSessions();

            // The ladder exits without resuming; the session stays DISCONNECTED and the
            // task keeps waiting (no false terminal, no replay).
            Thread.sleep(200);
            assertFalse(result.isDone());
            assertEquals(0, resumeCalls.get(), "waiting checkpoint must never be resumed by the ladder");
            assertEquals(1, handler.countSessionsInState(SessionState.DISCONNECTED));
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void recoveryLadderSkipsUserPausedCheckpointUntilExplicitResume() throws Exception {
        // D-WORKER-LADDER-USERPAUSE：用户手动暂停（status=paused 且 requires_user_resume=true）
        // 的检查点绝不能被恢复阶梯静默续跑——只有用户显式 resume 才能继续。阶梯退出，
        // 会话保持 DISCONNECTED，等待平台 resume 通知驱动（与 core pauseForUser、
        // Electron waiting_user_resume 语义一致）。
        AtomicInteger resumeCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            if ("resume".equals(request.path("execution_mode").asText())) {
                resumeCalls.incrementAndGet();
            }
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"part\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n");
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"paused\",\"version\":2,"
                        + "\"pause_reason\":\"user\",\"requires_user_resume\":true}]"));
        server.start();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.recoveryDelayScale(0.01);
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);

            handler.recoverDisconnectedSessions();

            // The ladder exits without resuming; the session stays DISCONNECTED and the
            // task keeps waiting (no silent replay of a user-paused run).
            Thread.sleep(200);
            assertFalse(result.isDone(), "user-paused checkpoint must not drive the task to a terminal state");
            assertEquals(0, resumeCalls.get(), "user-paused checkpoint must never be resumed by the ladder");
            assertEquals(1, handler.countSessionsInState(SessionState.DISCONNECTED));
        } finally {
            caller.shutdownNow();
        }
    }

    private static String queryParam(HttpExchange exchange, String name) {
        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static CollaborationPlugin.ResumeRequest resumeRequest(String checkpointId, int version) {
        CollaborationPlugin.ResumeRequest request = new CollaborationPlugin.ResumeRequest();
        request.notificationId = checkpointId + ":" + version;
        request.checkpointId = checkpointId;
        request.checkpointVersion = version;
        request.flowId = "flow-1";
        request.sessionId = "client-session";
        request.runId = "run-1";
        return request;
    }

    private static void awaitValue(java.util.function.BooleanSupplier check) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!check.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(check.getAsBoolean());
    }

    private CollaborationPlugin.TaskDispatch subtask(String mode) {
        ObjectNode payload = mapper.createObjectNode()
                .put("task_id", "child-task")
                .put("task_kind", "dialogue_subtask")
                .put("version", 1)
                .put("child_session_id", "child-session")
                .put("child_run_id", "child-run")
                .put("source_session_id", "parent-session")
                .put("source_run_id", "parent-run");
        ObjectNode command = payload.putObject("command_payload")
                .put("flow_id", "flow-1")
                .put("input_value", "child-input")
                .put("request_mode", mode);
        command.putArray("available_tools").add("search");
        ObjectNode features = command.putObject("features");
        features.putArray("requested_skill_names").add("review");
        features.putArray("client_mcp_server_names").add("safe");
        return CollaborationPlugin.taskFromPayload(payload, "remote_task");
    }

    private void holdFirstStream(HttpExchange exchange, CountDownLatch firstRequest,
                                 CountDownLatch streamRelease) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().write(("event: message\ndata: {\"chunk\":\"working\","
                + "\"run_id\":\"run-1\",\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n")
                .getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
        firstRequest.countDown();
        try {
            streamRelease.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    @Test
    void sessionsOfOneSourceUserShareAWorkspace(@org.junit.jupiter.api.io.TempDir java.nio.file.Path workspace)
            throws Exception {
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();
        AtomicReference<TaiyiAgent> created = new AtomicReference<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> {
            TaiyiAgent agent = TaiyiAgent.builder()
                    .baseUrl(baseUrl)
                    .accessToken(() -> "token")
                    .flowId(flowId)
                    .workspace(workspace)
                    .streamProtocol(StreamProtocol.SSE)
                    .recoveryPolicy(RecoveryPolicy.MANUAL)
                    .build();
            created.set(agent);
            return agent;
        })) {
            handler.execute(sourceTask("user-a", "session-1"), progress -> { });
            handler.execute(sourceTask("user-a", "session-2"), progress -> { });
            handler.execute(sourceTask("user-b", "session-3"), progress -> { });
            handler.execute(sourceTask("", "session-4"), progress -> { });
            handler.execute(sourceTask("", "session-5"), progress -> { });

            TaiyiAgent agent = created.get();
            java.nio.file.Path shared = agent.workspaceFor("flow-1", "session-1");
            assertEquals(shared, agent.workspaceFor("flow-1", "session-2"));
            assertNotEquals(shared, agent.workspaceFor("flow-1", "session-3"));
            assertEquals(agent.workspaceFor("flow-1", "session-4"), agent.workspaceFor("flow-1", "session-5"));
            assertNotEquals(shared, agent.workspaceFor("flow-1", "session-4"));
            assertFalse(shared.getFileName().toString().contains("user-a"));
            assertEquals(workspace.toAbsolutePath().normalize(), shared.getParent());
            assertTrue(java.nio.file.Files.isDirectory(shared));
        }
    }

    @Test
    void sessionOwnerBindingsSurviveARestart(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)
            throws Exception {
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();
        java.nio.file.Path workspace = directory.resolve("workspace");
        java.nio.file.Path stateDir = directory.resolve("state");
        TaiyiAgent before;
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> workspaceAgent(flowId, workspace))) {
            handler.sessionOwnerStore(new SessionOwnerStore(stateDir));
            handler.execute(sourceTask("user-a", "session-1"), progress -> { });
            handler.execute(sourceTask("user-a", "session-2"), progress -> { });
            handler.execute(sourceTask("user-b", "session-3"), progress -> { });
            before = handlerAgent(handler, "flow-1");
        }

        java.nio.file.Path file = stateDir.resolve("session-owners.json");
        assertTrue(java.nio.file.Files.isRegularFile(file));
        Map<String, String> persisted = mapper.readValue(file.toFile(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() { });
        assertEquals(Map.of("flow-1\0session-1", "user\0user-a", "flow-1\0session-2", "user\0user-a",
                "flow-1\0session-3", "user\0user-b"), persisted);
        try (var entries = java.nio.file.Files.list(stateDir)) {
            assertEquals(List.of("session-owners.json"),
                    entries.map(path -> path.getFileName().toString()).toList());
        }

        // Restart: a fresh handler and agent share only the state directory with the first run.
        try (AgentSessionTaskHandler restarted = new AgentSessionTaskHandler(flowId -> workspaceAgent(flowId, workspace))) {
            restarted.sessionOwnerStore(new SessionOwnerStore(stateDir));
            restarted.execute(sourceTask("user-a", "session-1"), progress -> { });
            TaiyiAgent agent = handlerAgent(restarted, "flow-1");
            java.nio.file.Path shared = agent.workspaceFor("flow-1", "session-1");
            // session-2 got no task after the restart: its owner can only come from the file.
            assertEquals(shared, agent.workspaceFor("flow-1", "session-2"));
            assertEquals(before.workspaceFor("flow-1", "session-2"), shared);
            assertNotEquals(shared, agent.workspaceFor("flow-1", "session-3"));
            assertEquals(before.workspaceFor("flow-1", "session-3"), agent.workspaceFor("flow-1", "session-3"));
            assertNotEquals(shared, agent.workspaceFor("flow-1", "session-9"));
        }
    }

    @Test
    void sessionOwnerBindingsStayInMemoryWithoutAStateDir(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();
        java.nio.file.Path workspace = directory.resolve("workspace");
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> workspaceAgent(flowId, workspace))) {
            handler.execute(sourceTask("user-a", "session-1"), progress -> { });
            handler.execute(sourceTask("user-a", "session-2"), progress -> { });
            TaiyiAgent agent = handlerAgent(handler, "flow-1");
            assertEquals(agent.workspaceFor("flow-1", "session-1"), agent.workspaceFor("flow-1", "session-2"));
            assertNotEquals(agent.workspaceFor("flow-1", "session-1"), agent.workspaceFor("flow-1", "session-3"));
        }
        try (var entries = java.nio.file.Files.list(directory)) {
            assertEquals(List.of("workspace"), entries.map(path -> path.getFileName().toString()).toList());
        }
    }

    private TaiyiAgent workspaceAgent(String flowId, java.nio.file.Path workspace) {
        return TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .accessToken(() -> "token")
                .flowId(flowId)
                .workspace(workspace)
                .streamProtocol(StreamProtocol.SSE)
                .recoveryPolicy(RecoveryPolicy.MANUAL)
                .build();
    }

    private static TaiyiAgent handlerAgent(AgentSessionTaskHandler handler, String flowId) throws Exception {
        java.lang.reflect.Field agents = AgentSessionTaskHandler.class.getDeclaredField("agents");
        agents.setAccessible(true);
        return ((java.util.Map<String, TaiyiAgent>) agents.get(handler)).get(flowId);
    }

    private static CollaborationPlugin.TaskDispatch sourceTask(String sourceId, String sessionId) {
        CollaborationPlugin.TaskDispatch task = task(sourceId + "-" + sessionId);
        task.sessionId = sessionId;
        task.sourcePrincipalType = sourceId.isEmpty() ? null : "user";
        task.sourcePrincipalId = sourceId.isEmpty() ? null : sourceId;
        return task;
    }

    private TaiyiAgent agent(String flowId, java.util.function.Supplier<String> token) {
        return TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .accessToken(token)
                .flowId(flowId)
                .streamProtocol(StreamProtocol.SSE)
                .recoveryPolicy(RecoveryPolicy.MANUAL)
                .build();
    }

    private static CollaborationPlugin.TaskDispatch task(String input) {
        CollaborationPlugin.TaskDispatch task = new CollaborationPlugin.TaskDispatch();
        task.taskKind = "remote_task";
        task.taskType = "task";
        task.flowId = "flow-1";
        task.sessionId = "client-session";
        task.inputValue = input;
        return task;
    }

    // ---- PN-C: todo tasks ----

    /** Backend dispatch_todo_task command shape (delivery key "command"). */
    private CollaborationPlugin.TaskDispatch todoTask(String flowId, String requestMode) {
        ObjectNode payload = mapper.createObjectNode()
                .put("task_id", "todo-1")
                .put("task_kind", "todo")
                .put("version", 1);
        ObjectNode command = payload.putObject("command")
                .put("schema_version", 1)
                .put("prompt", "整理本周周报")
                .put("flow_id", flowId)
                .put("target_principal_id", "principal-target")
                .put("notify_on_terminal", true);
        if (requestMode != null) {
            command.put("request_mode", requestMode);
        }
        return CollaborationPlugin.taskFromPayload(payload, "task");
    }

    // ---- S-8/S-9/S-10/S-11: schedule tasks ----

    /**
     * Backend schedule_task.dispatch shape (services/schedule/router.py build_dispatch_payload):
     * request_mode/timeout_seconds at the top level, extended fields (reasoning/model) under
     * "metadata". taskType is "schedule" (set by taskFromPayload's taskType argument).
     */
    private CollaborationPlugin.TaskDispatch scheduleTask(String flowId, String requestMode,
                                                          String prompt, ObjectNode metadata,
                                                          Long timeoutSeconds) {
        ObjectNode payload = mapper.createObjectNode()
                .put("schedule_id", "sched-1")
                .put("run_record_id", "run-rec-1")
                .put("name", "每日报告")
                .put("prompt", prompt)
                .put("flow_id", flowId)
                .put("session_id", "client-session");
        if (requestMode != null) {
            payload.put("request_mode", requestMode);
        }
        if (timeoutSeconds != null) {
            payload.put("timeout_seconds", timeoutSeconds);
        }
        if (metadata != null) {
            payload.set("metadata", metadata);
        }
        return CollaborationPlugin.taskFromPayload(payload, "schedule");
    }

    @Test
    void todoTaskForwardsRequestModeAndReturnsResult() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"todo-done\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(todoTask("flow-1", "plan"), progress -> { });

            assertEquals("todo-done", result.required("text").asText());
            assertEquals(1, requests.size());
            assertEquals("整理本周周报", requests.get(0).required("input_value").asText());
            // request_mode 必须透传，不能被 chat(String) 丢弃回落默认。
            assertEquals("plan", requests.get(0).required("request_type").asText());
            // todo 无 child/source run 关联，不得伪造 parentId/runId（对照 dialogue_subtask）。
            assertTrue(requests.get(0).path("parent_id").isMissingNode()
                    || requests.get(0).path("parent_id").isNull());
        }
    }

    @Test
    void todoResultTextIsTheLastAssistantSegment() throws Exception {
        // Earlier rounds only narrate tool calls; the todo result is the final AI message.
        String body = "event: message\ndata: {\"chunk\":\"let me check the browser\",\"run_id\":\"run-1\"}\n\n"
                + "event: message\ndata: {\"split_assistant_message\":true}\n\n"
                + "event: message\ndata: {\"chunk\":\"screenshot sent\",\"run_id\":\"run-1\"}\n\n"
                + "event: close\ndata: {\"run_finished\":true}\n\n";
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, body));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(todoTask("flow-1", "agent"), progress -> { });

            assertEquals("screenshot sent", result.required("text").asText());
        }
    }

    @Test
    void todoResultKeepsPreviousVisibleSegmentWhenTailIsPureThinking() throws Exception {
        String thinkOpen = String.valueOf('\u003C') + "think" + String.valueOf('\u003E');
        String thinkClose = String.valueOf('\u003C') + "/think" + String.valueOf('\u003E');
        String body = "event: message\ndata: {\"chunk\":\"final answer\",\"run_id\":\"run-1\"}\n\n"
                + "event: message\ndata: {\"split_assistant_message\":true}\n\n"
                + "event: message\ndata: {\"chunk\":\"" + thinkOpen + "only reasoning" + thinkClose
                + "\",\"run_id\":\"run-1\"}\n\n"
                + "event: close\ndata: {\"run_finished\":true}\n\n";
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, body));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(todoTask("flow-1", "agent"), progress -> { });

            assertEquals("final answer", result.required("text").asText());
        }
    }

    @Test
    void todoTaskWithoutRequestModeFallsBackToAgentDefaults() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                TaiyiAgent.builder()
                        .baseUrl(baseUrl)
                        .accessToken(() -> "token")
                        .flowId(flowId)
                        .streamProtocol(StreamProtocol.SSE)
                        .recoveryPolicy(RecoveryPolicy.MANUAL)
                        .requestDefaults(io.taiyiflow.sdk.RequestDefaults.builder()
                                .requestType("ask").build())
                        .build())) {
            handler.execute(todoTask("flow-1", null), progress -> { });
            assertEquals("ask", requests.get(0).required("request_type").asText());
        }
    }

    @Test
    void todoTaskForwardsAttachmentsAsInputFiles() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            CollaborationPlugin.TaskDispatch task = todoTask("flow-1", "agent");
            task.files = List.of("flow-1/session-1/report.docx", "flow-1/session-1/data.xlsx");
            handler.execute(task, progress -> { });

            // 附件以对话请求的 files 字段透传（ChatRequest.inputFiles 的序列化名）。
            JsonNode files = requests.get(0).path("files");
            assertEquals(2, files.size());
            assertEquals("flow-1/session-1/report.docx", files.get(0).asText());
            assertEquals("flow-1/session-1/data.xlsx", files.get(1).asText());
        }
    }

    /** D1-D5: dialog run options ride as top-level keys of the dispatch command_payload. */
    private CollaborationPlugin.TaskDispatch todoTaskWithRunOptions(ObjectNode runOptions) {
        CollaborationPlugin.TaskDispatch task = todoTask("flow-1", "agent");
        ObjectNode commandPayload = ((ObjectNode) task.payload).putObject("command_payload");
        commandPayload.put("schema_version", 1);
        commandPayload.put("prompt", "整理会议纪要");
        commandPayload.put("request_mode", "agent");
        commandPayload.put("flow_id", "flow-1");
        commandPayload.put("notify_on_terminal", true);
        if (runOptions != null) {
            commandPayload.setAll(runOptions);
        }
        return task;
    }

    @Test
    void todoTaskAppliesRunOptionsAndLeavesTheInputUntouched() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> "/remote/" + file.getFileName());
        java.nio.file.Path workspace = java.nio.file.Files.createTempDirectory("ty-run-options-");
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .accessToken(() -> "token")
                .flowId("flow-1")
                .workspace(workspace)
                .streamProtocol(StreamProtocol.SSE)
                .recoveryPolicy(RecoveryPolicy.MANUAL)
                .build();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> agent)) {
            handler.platformTools(flowId -> delivery, flowId -> null);
            ObjectNode options = mapper.createObjectNode()
                    .put("reasoning", true)
                    .put("thinking_effort", "high")
                    .put("model", " gpt-x ")
                    .put("internet_search", false);
            options.putArray("knowledge_scopes").add("kb-1");
            options.putArray("knowledge_docs").add("doc-1");
            ObjectNode result = (ObjectNode) handler.execute(todoTaskWithRunOptions(options), progress -> { });

            JsonNode request = requests.get(0);
            assertTrue(request.required("reasoning").asBoolean());
            assertEquals("high", request.required("thinking_effort").asText());
            assertEquals("gpt-x", request.required("model").asText());
            assertFalse(request.required("internet_search").asBoolean());
            assertEquals("kb-1", request.required("knowledge_scopes").get(0).asText());
            assertEquals("doc-1", request.required("knowledge_docs").get(0).asText());
            assertFalse(request.required("input_value").asText().contains(FileDelivery.DELIVER_PROMPT_HINT));
            // No file was produced: the result still carries an empty files list.
            assertTrue(result.path("files").isArray());
            assertEquals(0, result.path("files").size());
        } finally {
            agent.shutdown();
        }
    }

    @Test
    void todoTaskDropsInvalidRunOptionsAndIgnoresNestedOnes() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode options = mapper.createObjectNode()
                    .put("reasoning", "yes")
                    .put("model", " ")
                    .put("internet_search", 1);
            options.putArray("knowledge_scopes").add("kb-1").add("");
            CollaborationPlugin.TaskDispatch task = todoTaskWithRunOptions(options);
            // Options outside the dispatch command (nested under run_options, or on the payload
            // root) are not part of the contract and must not be read.
            ((ObjectNode) task.payload.path("command_payload")).set("run_options",
                    mapper.createObjectNode().put("reasoning", true).put("model", "nested-model"));
            ((ObjectNode) task.payload).put("reasoning", true);
            ObjectNode result = (ObjectNode) handler.execute(task, progress -> { });

            JsonNode request = requests.get(0);
            for (String field : List.of("reasoning", "thinking_effort", "model", "internet_search",
                    "knowledge_scopes", "knowledge_docs")) {
                assertTrue(!request.has(field) || request.path(field).isNull(), field);
            }
            assertFalse(request.required("input_value").asText().contains("deliver_file"));
            assertTrue(result.path("files").isMissingNode());
        }
    }

    @Test
    void todoRunOptionsDropACustomModel() throws Exception {
        // A custom model may need the user's desktop tunnel; a background Worker keeps the default.
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode options = mapper.createObjectNode()
                    .put("reasoning", true)
                    .put("model", " custom:abc123 ");
            CollaborationPlugin.TaskDispatch task = todoTaskWithRunOptions(options);
            handler.execute(task, progress -> { });

            JsonNode request = requests.get(0);
            assertTrue(!request.has("model") || request.path("model").isNull());
            assertTrue(request.path("reasoning").asBoolean());
        }
    }

    @Test
    void todoTaskDeliversWrittenFilesInTheResult() throws Exception {
        @SuppressWarnings("unchecked")
        List<String> uploaded = new CopyOnWriteArrayList<>();
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("ty-delivery-");
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .accessToken(() -> "token")
                .flowId("flow-1")
                .workspace(root)
                .streamProtocol(StreamProtocol.SSE)
                .recoveryPolicy(RecoveryPolicy.MANUAL)
                .build();
        // Tool paths are resolved against the session workspace; the task has no source
        // user, so the handler binds the child session to the worker's own workspace.
        agent.bindSessionOwner("flow-1", "child-1", AgentSessionTaskHandler.WORKER_OWNED_SESSION_OWNER);
        java.nio.file.Path report = agent.workspaceFor("flow-1", "child-1").resolve("report.md");
        java.nio.file.Files.writeString(report, "done");
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> {
            uploaded.add(flowId + "\0" + sessionId + "\0" + file);
            return "/remote/" + file.getFileName();
        });
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            // The run wrote a workspace file (c_local_write_file result shape).
            delivery.after("child-1", new io.taiyiflow.sdk.transport.envelope.ToolCall("call-1",
                            "c_local_write_file", mapper.createObjectNode()),
                    io.taiyiflow.sdk.transport.envelope.ToolResult.success("call-1",
                            mapper.createObjectNode().put("path", report.toString()).put("written", true)));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"todo-done\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> agent)) {
            handler.platformTools(flowId -> delivery, flowId -> null);
            CollaborationPlugin.TaskDispatch task = todoTaskWithRunOptions(null);
            task.childSessionId = "child-1";
            ObjectNode result = (ObjectNode) handler.execute(task, progress -> { });

            assertEquals(1, result.path("files").size());
            assertEquals("/remote/report.md", result.path("files").get(0).required("file_path").asText());
            assertEquals("report.md", result.path("files").get(0).required("name").asText());
            assertEquals(4, result.path("files").get(0).required("size").asLong());
            assertEquals(List.of("flow-1\0child-1\0" + report.toRealPath()), uploaded);
        } finally {
            agent.shutdown();
        }
    }

    @Test
    void todoTaskConnectsPlatformMcpToolsForTheSession() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();
        List<String> asked = new CopyOnWriteArrayList<>();
        PlatformMcpConnector connector = new PlatformMcpConnector((flowId, clientType) -> {
            asked.add(clientType);
            return mapper.createArrayNode().add(mapper.createObjectNode()
                    .put("id", "srv-1").put("name", "weather").put("server_type", "streamable_http")
                    .put("server_url", "https://mcp.test/mcp").put("default_enabled", true));
        }, java.nio.file.Path.of("."), java.time.Duration.ofSeconds(30));

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.platformTools(flowId -> null, flowId -> connector);
            handler.execute(todoTask("flow-1", "agent"), progress -> { });

            // streamable_http is unsupported in the Java SDK: listed, skipped, never fatal.
            assertEquals(List.of("desktop", "web"), asked);
            assertTrue(requests.get(0).path("client_mcp_servers").isMissingNode()
                    || requests.get(0).path("client_mcp_servers").path("weather").isMissingNode());
        }
    }

    @Test
    void todoTaskWithMismatchedFlowFailsWithoutChat() throws Exception {
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext("/api/v1/run/flow-2/stream", exchange -> {
            chatRequests.incrementAndGet();
            respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.boundFlowId("flow-1");
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> handler.execute(todoTask("flow-2", "agent"), progress -> { }));
            assertTrue(error.getMessage().contains("flow-2"));
            assertTrue(error.getMessage().contains("cross-flow"));
            // 反证：不静默换 flow，也不发起任何 chat。
            assertEquals(0, chatRequests.get());
        }
    }

    @Test
    void todoTaskRunsUnderPlatformChildIdentifiers() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"todo-done\",\"run_id\":\"child-run\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            CollaborationPlugin.TaskDispatch plain = todoTask("flow-1", "agent");
            // 后端 _build_dispatch_payload 把子标识放在负载顶层
            ObjectNode payload = (ObjectNode) plain.payload;
            payload.put("child_session_id", "child-session").put("child_run_id", "child-run");
            ObjectNode result = (ObjectNode) handler.execute(
                    CollaborationPlugin.taskFromPayload(payload, "task"), progress -> { });

            // 平台下发的子会话 / 运行标识必须原样带到会话与首帧，服务端据此反查派活人。
            assertEquals("child-session", requests.get(0).required("session_id").asText());
            assertEquals("child-run", requests.get(0).required("run_id").asText());
            assertEquals("child-session", result.required("session_id").asText());
            assertEquals("child-run", result.required("run_id").asText());
        }
    }

    @Test
    void todoTaskWithoutBoundFlowKeepsPayloadAuthoritative() throws Exception {
        // 未绑定 flow（无 defaultFlowId 的独立 handler / SERVER_DEFAULT 未解析）时，
        // payload flow_id 保持权威——与 remote_task 既有语义一致，不误拒。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-2/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(todoTask("flow-2", "agent"), progress -> { });
            assertEquals("ok", result.required("text").asText());
            assertEquals(1, requests.size());
        }
    }

    @Test
    void todoTaskWithInvalidRequestModeFailsFast() throws Exception {
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            chatRequests.incrementAndGet();
            respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> handler.execute(todoTask("flow-1", "command"), progress -> { }));
            assertTrue(error.getMessage().contains("request_mode"));
            assertEquals(0, chatRequests.get());
        }
    }

    // ---- caller identity: actor_principal_id forwarding ----

    /** todoTask + top-level agent-source caller identity (backend _build_dispatch_payload). */
    private CollaborationPlugin.TaskDispatch todoTaskWithCaller(String sourcePrincipalType,
                                                                String sourcePrincipalId) {
        CollaborationPlugin.TaskDispatch task = todoTask("flow-1", "agent");
        ((ObjectNode) task.payload).put("source_principal_type", sourcePrincipalType);
        ((ObjectNode) task.payload).put("source_principal_id", sourcePrincipalId);
        // Re-parse so the typed fields reflect the payload (same path as a real dispatch).
        return CollaborationPlugin.taskFromPayload(task.payload, "task");
    }

    private void todoStreamContext(List<JsonNode> requests) {
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
    }

    @Test
    void todoTaskForwardsSameOwnerCallerAsActorPrincipal() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.sessionPrincipalIdSupplier(() -> "principal-self");
            handler.sameOwnerProbe(task -> Boolean.TRUE);
            handler.execute(todoTaskWithCaller("agent", "principal-caller"), progress -> { });

            assertEquals(1, requests.size());
            assertEquals("principal-caller", requests.get(0).required("actor_principal_id").asText());
        }
    }

    @Test
    void todoTaskNeverForwardsCrossOwnerOrUnknownCaller() throws Exception {
        // 反证：probe FALSE（跨账号）与 null（未知/探测失败）都不得注入 actor_principal_id，
        // 且任务照常执行（归属探测绝不阻塞执行）。
        for (Boolean probeResult : new Boolean[]{Boolean.FALSE, null}) {
            List<JsonNode> requests = new CopyOnWriteArrayList<>();
            HttpServer localServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            localServer.setExecutor(serverExecutor);
            localServer.createContext("/api/v1/run/flow-1/stream", exchange -> {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            });
            localServer.start();
            String localBaseUrl = "http://127.0.0.1:" + localServer.getAddress().getPort();
            try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId ->
                    TaiyiAgent.builder()
                            .baseUrl(localBaseUrl)
                            .accessToken(() -> "token")
                            .flowId(flowId)
                            .streamProtocol(StreamProtocol.SSE)
                            .recoveryPolicy(RecoveryPolicy.MANUAL)
                            .build())) {
                handler.sessionPrincipalIdSupplier(() -> "principal-self");
                handler.sameOwnerProbe(task -> probeResult);
                ObjectNode result = (ObjectNode) handler.execute(
                        todoTaskWithCaller("agent", "principal-foreign"), progress -> { });
                assertEquals("ok", result.required("text").asText());
                assertEquals(1, requests.size());
                assertTrue(requests.get(0).path("actor_principal_id").isMissingNode()
                        || requests.get(0).path("actor_principal_id").isNull());
            } finally {
                localServer.stop(0);
            }
        }
    }

    @Test
    void todoTaskUserSourceCallerIsNeverForwardedEvenWithTrueProbe() throws Exception {
        // 反证：user 形态 source_principal_id 是裸 userid，即使 probe 误答 TRUE 也不得注入。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();
        AtomicInteger probeCalls = new AtomicInteger();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.sessionPrincipalIdSupplier(() -> "principal-self");
            handler.sameOwnerProbe(task -> {
                probeCalls.incrementAndGet();
                return Boolean.TRUE;
            });
            handler.execute(todoTaskWithCaller("user", "100000"), progress -> { });

            assertEquals(1, requests.size());
            assertTrue(requests.get(0).path("actor_principal_id").isMissingNode()
                    || requests.get(0).path("actor_principal_id").isNull());
            // user 形态在 probe 之前就被拒绝，不产生任何归属探测请求。
            assertEquals(0, probeCalls.get());
        }
    }

    @Test
    void todoTaskSelfCallerSkipsProbeAndInjection() throws Exception {
        // source == 会话主体：后端缺省 actor=principal 已是正确归属，不注入也不探测。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();
        AtomicInteger probeCalls = new AtomicInteger();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.sessionPrincipalIdSupplier(() -> "principal-self");
            handler.sameOwnerProbe(task -> {
                probeCalls.incrementAndGet();
                return Boolean.TRUE;
            });
            handler.execute(todoTaskWithCaller("agent", "principal-self"), progress -> { });

            assertEquals(1, requests.size());
            assertTrue(requests.get(0).path("actor_principal_id").isMissingNode()
                    || requests.get(0).path("actor_principal_id").isNull());
            assertEquals(0, probeCalls.get());
        }
    }

    @Test
    void todoTaskWithoutProbeWiringKeepsLegacyNoInjection() throws Exception {
        // 反证：未接线 probe（独立 handler / 默认值）时保持既有不注入行为，零平台调用。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.execute(todoTaskWithCaller("agent", "principal-caller"), progress -> { });
            assertEquals(1, requests.size());
            assertTrue(requests.get(0).path("actor_principal_id").isMissingNode()
                    || requests.get(0).path("actor_principal_id").isNull());
        }
    }

    @Test
    void todoTaskProbeExceptionDoesNotBlockExecution() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        todoStreamContext(requests);
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.sessionPrincipalIdSupplier(() -> "principal-self");
            handler.sameOwnerProbe(task -> {
                throw new IllegalStateException("probe backend unreachable");
            });
            // probe 抛异常向上传播会破坏执行——handler 必须容忍（DigitalWorker 接线已捕获，
            // 这里验证 handler 侧契约：probe 异常不得让任务失败）。
            ObjectNode result = (ObjectNode) handler.execute(
                    todoTaskWithCaller("agent", "principal-caller"), progress -> { });
            assertEquals("ok", result.required("text").asText());
            assertTrue(requests.get(0).path("actor_principal_id").isMissingNode()
                    || requests.get(0).path("actor_principal_id").isNull());
        }
    }

    // ---- S-8: schedule metadata.reasoning/model consumption ----

    @Test
    void scheduleTaskConsumesMetadataReasoningAndModel() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"done\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode metadata = mapper.createObjectNode()
                    .put("reasoning", true)
                    .put("model", "reasoning-model-x");
            ObjectNode result = (ObjectNode) handler.execute(
                    scheduleTask("flow-1", "agent", "生成报告", metadata, null), progress -> { });

            assertEquals("done", result.required("text").asText());
            assertEquals(1, requests.size());
            // S-8: metadata.reasoning/model must reach the stream request, not be dropped.
            assertTrue(requests.get(0).required("reasoning").asBoolean());
            assertEquals("reasoning-model-x", requests.get(0).required("model").asText());
        }
    }

    @Test
    void scheduleTaskWithoutMetadataOmitsReasoningAndModel() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.execute(scheduleTask("flow-1", "agent", "生成报告", null, null), progress -> { });

            assertEquals(1, requests.size());
            // No metadata: reasoning/model stay absent so agent-level defaults apply.
            assertTrue(requests.get(0).path("reasoning").isMissingNode()
                    || requests.get(0).path("reasoning").isNull());
            assertTrue(requests.get(0).path("model").isMissingNode()
                    || requests.get(0).path("model").isNull());
        }
    }

    // ---- S-9: schedule request_mode forwarding + command mode ----

    @Test
    void scheduleTaskForwardsRequestMode() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.execute(scheduleTask("flow-1", "plan", "规划任务", null, null), progress -> { });

            assertEquals(1, requests.size());
            assertEquals("plan", requests.get(0).required("request_type").asText());
        }
    }

    @Test
    void scheduleTaskWithInvalidRequestModeFailsFast() throws Exception {
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            chatRequests.incrementAndGet();
            respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            // "command" is handled by the command executor, not the model path; an unknown mode
            // such as "bogus" must fail fast before any stream.
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> handler.execute(scheduleTask("flow-1", "bogus", "x", null, null),
                            progress -> { }));
            assertTrue(error.getMessage().contains("request_mode"));
            assertEquals(0, chatRequests.get());
        }
    }

    @Test
    void scheduleCommandTaskRunsThroughExecutorWithoutModel() throws Exception {
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            chatRequests.incrementAndGet();
            respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        AtomicReference<String> executed = new AtomicReference<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            handler.scheduleCommandExecutor(command -> {
                executed.set(command);
                return "command-output-line";
            });
            ObjectNode result = (ObjectNode) handler.execute(
                    scheduleTask("flow-1", "command", "echo hello", null, null), progress -> { });

            // S-9: the command runs directly (no model stream) and its output is the result text.
            assertEquals("echo hello", executed.get());
            assertEquals(0, chatRequests.get());
            assertEquals("command-output-line", result.required("text").asText());
            assertTrue(result.has("summary"));
            assertTrue(result.has("duration_ms"));
        }
    }

    @Test
    void scheduleCommandTaskFailsWhenExecutorNotConfigured() throws Exception {
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            chatRequests.incrementAndGet();
            respond(exchange, 200, "event: close\ndata: {\"run_finished\":true}\n\n");
        });
        server.start();

        // Default handler: no executor wired. A command task must fail explicitly (never silently
        // sent to the model — the old S-9 side-effect risk).
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> handler.execute(scheduleTask("flow-1", "command", "echo hello", null, null),
                            progress -> { }));
            assertTrue(error.getMessage().contains("command-mode"));
            assertEquals(0, chatRequests.get());
        }
    }

    // ---- S-11: schedule summary + duration_ms ----

    @Test
    void scheduleResultCarriesSummaryAndDurationMs() throws Exception {
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"final answer\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(
                    scheduleTask("flow-1", "agent", "x", null, null), progress -> { });

            assertEquals("final answer", result.required("text").asText());
            // No split event: the whole run is one segment, summary falls back to the full text.
            assertEquals("final answer", result.required("summary").asText());
            assertTrue(result.required("duration_ms").asLong() >= 0);
        }
    }

    @Test
    void scheduleSummaryTakesLastAssistantSegment() throws Exception {
        // Two assistant segments delimited by split_assistant_message; the summary must be the
        // LAST one (Electron 034d03c7 parity), thinking stripped, <= 100 chars.
        String body = "event: message\ndata: {\"chunk\":\"first segment\",\"run_id\":\"run-1\"}\n\n"
                + "event: message\ndata: {\"split_assistant_message\":true,\"message_id\":\"m-1\"}\n\n"
                + "event: message\ndata: {\"chunk\":\"second segment\",\"run_id\":\"run-1\"}\n\n"
                + "event: close\ndata: {\"run_finished\":true}\n\n";
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, body));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(
                    scheduleTask("flow-1", "agent", "x", null, null), progress -> { });

            // text keeps the full raw chunk accumulation (the historical result_payload.text
            // contract feeding task_result notifications is unchanged — chunks concatenate as
            // streamed); summary is only the LAST assistant segment delimited by the split.
            assertEquals("first segmentsecond segment", result.required("text").asText());
            assertEquals("second segment", result.required("summary").asText());
        }
    }

    @Test
    void scheduleSummaryStripsThinkingFromLastSegment() throws Exception {
        // The last segment carries a think block; the summary must drop the reasoning and keep
        // only the visible tail (CLI splitThinkingContent parity). Think tags are assembled from
        // char constants so this source never embeds the literal control characters.
        String thinkOpen = String.valueOf('\u003C') + "think" + String.valueOf('\u003E');
        String thinkClose = String.valueOf('\u003C') + "/think" + String.valueOf('\u003E');
        String body = "event: message\ndata: {\"chunk\":\"visible head\",\"run_id\":\"run-1\"}\n\n"
                + "event: message\ndata: {\"split_assistant_message\":true}\n\n"
                + "event: message\ndata: {\"chunk\":\"" + thinkOpen + "reasoning...thinking" + thinkClose
                + "answer\",\"run_id\":\"run-1\"}\n\n"
                + "event: close\ndata: {\"run_finished\":true}\n\n";
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, body));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(
                    scheduleTask("flow-1", "agent", "x", null, null), progress -> { });

            assertEquals("answer", result.required("summary").asText());
        }
    }

    @Test
    void scheduleSummaryTruncatesToHundredChars() throws Exception {
        // A last segment longer than 100 characters is truncated to exactly 100.
        String longSegment = "y".repeat(150);
        String body = "event: message\ndata: {\"chunk\":\"" + longSegment + "\",\"run_id\":\"run-1\"}\n\n"
                + "event: close\ndata: {\"run_finished\":true}\n\n";
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, body));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(
                    scheduleTask("flow-1", "agent", "x", null, null), progress -> { });

            String summary = result.required("summary").asText();
            assertEquals(100, summary.length());
            assertEquals("y".repeat(100), summary);
        }
    }

    @Test
    void nonScheduleTaskResultHasNoSummaryField() throws Exception {
        // The summary/duration_ms additions are schedule-only; remote_task keeps the historical
        // session_id/run_id/text shape (no summary field).
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"ok\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(task("plain"), progress -> { });

            assertEquals("ok", result.required("text").asText());
            assertTrue(result.path("summary").isMissingNode());
            assertTrue(result.path("duration_ms").isMissingNode());
        }
    }

    @Test
    void todoTaskCancelSemanticsMatchRemoteTask() throws Exception {
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        AtomicInteger cancelCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                holdFirstStream(exchange, firstRequest, streamRelease));
        server.createContext("/api/v1/run/sessions/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            cancelCalls.incrementAndGet();
            respond(exchange, 202, "{\"status\":\"cancel_requested\"}");
        });
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            CollaborationPlugin.TaskDispatch task = todoTask("flow-1", "agent");
            AtomicReference<TaskControl> control = new AtomicReference<>();
            handler.onControl((registered, registeredControl) -> {
                if (registered == task) {
                    control.set(registeredControl);
                }
            }, (ignored, ignoredControl) -> { });
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                Future<Object> running = executor.submit(() -> handler.execute(task, progress -> { }));
                assertTrue(firstRequest.await(5, TimeUnit.SECONDS));
                assertNotNull(control.get());
                control.get().cancel();
                streamRelease.countDown();
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> running.get(5, TimeUnit.SECONDS));
                assertTrue(failure.getCause() instanceof TaskCancelledException);
                assertEquals(1, cancelCalls.get(), "todo cancel issues the same remote cancel as remote_task");
            } finally {
                streamRelease.countDown();
                executor.shutdownNow();
            }
        }
    }

    // ---- Reasoning strip on terminal result text (task_result notification leak fix) ----

    @Test
    void stripThinkingKeepsOnlyVisibleSegments() {
        // Closed block between visible segments; multiple blocks; unclosed trailing block.
        assertEquals("before\n\nafter", AgentSessionTaskHandler.stripThinking(
                "before<think>secret plan</think>after<think>more</think>"));
        assertEquals("head", AgentSessionTaskHandler.stripThinking("head<think>interrupted"));
        assertEquals("", AgentSessionTaskHandler.stripThinking("<think>only reasoning"));
        assertEquals("tail", AgentSessionTaskHandler.stripThinking("<think>hidden</think>tail"));
        // Counter-proof: plain text without tags passes through unchanged (trimmed).
        assertEquals("plain result", AgentSessionTaskHandler.stripThinking("  plain result  "));
        assertEquals("", AgentSessionTaskHandler.stripThinking(""));
    }

    @Test
    void todoResultTextExcludesThinkBlocks() throws Exception {
        // The backend streams reasoning inside data.chunk; result_payload.text feeds the
        // platform task_result notification verbatim, so thinking must not leak into it.
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200,
                        "event: message\ndata: {\"chunk\":\"<think>内部推理\",\"run_id\":\"run-1\"}\n\n"
                        + "event: message\ndata: {\"chunk\":\"不应外泄</think>周报已整理完成。\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();

        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            ObjectNode result = (ObjectNode) handler.execute(todoTask("flow-1", "agent"), progress -> { });
            assertEquals("周报已整理完成。", result.required("text").asText());
        }
    }

    @Test
    void adoptedTaskResultTextExcludesThinkBlocks() throws Exception {
        AtomicBoolean backfilled = new AtomicBoolean();
        server.createContext("/api/v1/run/tool-calls/waiting", exchange ->
                respond(exchange, 200, backfilled.get() ? "[]"
                        : "[{\"run_id\":\"run-1\",\"call_id\":\"call-1\",\"session_id\":\"client-session\","
                            + "\"flow_id\":\"flow-1\",\"tool_name\":\"approve_me\",\"status\":\"waiting\"}]"));
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, backfilled.get()
                        ? "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                            + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"
                        : "[]"));
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                respond(exchange, 200,
                        "event: message\ndata: {\"chunk\":\"<think>推理过程</think>可见结论\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n"));
        server.start();
        List<Object> successes = new CopyOnWriteArrayList<>();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(flowId -> agent(flowId, () -> "token"))) {
            handler.onAdoptedTaskOutcome((task, result) -> successes.add(result), (task, error) -> { });
            CollaborationPlugin.TaskDispatch snapshotTask = task("run");
            snapshotTask.taskId = "task-adopted-think";
            handler.adoptWaitingTask(snapshotTask);
            awaitValue(() -> handler.countSessionsInState(SessionState.WAITING) == 1);
            backfilled.set(true);
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), ack -> { });
            awaitValue(() -> !successes.isEmpty());
            JsonNode result = mapper.valueToTree(successes.get(0));
            assertEquals("可见结论", result.path("text").asText());
        }
    }

    // ---- D-AT-RESUME-RACE: resume notification arrives before the frozen origin stream closes ----

    /**
     * Origin stream: working chunk + tool_call_status(waiting) delivered, then HELD OPEN
     * (no checkpoint-created, no close) — the local state stays STREAMING with an observed
     * outstanding suspension, exactly the real-platform race window (backfill → immediate
     * ready notification while the backend freeze has not settled the origin stream yet).
     */
    private void holdSuspendedStream(HttpExchange exchange, CountDownLatch suspensionSeen,
                                     CountDownLatch streamRelease) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().write(("event: message\ndata: {\"chunk\":\"working\","
                + "\"run_id\":\"run-1\",\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                + "event: message\ndata: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\","
                + "\"execution_attempt_id\":\"attempt-1\",\"tool_call\":{\"call_id\":\"call-1\","
                + "\"status\":\"waiting\",\"wait_reason\":\"tool_suspend\"}}\n\n")
                .getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
        suspensionSeen.countDown();
        try {
            streamRelease.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        // The origin freeze settles late: checkpoint-created(waiting) + close. The missed-event
        // fallback (observed suspension + server close) settles the session WAITING.
        exchange.getResponseBody().write(("event: message\ndata: {\"name\":\"agent_loop_checkpoint_created\","
                + "\"session_id\":\"client-session\",\"run_id\":\"run-1\",\"checkpoint_id\":\"checkpoint-1\","
                + "\"checkpoint_status\":\"waiting\",\"pause_reason\":\"tool_suspend\","
                + "\"requires_user_resume\":false}\n\n"
                + "event: close\ndata: {\"run_finished\":true}\n\n").getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
        exchange.close();
    }

    @Test
    void resumeNotificationDuringPreFreezeStreamingDefersUntilWaitingThenResumes() throws Exception {
        // D-AT-RESUME-RACE (AT-E2/E3/E4 root cause): the ready notification arrives while the
        // origin stream is still STREAMING with an observed suspension. The old behavior
        // acked already_running, burning the notification; after the late freeze close no
        // redelivery ever came and the task stranded in WAITING forever. The fix parks the
        // request and resumes once the session settles WAITING.
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        CountDownLatch suspensionSeen = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            JsonNode body = mapper.readTree(exchange.getRequestBody());
            requests.add(body);
            turn.incrementAndGet();
            if (requests.size() == 1) {
                holdSuspendedStream(exchange, suspensionSeen, streamRelease);
            } else {
                respond(exchange, 200, "event: message\ndata: {\"chunk\":\"resumed\",\"run_id\":\"run-1\"}\n\n"
                        + "event: close\ndata: {\"run_finished\":true}\n\n");
            }
        });
        server.createContext("/api/v1/run/checkpoints/resumable", exchange ->
                respond(exchange, 200, "[{\"id\":\"checkpoint-1\",\"session_id\":\"client-session\","
                        + "\"run_id\":\"run-1\",\"status\":\"ready\",\"version\":3}]"));
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(suspensionSeen.await(5, TimeUnit.SECONDS));
            awaitValue(() -> handler.countSessionsInState(SessionState.STREAMING) == 1);
            // The server flush precedes client-side consumption: wait until the waiting
            // tool_call_status actually landed in the session's RunContext.
            awaitValue(() -> handler.anySessionHasOutstandingSuspensions());

            // Notification arrives BEFORE the origin stream closes: no immediate ack
            // (neither already_running nor accepted) — the request is parked.
            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            Thread.sleep(300);
            assertTrue(acks.isEmpty(), "parked resume must not ack before the freeze settles, got: " + acks
                    + " state=" + handler.countSessionsInState(SessionState.STREAMING) + "/"
                    + handler.countSessionsInState(SessionState.WAITING) + "/"
                    + handler.countSessionsInState(SessionState.DISCONNECTED));
            assertEquals(1, requests.size(), "no resume stream may open while the origin is live");
            assertFalse(result.isDone());

            // Origin freeze settles late → WAITING → parked request resumes the checkpoint.
            streamRelease.countDown();
            awaitValue(() -> requests.size() == 2);
            awaitValue(() -> !acks.isEmpty());
            assertEquals(List.of("accepted"), acks);
            assertEquals("resume", requests.get(1).required("execution_mode").asText());
            assertEquals("checkpoint-1", requests.get(1).required("checkpoint_id").asText());
            ObjectNode completed;
            try {
                completed = (ObjectNode) result.get(10, TimeUnit.SECONDS);
            } catch (ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new AssertionError("task did not settle; states STREAMING/WAITING/DISCONNECTED/DONE="
                        + handler.countSessionsInState(SessionState.STREAMING) + "/"
                        + handler.countSessionsInState(SessionState.WAITING) + "/"
                        + handler.countSessionsInState(SessionState.DISCONNECTED) + "/"
                        + handler.countSessionsInState(SessionState.DONE)
                        + " acks=" + acks + " requests=" + requests.size(), failure);
            }
            assertEquals("workingresumed", completed.required("text").asText());
        } finally {
            streamRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void resumeNotificationWithoutObservedSuspensionStillAcksAlreadyRunning() throws Exception {
        // Counter-proof: a plain executing run (no tool_call_status waiting observed) keeps
        // the already_running semantics — the deferral must not swallow genuine busy acks.
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/flow-1/stream", exchange ->
                holdFirstStream(exchange, firstRequest, streamRelease));
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(firstRequest.await(2, TimeUnit.SECONDS));

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);

            assertEquals(List.of("already_running"), acks);
            assertEquals(0, checkpointCalls.get());
            streamRelease.countDown();
            // holdFirstStream closes without a server close event (transport EOF): under
            // MANUAL recovery the session settles DISCONNECTED, not DONE — the execute()
            // loop keeps waiting for a recovery driver, so the future stays pending.
            awaitValue(() -> handler.countSessionsInState(SessionState.DISCONNECTED) == 1);
            assertFalse(result.isDone());
        } finally {
            streamRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void deferredResumeSettlesIgnoredStaleWhenRunEndsWithoutFreeze() throws Exception {
        // The parked request must not hang forever when the run settles DONE instead of
        // freezing (e.g. the suspension was resolved server-side before the freeze): the
        // notification is answered ignored_stale, never left dangling.
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        CountDownLatch suspensionSeen = new CountDownLatch(1);
        CountDownLatch streamRelease = new CountDownLatch(1);
        server.createContext("/api/v1/run/flow-1/stream", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(("event: message\ndata: {\"chunk\":\"working\","
                    + "\"run_id\":\"run-1\",\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n"
                    + "event: message\ndata: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\","
                    + "\"tool_call\":{\"call_id\":\"call-1\",\"status\":\"waiting\"}}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            suspensionSeen.countDown();
            try {
                streamRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            // The call resolved and the run completed normally: status success clears the
            // observed suspension, then a plain run_finished close settles DONE.
            exchange.getResponseBody().write(("event: message\ndata: {\"name\":\"tool_call_status\","
                    + "\"run_id\":\"run-1\",\"tool_call\":{\"call_id\":\"call-1\",\"status\":\"success\"}}\n\n"
                    + "event: message\ndata: {\"chunk\":\"done\",\"run_id\":\"run-1\"}\n\n"
                    + "event: close\ndata: {\"run_finished\":true}\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            exchange.close();
        });
        AtomicInteger checkpointCalls = new AtomicInteger();
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        server.start();
        List<String> acks = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try (AgentSessionTaskHandler handler = new AgentSessionTaskHandler(
                flowId -> agent(flowId, () -> "token"))) {
            Future<Object> result = caller.submit(() -> handler.execute(task("run"), progress -> { }));
            assertTrue(suspensionSeen.await(5, TimeUnit.SECONDS));
            awaitValue(() -> handler.anySessionHasOutstandingSuspensions());

            handler.resumeAgentLoop(resumeRequest("checkpoint-1", 3), acks::add);
            Thread.sleep(200);
            assertTrue(acks.isEmpty());

            streamRelease.countDown();
            ObjectNode completed = (ObjectNode) result.get(10, TimeUnit.SECONDS);
            assertEquals("workingdone", completed.required("text").asText());
            awaitValue(() -> !acks.isEmpty());
            // DONE with no resumable checkpoint: the re-entered resumeAgentLoop answers
            // ignored_stale (checkpoint gone), never accepted, never a second stream.
            assertEquals(List.of("ignored_stale"), acks);
            assertEquals(1, requests.size());
        } finally {
            streamRelease.countDown();
            caller.shutdownNow();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
