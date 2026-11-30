package io.taiyiflow.sdk.core.session;

import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.state.SessionState;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgentSessionExecutionControlTest {

    private HttpServer server;
    private ExecutorService serverExecutor;
    private TaiyiAgent agent;
    private final CountDownLatch streamRelease = new CountDownLatch(1);
    private final CountDownLatch pauseEntered = new CountDownLatch(1);
    private final CountDownLatch pauseRelease = new CountDownLatch(1);
    private volatile boolean blockPause;
    private volatile int pauseStatus = 202;
    private volatile String pauseResponseStatus = "paused";
    private volatile boolean emitCheckpointOnPause;
    private volatile boolean closeWithoutCheckpointOnPause;
    private volatile java.io.OutputStream activeStreamBody;

    private void streamWrite(String sse) {
        java.io.OutputStream body = activeStreamBody;
        if (body == null) {
            return;
        }
        try {
            synchronized (this) {
                body.write(sse.getBytes(StandardCharsets.UTF_8));
                body.flush();
            }
        } catch (IOException ignored) {
            // stream may already be closed by the client
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/api/v1/run/flow-1/stream", this::handleStream);
        server.createContext("/api/v1/run/sessions/", this::handleControl);
        server.start();
        agent = TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key")
                .flowId("flow-1")
                .clientId("client-1")
                .deviceId("device-1")
                .streamProtocol(StreamProtocol.SSE)
                .build();
    }

    @AfterEach
    void tearDown() {
        streamRelease.countDown();
        pauseRelease.countDown();
        if (agent != null) {
            agent.shutdown();
        }
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    @Test
    void pauseIsMutuallyExclusiveWithChatAndFreezesSession() throws Exception {
        blockPause = true;
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<?> pause = caller.submit(() -> {
                try {
                    session.pause();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(pauseEntered.await(2, TimeUnit.SECONDS));
            assertEquals(SessionState.PAUSING, session.getState());
            assertThrows(IllegalStateException.class, () -> session.chat("concurrent"));
            pauseRelease.countDown();
            pause.get(2, TimeUnit.SECONDS);

            assertEquals(SessionState.PAUSED, session.getState());
            assertFalse(session.isActive());
            assertTrue(session.await(Duration.ofSeconds(1)));
            assertEquals("run-1", session.getRunContext().getRunId());
            assertEquals("attempt-1", session.getRunContext().getExecutionAttemptId());
            assertEquals("event-1", session.getRunContext().getAfterEventId());
            assertThrows(IllegalStateException.class, () -> session.chat("still paused"));
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void pausedSessionStillOccupiesConcurrencySlot() throws Exception {
        TaiyiAgent limited = TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key")
                .flowId("flow-1")
                .streamProtocol(StreamProtocol.SSE)
                .maxSessionConcurrency(1)
                .build();
        try {
            AgentSession session = limited.newSession("session-1").chat("hello");
            awaitRun(session);
            session.pause();
            assertEquals(SessionState.PAUSED, session.getState());

            AgentSession other = limited.newSession("session-2");
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> other.chat("second"));
            assertTrue(error.getMessage().contains("Maximum concurrent executing sessions reached: 1"));
        } finally {
            limited.shutdown();
        }
    }

    @Test
    void failedPauseRestoresStreamingState() throws Exception {
        pauseStatus = 409;
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        assertThrows(Exception.class, session::pause);
        assertEquals(SessionState.STREAMING, session.getState());
        session.interrupt();
        assertEquals(SessionState.INTERRUPTED, session.getState());
    }

    @Test
    void transportCloseAloneDoesNotConfirmPause() throws Exception {
        blockPause = true;
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);
        ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<?> pause = caller.submit(() -> {
                try {
                    session.pause();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(pauseEntered.await(2, TimeUnit.SECONDS));
            assertEquals(SessionState.PAUSING, session.getState());

            streamRelease.countDown();
            awaitState(session, SessionState.DISCONNECTED);

            assertTrue(session.await(Duration.ofSeconds(1)));
            assertEquals(SessionState.DISCONNECTED, session.getState());
            pauseRelease.countDown();
            pause.get(2, TimeUnit.SECONDS);
            assertEquals(SessionState.PAUSED, session.getState());
        } finally {
            streamRelease.countDown();
            pauseRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void pauseRequestedFinalizesOnCheckpointEvent() throws Exception {
        // 真实平台时序（R5 批次 3 AH-3 实测）：执行中 pause 返回 pause_requested，
        // 检查点事件随后从流内下发；SDK 须保持 PAUSING 并在事件到达时终态化 PAUSED。
        pauseResponseStatus = "pause_requested";
        emitCheckpointOnPause = true;
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        var result = session.pause();

        assertEquals("pause_requested", result.getStatus());
        awaitState(session, SessionState.PAUSED);
        assertFalse(session.isActive());
        assertTrue(session.await(Duration.ofSeconds(1)));
        assertEquals("run-1", session.getRunContext().getRunId());
        assertThrows(IllegalStateException.class, () -> session.chat("still paused"));
    }

    @Test
    void pauseRequestedFinalizesOnServerCloseWithoutCheckpointEvent() throws Exception {
        // 跨实例检查点事件发布失败时，服务端在暂停检查点直接关流；
        // 已受理的 pause_requested 不得被误读为正常完成（DONE）。
        pauseResponseStatus = "pause_requested";
        closeWithoutCheckpointOnPause = true;
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        var result = session.pause();

        assertEquals("pause_requested", result.getStatus());
        awaitState(session, SessionState.PAUSED);
        assertTrue(session.await(Duration.ofSeconds(1)));
        assertEquals(SessionState.PAUSED, session.getState());
    }

    @Test
    void cancelTerminatesSessionAndIgnoresLateStreamClose() throws Exception {
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        var result = session.cancel();

        assertEquals("cancel_requested", result.getStatus());
        assertEquals(SessionState.CANCELLED, session.getState());
        assertFalse(session.isActive());
        assertTrue(session.await(Duration.ofSeconds(1)));
        assertEquals("run-1", session.getRunContext().getRunId());
    }

    private void handleStream(HttpExchange exchange) throws IOException {
        if (!"/api/v1/run/flow-1/stream".equals(exchange.getRequestURI().getPath())) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().add("X-TaiyiFlow-Session-id", "session-1");
        exchange.sendResponseHeaders(200, 0);
        activeStreamBody = exchange.getResponseBody();
        exchange.getResponseBody().write(("event: message\n"
                + "data: {\"chunk\":\"working\",\"run_id\":\"run-1\","
                + "\"execution_attempt_id\":\"attempt-1\",\"event_id\":\"event-1\"}\n\n")
                .getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
        try {
            streamRelease.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            activeStreamBody = null;
            exchange.close();
        }
    }

    private void handleControl(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/pause")) {
            pauseEntered.countDown();
            if (blockPause) {
                try {
                    pauseRelease.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (pauseStatus != 202) {
                exchange.sendResponseHeaders(pauseStatus, -1);
                exchange.close();
                return;
            }
            // 先回响应（真实后端在提交暂停受理后立即返回），再按配置从流内下发后续事件
            respond(exchange, 202, "{\"session_id\":\"session-1\",\"run_id\":\"run-1\","
                    + "\"status\":\"" + pauseResponseStatus + "\",\"request_id\":\"request-1\","
                    + "\"checkpoint_id\":\"checkpoint-1\"}");
            if (emitCheckpointOnPause) {
                // 真实后端时序：pause 受理返回 pause_requested，检查点事件稍后从流内下发
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                streamWrite(("event: message\n"
                        + "data: {\"name\":\"agent_loop_checkpoint_created\",\"session_id\":\"session-1\","
                        + "\"run_id\":\"run-1\",\"checkpoint_id\":\"checkpoint-1\","
                        + "\"checkpoint_status\":\"paused\",\"pause_reason\":\"user\","
                        + "\"requires_user_resume\":true}\n\n"));
                streamRelease.countDown();
            } else if (closeWithoutCheckpointOnPause) {
                // 服务端在暂停检查点直接结束流（跨实例事件发布失败时的退化路径）
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                streamWrite("event: close\ndata: {\"run_finished\":true}\n\n");
                streamRelease.countDown();
            } else {
                streamRelease.countDown();
            }
        } else if (path.endsWith("/cancel")) {
            streamRelease.countDown();
            respond(exchange, 202, "{\"session_id\":\"session-1\",\"run_id\":\"run-1\","
                    + "\"status\":\"cancel_requested\",\"request_id\":\"request-2\"}");
        } else {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void awaitRun(AgentSession session) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (session.getRunContext().getRunId() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("run-1", session.getRunContext().getRunId());
    }

    private static void awaitState(AgentSession session, SessionState expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (session.getState() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, session.getState());
    }
}
