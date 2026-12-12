package io.taiyiflow.sdk.core.session;

import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.hooks.StreamHook;
import io.taiyiflow.sdk.transport.envelope.ToolCallStatus;
import io.taiyiflow.sdk.transport.envelope.StreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TS-B state machine: a tool-suspend freeze (pause_reason=tool_suspend, checkpoint waiting)
 * must land the session in WAITING — never DONE — keep in-flight tools alive, and reject chat
 * until the platform drives the resume. Event payloads mirror the backend publishers
 * (checkpoint.py / events.py / process.py) verbatim.
 */
class AgentSessionToolSuspendTest {

    private HttpServer server;
    private ExecutorService serverExecutor;
    private TaiyiAgent agent;
    private final CountDownLatch streamRelease = new CountDownLatch(1);
    private volatile OutputStream activeStreamBody;
    /** Events written after the initial chunk, before the stream ends. */
    private volatile List<String> tailEvents = List.of();
    /** When true the tail ends with a server close event; otherwise transport close only. */
    private volatile boolean serverClose = true;

    private static final String TOOL_SUSPEND_CHECKPOINT =
            "event: message\n"
                    + "data: {\"name\":\"agent_loop_checkpoint_created\",\"session_id\":\"session-1\","
                    + "\"run_id\":\"run-1\",\"flow_id\":\"flow-1\",\"checkpoint_id\":\"cp-1\","
                    + "\"checkpoint_status\":\"waiting\",\"pause_reason\":\"tool_suspend\","
                    + "\"requires_user_resume\":false}\n\n";

    private static final String TOOL_CALL_WAITING =
            "event: message\n"
                    + "data: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\","
                    + "\"execution_attempt_id\":\"attempt-1\",\"tool_call\":{\"call_id\":\"c-1\","
                    + "\"run_id\":\"run-1\",\"session_id\":\"session-1\",\"tool_name\":\"approve_me\","
                    + "\"status\":\"waiting\",\"wait_reason\":\"tool_suspend\","
                    + "\"suspend_metadata\":{\"correlation_id\":\"corr-1\"}}}\n\n";

    private static final String AGENT_LOOP_WAITING =
            "event: message\n"
                    + "data: {\"name\":\"agent_loop_waiting\",\"run_id\":\"run-1\",\"checkpoint_id\":\"cp-1\","
                    + "\"run_status\":\"waiting\",\"waiting_call_ids\":[\"c-1\"],\"uncertain_call_ids\":[]}\n\n";

    private static final String SERVER_CLOSE = "event: close\ndata: {\"run_finished\":true}\n\n";

    private void streamWrite(String sse) {
        OutputStream body = activeStreamBody;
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
                // H1 fail-closed READONLY hides unclassified custom tools; suspend tests
                // execute probe tools, so use AUTO like an executing digital worker.
                .permissionPolicy(io.taiyiflow.sdk.hooks.PermissionPolicy.AUTO)
                .build();
    }

    @AfterEach
    void tearDown() {
        streamRelease.countDown();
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
    void toolSuspendCheckpointLandsWaitingNotDone() throws Exception {
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.WAITING);
        assertTrue(session.await(Duration.ofSeconds(1)));
        assertEquals(SessionState.WAITING, session.getState());
        assertFalse(session.isActive());
        assertEquals("cp-1", session.getRunContext().getCheckpointId());
        assertThrows(IllegalStateException.class, () -> session.chat("still waiting"));
    }

    @Test
    void missedCheckpointEventFallsBackToWaitingOnServerClose() throws Exception {
        // Cross-instance publish failure: only tool_call_status proves the suspension;
        // the checkpoint-created event never arrives. Close must NOT be read as DONE.
        tailEvents = List.of(TOOL_CALL_WAITING, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.WAITING);
        assertTrue(session.await(Duration.ofSeconds(1)));
        assertEquals(SessionState.WAITING, session.getState());
        assertEquals(List.of("c-1"), session.getRunContext().getWaitingCallIds());
    }

    @Test
    void agentLoopWaitingEventLandsWaiting() throws Exception {
        // Resume attempt reached a checkpoint still waiting for external results.
        tailEvents = List.of(AGENT_LOOP_WAITING, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.WAITING);
        assertEquals(SessionState.WAITING, session.getState());
        assertEquals(List.of("c-1"), session.getRunContext().getWaitingCallIds());
    }

    @Test
    void plainServerCloseStillCompletesDone() throws Exception {
        // Zero-regression: no suspension observed, normal close is DONE as before.
        tailEvents = List.of(SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.DONE);
        assertEquals(SessionState.DONE, session.getState());
    }

