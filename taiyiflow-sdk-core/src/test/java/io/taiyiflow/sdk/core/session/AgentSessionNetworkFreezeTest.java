package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GS-D test matrix: server-initiated network freeze (graceful shutdown) must settle
 * DISCONNECTED, never a false DONE — including when the close carries run_finished=true
 * (attach subscription end / cross-instance replay). Payloads mirror the backend
 * services/agent_loop/control.py::_publish_network_freeze_event and the network checkpoint
 * publisher verbatim. T-B2/T-B3 are counter-proofs: without the freeze-marker branch in
 * handleStreamClose they fail with a false DONE.
 */
class AgentSessionNetworkFreezeTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Queue<StreamBehavior> streamBehaviors = new ConcurrentLinkedQueue<>();
    private final List<JsonNode> streamRequests = new CopyOnWriteArrayList<>();
    private final CountDownLatch initialRelease = new CountDownLatch(1);
    private final AtomicInteger checkpointCalls = new AtomicInteger();

    private HttpServer server;
    private ExecutorService serverExecutor;
    private TaiyiAgent agent;
    private volatile String checkpointResponse = "[]";
    private volatile String sessionResponse = "{}";
    private volatile int checkpointStatus = 200;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/api/v1/run/flow-1/stream", this::handleStream);
        server.createContext("/api/v1/run/sessions/", this::handleControl);
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            respond(exchange, checkpointStatus, checkpointResponse);
        });
        server.createContext("/api/v1/agents/flows/flow-1/sessions/", exchange ->
                respond(exchange, 200, sessionResponse));
        server.createContext("/api/v1/agents/client/call/result", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, "{}");
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        initialRelease.countDown();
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

    // ---- T-B1: freeze -> network checkpoint -> close (no run_finished) -> DISCONNECTED;
    //      AUTO recovery resumes with execution_mode=resume, empty input, same run_id. ----

    @Test
    void freezeThenCheckpointThenEofSettlesDisconnectedAndAutoResumes() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenEof);
        streamBehaviors.add((exchange, request) -> complete(exchange));
        checkpointResponse = """
                [{"id":"checkpoint-n1","session_id":"session-1","run_id":"run-1",
                  "status":"ready","version":2}]
                """;
        agent = newAgent(RecoveryPolicy.AUTO, 2);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.DONE, session.getState());
        assertEquals(2, streamRequests.size());
        JsonNode resume = streamRequests.get(1);
        assertEquals("resume", resume.required("execution_mode").asText());
        assertEquals("", resume.required("input_value").asText());
        assertEquals("run-1", resume.required("run_id").asText());
        assertEquals("checkpoint-n1", resume.required("checkpoint_id").asText());
        assertEquals(2, resume.required("checkpoint_version").asInt());
    }

    // ---- T-B2 (counter-proof): freeze -> checkpoint -> close WITH run_finished=true must
    //      still settle DISCONNECTED. Without the freeze branch this fails as false DONE. ----

    @Test
    void freezeThenCloseWithRunFinishedStillDisconnectedNotDone() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenRunFinishedClose);
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.DISCONNECTED, session.getState(),
                "freeze fact must outrank run_finished=true on the close");
        assertEquals(1, streamRequests.size(), "MANUAL must not auto-resume");
    }

    // ---- T-B3 (counter-proof): freeze event lost; network checkpoint alone + close with
    //      run_finished=true must still settle DISCONNECTED. ----

    @Test
    void networkCheckpointAloneWithRunFinishedCloseStillDisconnected() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::checkpointOnlyThenRunFinishedClose);
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    @Test
    void networkCheckpointAloneThenEofStillDisconnected() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::checkpointOnlyThenEof);
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        awaitValue(() -> session.getState() == SessionState.DISCONNECTED);
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    // ---- T-B4: out-of-order checkpoint before freeze; freeze then EOF without close. ----

    @Test
    void checkpointBeforeFreezeOutOfOrderStillDisconnected() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::checkpointBeforeFreezeThenRunFinishedClose);
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    @Test
    void freezeThenEofWithoutCloseStillDisconnected() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeThenEof);
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        awaitValue(() -> session.getState() == SessionState.DISCONNECTED);
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    // ---- T-B5: duplicate freeze + checkpoint + close drive exactly one disconnect and one
    //      AUTO resume; the resumed run's own run_finished=true close finalizes DONE. ----

    @Test
    void duplicateFreezeEventsDriveOneRecoveryAndResumedCloseIsAuthoritative() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::duplicateFreezeThenRunFinishedClose);
        streamBehaviors.add((exchange, request) -> complete(exchange));
        checkpointResponse = """
                [{"id":"checkpoint-n1","session_id":"session-1","run_id":"run-1",
                  "status":"ready","version":2}]
                """;
        agent = newAgent(RecoveryPolicy.AUTO, 3);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.DONE, session.getState(),
                "the resumed execution's terminal close must finalize DONE, not re-freeze");
        assertEquals(2, streamRequests.size(), "exactly one resume after the duplicate freeze");
        assertEquals(1, checkpointCalls.get());
    }

    // ---- T-B6: user pause keeps precedence over a freeze observation. ----

    @Test
    void userPauseCheckpointAfterFreezeStillPausesNotDisconnects() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeThenUserPauseClose);
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.PAUSED, session.getState(),
                "user pause outranks the network freeze observation");
    }

    // ---- T-B7: license terminal error is never swallowed by the freeze marker. ----

    @Test
    void licenseErrorAfterFreezeStillFailsRecovery() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeThenLicenseErrorClose);
        agent = newAgent(RecoveryPolicy.AUTO, 3);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.ERROR, session.getState(),
                "license expiry requires renewal, never auto-resume");
        assertEquals(1, streamRequests.size());
        assertEquals(0, checkpointCalls.get());
    }

    // ---- T-B8: attach stream freeze + run_finished=true close -> DISCONNECTED; the
    //      subsequent resume(checkpoint) consumes the freeze so its close finalizes DONE. ----

    @Test
    void attachFreezeCloseDisconnectedThenResumeCompletesDone() throws Exception {
        streamBehaviors.add(this::initialRunAndEof);
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenRunFinishedClose);
        streamBehaviors.add((exchange, request) -> complete(exchange));
        checkpointResponse = """
                [{"id":"checkpoint-n1","session_id":"session-1","run_id":"run-1",
                  "status":"ready","version":2}]
                """;
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);

        session.attach();
        awaitValue(() -> session.getState() == SessionState.DISCONNECTED);
        assertEquals("attach", streamRequests.get(1).required("execution_mode").asText());

        session.resume();
        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.DONE, session.getState());
        assertEquals(3, streamRequests.size());
        assertEquals("resume", streamRequests.get(2).required("execution_mode").asText());
    }

    // ---- T-B9: HTTP 503 server_draining on the recovery probe is retryable with bounded
    //      backoff; retry_after is a lower-bound hint capped by recoveryMaxBackoff. ----

    @Test
    void drainingProbeIsRetriedWithBoundedBackoffThenResumes() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenEof);
        streamBehaviors.add((exchange, request) -> complete(exchange));
        checkpointResponse = """
                [{"id":"checkpoint-n1","session_id":"session-1","run_id":"run-1",
                  "status":"ready","version":2}]
                """;
        // First probe: 503 server_draining with retry_after=1; later probes succeed.
        AtomicInteger probes = new AtomicInteger();
        server.removeContext("/api/v1/run/checkpoints/resumable");
        server.createContext("/api/v1/run/checkpoints/resumable", exchange -> {
            checkpointCalls.incrementAndGet();
            if (probes.incrementAndGet() == 1) {
                exchange.getResponseHeaders().set("Retry-After", "1");
                respond(exchange, 503,
                        "{\"error\":\"服务正在重启，请稍后重试\",\"type\":\"server_draining\",\"retry_after\":1}");
            } else {
                respond(exchange, 200, checkpointResponse);
            }
        });
        agent = newAgent(RecoveryPolicy.AUTO, 3);
        long start = System.nanoTime();
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(10)), () -> "state=" + session.getState());
        assertEquals(SessionState.DONE, session.getState());
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // retry_after=1 hint must not be ignored (>= ~1s) nor exceed the 2s max backoff budget
        // per attempt; two attempts stay well under 6s.
        assertTrue(elapsedMillis >= 900, "retry_after hint should floor the backoff, elapsed=" + elapsedMillis);
        assertTrue(elapsedMillis < 6000, "bounded backoff must stay small, elapsed=" + elapsedMillis);
        assertEquals(2, streamRequests.size());
        assertEquals("resume", streamRequests.get(1).required("execution_mode").asText());
    }

    @Test
    void drainingProbeExhaustionFailsWithoutReplayingStart() throws Exception {
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenEof);
        checkpointStatus = 503;
        checkpointResponse = "{\"error\":\"服务正在重启，请稍后重试\",\"type\":\"server_draining\",\"retry_after\":0}";
        agent = newAgent(RecoveryPolicy.AUTO, 2);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(10)), () -> "state=" + session.getState());
        assertEquals(SessionState.ERROR, session.getState());
        assertEquals(1, streamRequests.size(), "no start replay during draining");
        assertEquals(2, checkpointCalls.get(), "bounded attempts, not infinite retry");
    }

    // ---- T-B11: freeze closes the stream while a client tool is still executing; the
    //      session must settle DISCONNECTED (not stay TOOL_CALLING, not false DONE). ----

    @Test
    void freezeDuringToolExecutionSettlesDisconnected() throws Exception {
        // Tool dispatch blocks on toolStarted; the stream thread then delivers freeze +
        // checkpoint + close and ends. The event loop exits at the terminal close while the
        // tool is still TOOL_CALLING; the tool's finally block must settle DISCONNECTED via
        // settleAfterStreamClose (not leave TOOL_CALLING, not false DONE).
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch toolRelease = new CountDownLatch(1);
        streamBehaviors.add((exchange, request) -> {
            openSse(exchange);
            sendWorking(exchange);
            sendEvent(exchange, "client_tool", """
                    {"function":{"id":"call-1","name":"slow_tool","arguments":{}},
                     "context":{"session_id":"session-1","run_id":"run-1","message_id":"message-1"}}
                    """);
            assertTrue(toolStarted.await(5, TimeUnit.SECONDS));
            sendEvent(exchange, "message", FREEZE_EVENT_JSON);
            sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
            sendEvent(exchange, "close", "{\"run_finished\":true}");
            exchange.close();
        });
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        agent.getPluginManager().register("slow_tool", call -> {
            toolStarted.countDown();
            try {
                assertTrue(toolRelease.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.success(call.getId(), mapper.createObjectNode().put("ok", true));
        });
        AgentSession session = agent.newSession("session-1").chat("hello");
        // Let the freeze/close events be consumed while the tool is still blocked.
        awaitValue(() -> session.getState() == SessionState.TOOL_CALLING);
        Thread.sleep(300);
        assertEquals(SessionState.TOOL_CALLING, session.getState(),
                "the freeze close must not settle while the tool is still executing");
        toolRelease.countDown();
        awaitValue(() -> session.getState() == SessionState.DISCONNECTED);
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    // ---- T-B10: WS close 1012 "Service restart (server draining)" is a recoverable
    //      disconnect (beginDisconnect), never a non-recoverable terminal failure. The
    //      StreamClient maps the WS close code through CloseCodes.describe; this asserts the
    //      resulting close reason stays on the retryable path. ----

    @Test
    void serviceRestartCloseReasonIsRecoverableNotTerminal() throws Exception {
        String reason = io.taiyiflow.sdk.transport.envelope.CloseCodes.describe(1012) + ": service restart";
        streamBehaviors.add((exchange, request) -> {
            openSse(exchange);
            sendWorking(exchange);
            // Simulate the transport-level close reason the WS client would deliver for 1012.
            // Via SSE we cannot inject a raw WS code; instead assert the classification directly
            // and drive the EOF path which shares beginDisconnect.
            exchange.close();
        });
        agent = newAgent(RecoveryPolicy.MANUAL, 1);
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitRun(session);
        awaitValue(() -> session.getState() == SessionState.DISCONNECTED);

        // The 1012 description must not match any non-recoverable close prefix, and license
        // detection must not fire on it: it routes to beginDisconnect (retryable).
        assertFalse(reason.startsWith("Authentication failed"));
        assertFalse(reason.startsWith("Permission, quota"));
        assertFalse(reason.startsWith("Flow not found"));
        assertFalse(reason.startsWith("Invalid WebSocket"));
        assertFalse(reason.startsWith("First frame timeout"));
        assertNull(io.taiyiflow.sdk.transport.envelope.LicenseExpiredException.fromCloseReason(reason));
        assertFalse(io.taiyiflow.sdk.transport.envelope.CloseCodes.isError(1012));
    }

    // ---- AT-D (N-6, AT-D8): backend freeze-count cap (openai_runtime model_failure_freezes)
    //      surfaces on the stream only as a deterministic error frame after repeated
    //      freeze/resume cycles. The count itself never appears in the protocol; these
    //      tests simulate the stream sequence, never fabricate a count field. ----

    @Test
    void repeatedFreezeResumeCyclesThenErrorFrameSettlesErrorWithoutStartReplay() throws Exception {
        // freeze -> resume -> freeze -> resume -> error frame: each freeze drives exactly
        // one resume (same run_id, execution_mode=resume); the terminal error is ERROR,
        // never a third resume and never a start replay.
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenRunFinishedClose);
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeCheckpointThenRunFinishedClose);
        streamBehaviors.add((exchange, request) -> {
            openSse(exchange);
            sendEvent(exchange, "error",
                    "{\"error\":\"模型连续失败次数已达上限，任务终止\",\"type\":\"model_failure_limit\"}");
            sendEvent(exchange, "close", "{\"run_finished\":true}");
            exchange.close();
        });
        checkpointResponse = """
                [{"id":"checkpoint-n1","session_id":"session-1","run_id":"run-1",
                  "status":"ready","version":2}]
                """;
        agent = newAgent(RecoveryPolicy.AUTO, 5);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(10)), () -> "state=" + session.getState());
        assertEquals(SessionState.ERROR, session.getState(),
                "the cap-exhaustion error frame is a deterministic failure, not another freeze");
        assertEquals(3, streamRequests.size(), "start + exactly two resumes, no third attempt");
        for (int i = 1; i < 3; i++) {
            JsonNode resume = streamRequests.get(i);
            assertEquals("resume", resume.required("execution_mode").asText(), "no start replay");
            assertEquals("run-1", resume.required("run_id").asText());
            assertEquals("", resume.required("input_value").asText());
        }
    }

    @Test
    void freezeObservationsBeforeErrorFrameDoNotMaskDeterministicFailure() throws Exception {
        // Counter-proof: freeze observations preceding a deterministic error must not keep
        // the session on the recovery ladder — ERROR is terminal, the ladder stops (S-12
        // semantics: no further probing or resume after the error frame).
        streamBehaviors.add(AgentSessionNetworkFreezeTest::freezeThenLicenseErrorClose);
        checkpointResponse = """
                [{"id":"checkpoint-n1","session_id":"session-1","run_id":"run-1",
                  "status":"ready","version":2}]
                """;
        agent = newAgent(RecoveryPolicy.AUTO, 5);
        AgentSession session = agent.newSession("session-1").chat("hello");

        assertTrue(session.await(Duration.ofSeconds(5)), () -> "state=" + session.getState());
        assertEquals(SessionState.ERROR, session.getState());
        int requestsAtError = streamRequests.size();
        int probesAtError = checkpointCalls.get();
        Thread.sleep(500);
        assertEquals(requestsAtError, streamRequests.size(),
                "recovery ladder must stop after the deterministic error, no late resume");
        assertEquals(probesAtError, checkpointCalls.get(),
                "no checkpoint probing after the terminal error");
        assertEquals(1, requestsAtError, "the freeze observation must not trigger a resume");
    }

    // ---- fixtures ----

    private static final String FREEZE_EVENT_JSON = """
            {"name":"agent_loop_network_freeze_requested","session_id":"session-1","run_id":"run-1",
             "execution_attempt_id":"attempt-1","run_status":"network_freezing","pause_reason":"network",
             "requires_user_resume":false,"retry_after":1,"checkpoint_id":null,"request_id":null}
            """;

    private static final String NETWORK_CHECKPOINT_JSON = """
            {"name":"agent_loop_checkpoint_created","session_id":"session-1","run_id":"run-1",
             "checkpoint_id":"checkpoint-n1","checkpoint_status":"ready","pause_reason":"network",
             "requires_user_resume":false}
            """;

    private static void freezeCheckpointThenEof(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        exchange.close();
    }

    private static void freezeCheckpointThenRunFinishedClose(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private static void checkpointOnlyThenRunFinishedClose(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private static void checkpointOnlyThenEof(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        exchange.close();
    }

    private static void checkpointBeforeFreezeThenRunFinishedClose(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private static void freezeThenEof(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        exchange.close();
    }

    private static void duplicateFreezeThenRunFinishedClose(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "message", NETWORK_CHECKPOINT_JSON);
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private static void freezeThenUserPauseClose(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "message", """
                {"name":"agent_loop_checkpoint_created","session_id":"session-1","run_id":"run-1",
                 "checkpoint_id":"checkpoint-u1","checkpoint_status":"paused","pause_reason":"user",
                 "requires_user_resume":true}
                """);
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private static void freezeThenLicenseErrorClose(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        sendEvent(exchange, "message", FREEZE_EVENT_JSON);
        sendEvent(exchange, "error",
                "{\"error\":\"产品服务授权已到期，请联系厂商购买授权\",\"type\":\"license_expired\"}");
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private void initialRunAndEof(HttpExchange exchange, JsonNode request) throws Exception {
        openSse(exchange);
        sendWorking(exchange);
        exchange.close();
    }

    private static void complete(HttpExchange exchange) throws IOException {
        openSse(exchange);
        sendEvent(exchange, "close", "{\"run_finished\":true}");
        exchange.close();
    }

    private TaiyiAgent newAgent(RecoveryPolicy policy, int attempts) {
        return TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key")
                .flowId("flow-1")
                .clientId("client-1")
                .deviceId("device-1")
                .streamProtocol(StreamProtocol.SSE)
                .permissionPolicy(io.taiyiflow.sdk.hooks.PermissionPolicy.AUTO)
                .recoveryPolicy(policy)
                .recoveryBackoff(Duration.ofMillis(1), Duration.ofSeconds(2))
                .recoveryMaxAttempts(attempts)
                .build();
    }

    private void handleStream(HttpExchange exchange) throws IOException {
        try {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            streamRequests.add(request);
            StreamBehavior behavior = streamBehaviors.poll();
            if (behavior == null) {
                respond(exchange, 500, "{}");
                return;
            }
            behavior.handle(exchange, request);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            respond(exchange, 500, "{}");
        }
    }

    private void handleControl(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        initialRelease.countDown();
        respond(exchange, 202, """
                {"session_id":"session-1","run_id":"run-1","status":"paused",
                 "request_id":"request-1","checkpoint_id":"checkpoint-u1"}
                """);
    }

    private static void sendWorking(HttpExchange exchange) throws IOException {
        sendEvent(exchange, "message", """
                {"chunk":"working","run_id":"run-1","execution_attempt_id":"attempt-1",
                 "event_id":"event-1"}
                """);
    }

    private static void openSse(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
    }

    private static void sendEvent(HttpExchange exchange, String type, String data) throws IOException {
        String compact = data.lines().map(String::trim).reduce("", (left, right) -> left + right);
        exchange.getResponseBody().write(("event: " + type + "\ndata: " + compact + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    private static void awaitRun(AgentSession session) throws InterruptedException {
        awaitValue(() -> "run-1".equals(session.getRunContext().getRunId())
                && "event-1".equals(session.getRunContext().getAfterEventId()));
    }

    private static void awaitValue(Check check) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!check.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(check.getAsBoolean());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @FunctionalInterface
    private interface StreamBehavior {
        void handle(HttpExchange exchange, JsonNode request) throws Exception;
    }

    @FunctionalInterface
    private interface Check {
        boolean getAsBoolean();
    }
}