    @Test
    void resolvedSuspensionBeforeCloseCompletesDone() throws Exception {
        // waiting then success: the outstanding set is empty again, close is a normal finish.
        String resolved = "event: message\n"
                + "data: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\",\"tool_call\":"
                + "{\"call_id\":\"c-1\",\"status\":\"success\"}}\n\n";
        tailEvents = List.of(TOOL_CALL_WAITING, resolved, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.DONE);
        assertEquals(SessionState.DONE, session.getState());
    }

    private static final String TOOL_SUSPEND_CHECKPOINT_READY_DATA =
            "{\"name\":\"agent_loop_checkpoint_created\",\"session_id\":\"session-1\","
                    + "\"run_id\":\"run-1\",\"flow_id\":\"flow-1\",\"checkpoint_id\":\"cp-1\","
                    + "\"checkpoint_version\":2,\"checkpoint_status\":\"ready\","
                    + "\"pause_reason\":\"tool_suspend\",\"requires_user_resume\":false,"
                    + "\"waiting_call_ids\":[],\"uncertain_call_ids\":[]}";

    private static final String TOOL_CALL_RESOLVED =
            "event: message\n"
                    + "data: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\",\"tool_call\":"
                    + "{\"call_id\":\"c-1\",\"status\":\"success\"}}\n\n";

    @Test
    void lostResolvingStatusAfterWaitingCheckpointStillLandsWaiting() throws Exception {
        // D-AT-RESUME-RACE-2: the waiting tool_suspend checkpoint was observed, the backfill
        // resolved the call server-side, but the resolving tool_call_status never reached this
        // stream (best-effort origin bridge eviction). The close must NOT read DONE: the
        // checkpoint is ready and the platform resume notification needs an adoptable session.
        tailEvents = List.of(TOOL_CALL_WAITING, TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        // The waiting checkpoint event itself finalizes WAITING before the close arrives;
        // the close early-returns for frozen states. Assert the durable WAITING outcome.
        awaitState(session, SessionState.WAITING);
        assertEquals(SessionState.WAITING, session.getState());
    }

    @Test
    void waitingCheckpointThenResolvedIdsWithoutReadyEventLandsWaitingOnClose() throws Exception {
        // D-AT-RESUME-RACE-2 core repro: waiting checkpoint observed (ids seeded), then the
        // resolving tool_call_status DOES arrive (ids cleared) but no ready checkpoint event
        // follows on this stream — the run is NOT finished (the model has not continued).
        // Previously the empty id set made the close read DONE and the deferred resume
        // notification was acked ignored_stale, stranding the ready checkpoint forever.
        // The waiting freeze closes the stream on the spot, so the resolving statuses reach
        // this session only through a resumed/attached stream; deliver them the way
        // handleStreamEvent does instead of racing the freeze against the stream reader.
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.WAITING);
        assertEquals(SessionState.WAITING, session.getState());
        assertTrue(session.getRunContext().hasSeenToolSuspendCheckpoint());

        session.getRunContext().update(dataEvent(TOOL_CALL_WAITING));
        assertTrue(session.getRunContext().hasOutstandingSuspensions(),
                "waiting tool_call_status must seed the suspension id set");

        session.getRunContext().update(dataEvent(TOOL_CALL_RESOLVED));
        assertFalse(session.getRunContext().hasOutstandingSuspensions());
        assertTrue(session.getRunContext().hasSeenToolSuspendCheckpoint(),
                "no ready checkpoint observed: the seen-waiting flag must survive the resolved ids");
        // Frozen states are durable: only the resumed run's own close reads DONE.
        assertEquals(SessionState.WAITING, session.getState());
    }

    private static StreamEvent dataEvent(String sse) throws Exception {
        String data = sse.lines().filter(line -> line.startsWith("data: ")).findFirst().orElseThrow();
        return new StreamEvent("message", new ObjectMapper().readTree(data.substring("data: ".length())));
    }

    @Test
    void readyCheckpointEventSupersedesSeenFlagAndCloseCompletesDone() throws Exception {
        // Counter-proof to the D-AT-RESUME-RACE-2 repro above: a ready tool_suspend checkpoint
        // observed for the frozen run clears the seen flag AND the id set. The waiting freeze
        // closes the stream on the spot, so a later ready checkpoint reaches this session only
        // through a resumed/attached stream; deliver it the way handleStreamEvent does instead
        // of racing the freeze against the stream reader.
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");

        awaitState(session, SessionState.WAITING);
        assertTrue(session.getRunContext().hasSeenToolSuspendCheckpoint());

        session.getRunContext().update(new StreamEvent("message",
                new ObjectMapper().readTree(TOOL_SUSPEND_CHECKPOINT_READY_DATA)));

        assertFalse(session.getRunContext().hasSeenToolSuspendCheckpoint(),
                "ready checkpoint must clear the seen-waiting flag");
        assertFalse(session.getRunContext().hasOutstandingSuspensions());
        // Frozen states are durable: only the resumed run's own close reads DONE.
        assertEquals(SessionState.WAITING, session.getState());
    }

    @Test
    void bridgedInFlightStatusesDoNotDisturbOriginRun() throws Exception {
        // The backend bridges tool_call_status into the origin stream, so every tool call of
        // this session now reports its in-flight statuses. They are observation only: no
        // assistant text, no outstanding suspension, normal close still lands DONE.
        tailEvents = List.of(toolCallStatus("waiting_result"), toolCallStatus("success"), SERVER_CLOSE);
        List<String> observed = new CopyOnWriteArrayList<>();
        List<String> chunks = new CopyOnWriteArrayList<>();
        AgentSession session = agent.newSession("session-1")
                .onStream(new StreamHook() {
                    @Override
                    public void onToolCallStatus(String sessionId, ToolCallStatus status) {
                        observed.add(status.getStatus());
                    }

                    @Override
                    public void onChunk(String sessionId, String text) {
                        chunks.add(text);
                    }
                })
                .chat("hello");

        awaitState(session, SessionState.DONE);
        assertEquals(SessionState.DONE, session.getState());
        assertEquals(List.of("waiting_result", "success"), observed);
        assertEquals(List.of("working"), chunks);
        assertFalse(session.getRunContext().hasOutstandingSuspensions());
    }

    private static String toolCallStatus(String status) {
        return "event: message\n"
                + "data: {\"name\":\"tool_call_status\",\"run_id\":\"run-1\","
                + "\"execution_attempt_id\":\"attempt-1\",\"tool_call\":{\"call_id\":\"c-1\","
                + "\"run_id\":\"run-1\",\"session_id\":\"session-1\",\"tool_name\":\"local_tool\","
                + "\"status\":\"" + status + "\"}}\n\n";
    }

    @Test
    void toolCallStatusHookObservesSuspension() throws Exception {
        tailEvents = List.of(TOOL_CALL_WAITING, TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        List<ToolCallStatus> observed = new CopyOnWriteArrayList<>();
        AgentSession session = agent.newSession("session-1")
                .onStream(new StreamHook() {
                    @Override
                    public void onToolCallStatus(String sessionId, ToolCallStatus status) {
                        observed.add(status);
                    }
                })
                .chat("hello");

        awaitState(session, SessionState.WAITING);
        assertEquals(1, observed.size());
        ToolCallStatus status = observed.get(0);
        assertEquals("c-1", status.getCallId());
        assertTrue(status.isSuspended());
        assertEquals("corr-1", status.getSuspendMetadata().get("correlation_id").asText());
    }

    @Test
    void waitingSessionStillOccupiesConcurrencySlot() throws Exception {
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        TaiyiAgent limited = TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("key")
                .flowId("flow-1")
                .streamProtocol(StreamProtocol.SSE)
                .maxSessionConcurrency(1)
                .build();
        try {
            AgentSession session = limited.newSession("session-1").chat("hello");
            awaitState(session, SessionState.WAITING);

            AgentSession other = limited.newSession("session-2");
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> other.chat("second"));
            assertTrue(error.getMessage().contains("Maximum concurrent executing sessions reached: 1"));
        } finally {
            limited.shutdown();
        }
    }

    @Test
    void lateStreamErrorAfterWaitingIsIgnored() throws Exception {
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        AtomicReference<Throwable> hookError = new AtomicReference<>();
        AgentSession session = agent.newSession("session-1")
                .onStream(new StreamHook() {
                    @Override
                    public void onError(String sessionId, Throwable error) {
                        hookError.set(error);
                    }
                })
                .chat("hello");
        awaitState(session, SessionState.WAITING);

        // Transport-level error after the durable freeze must not flip WAITING to ERROR.
        streamWrite("event: error\ndata: {\"error\":\"late noise\"}\n\n");
        Thread.sleep(200);
        assertEquals(SessionState.WAITING, session.getState());
    }

    @Test
    void cancelIsAllowedWhileWaiting() throws Exception {
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);
        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitState(session, SessionState.WAITING);

        var result = session.cancel();
        assertEquals("cancel_requested", result.getStatus());
        assertEquals(SessionState.CANCELLED, session.getState());
    }

    @Test
    void inFlightToolSurvivesFreezeAndLateResultIsReported() throws Exception {
        // TS-B: the freeze must NOT cancel other in-flight tools; the late result stays
        // reportable and the session settles back to WAITING (never DONE/STREAMING).
        // Dispatch is synchronous on the event loop, so the freeze events queued behind the
        // tool are processed right after it returns — the result is reported before the freeze
        // and the durable WAITING state must survive the tool-finished state transition.
        CountDownLatch toolStarted = new CountDownLatch(1);
        AtomicReference<com.fasterxml.jackson.databind.JsonNode> reported = new AtomicReference<>();
        server.createContext("/api/v1/agents/client/call/result", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            reported.set(new com.fasterxml.jackson.databind.ObjectMapper().readTree(body));
            byte[] ok = "{\"code\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        agent.getPluginManager().register("slow_tool", call -> {
            toolStarted.countDown();
            return io.taiyiflow.sdk.transport.envelope.ToolResult.success(call.getId(),
                    new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("done", true));
        });
        String clientTool = "event: client_tool\n"
                + "data: {\"function\":{\"id\":\"call-2\",\"name\":\"slow_tool\",\"arguments\":{}},"
                + "\"context\":{\"session_id\":\"session-1\",\"run_id\":\"run-1\",\"message_id\":\"m-1\"}}\n\n";
        tailEvents = List.of(clientTool, TOOL_CALL_WAITING, TOOL_SUSPEND_CHECKPOINT, SERVER_CLOSE);

        AgentSession session = agent.newSession("session-1").chat("hello");
        assertTrue(toolStarted.await(5, TimeUnit.SECONDS));
        awaitState(session, SessionState.WAITING);

        assertNotNull(reported.get(), "in-flight tool result must be reported");
        assertEquals("call-2", reported.get().get("call_id").asText());
        // The freeze keeps unfinished calls alive: call-2 was never marked cancelled.
        assertFalse(((AgentSessionImpl) session).getRunContext().getWaitingCallIds().contains("call-2"));
        Thread.sleep(200);
        assertEquals(SessionState.WAITING, session.getState());
    }

    @Test
    void toolArrivingAfterFreezeStillExecutesAndKeepsWaiting() throws Exception {
        // A tool event delivered after the freeze but BEFORE the terminal close (server keeps
        // unfinished calls alive) must execute, report, and leave the durable WAITING state
        // untouched. Events after the server close are not consumed: the backend closes the
        // stream right after the freeze, so nothing legitimately arrives past it.
        AtomicReference<com.fasterxml.jackson.databind.JsonNode> reported = new AtomicReference<>();
        server.createContext("/api/v1/agents/client/call/result", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            reported.set(new com.fasterxml.jackson.databind.ObjectMapper().readTree(body));
            byte[] ok = "{\"code\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        agent.getPluginManager().register("late_tool", call ->
                io.taiyiflow.sdk.transport.envelope.ToolResult.success(call.getId(),
                        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("ok", true)));
        String clientTool = "event: client_tool\n"
                + "data: {\"function\":{\"id\":\"call-3\",\"name\":\"late_tool\",\"arguments\":{}},"
                + "\"context\":{\"session_id\":\"session-1\",\"run_id\":\"run-1\",\"message_id\":\"m-1\"}}\n\n";
        tailEvents = List.of(TOOL_SUSPEND_CHECKPOINT, clientTool, SERVER_CLOSE);

        AgentSession session = agent.newSession("session-1").chat("hello");
        awaitState(session, SessionState.WAITING);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reported.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertNotNull(reported.get(), "tool arriving after the freeze must still execute and report");
        assertEquals("call-3", reported.get().get("call_id").asText());
        Thread.sleep(200);
        assertEquals(SessionState.WAITING, session.getState());
    }

    private void handleStream(HttpExchange exchange) throws IOException {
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
            // Give the client a moment to consume the first chunk, then emit the tail.
            Thread.sleep(150);
            for (String event : tailEvents) {
                streamWrite(event);
            }
            if (!serverClose) {
                streamRelease.await(5, TimeUnit.SECONDS);
            }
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
        if (path.endsWith("/cancel")) {
            byte[] bytes = ("{\"session_id\":\"session-1\",\"run_id\":\"run-1\","
                    + "\"status\":\"cancel_requested\",\"request_id\":\"request-2\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        } else {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        }
    }

    private static void awaitState(AgentSession session, SessionState expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (session.getState() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, session.getState());
    }
}