package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.core.report.ReportOutbox;
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.core.subtask.SubtaskCapabilitySnapshot;
import io.taiyiflow.sdk.hooks.StreamHook;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.ResumableCheckpoint;
import io.taiyiflow.sdk.transport.envelope.StreamEvent;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

public final class AgentSessionTaskHandler implements WorkerTaskHandler, AutoCloseable {
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentSessionTaskHandler.class);

    private final Function<String, TaiyiAgent> agentFactory;
    // Default-flow fallback: only fills a MISSING payload flow_id. An explicit payload flow
    // always wins (platform dispatch stays authoritative); null keeps the fail-fast behavior.
    private volatile String defaultFlowId;
    // PN-C: the flow this worker is bound to (builder flowId; null = server-default form).
    // A todo whose payload flow_id differs is refused instead of silently switching flows.
    private volatile String boundFlowId;
    private volatile SubtaskMcpResolver mcpResolver = (flowId, names) -> mapper.createObjectNode();
    private final Map<String, TaiyiAgent> agents = new ConcurrentHashMap<>();
    private final Map<String, SessionExecution> sessions = new ConcurrentHashMap<>();
    // Per-key gate so concurrent resume notifications for one session can't race the
    // check-then-put below into two SessionExecution objects (double resume / orphaned entry).
    private final Map<String, Object> resumeGates = new ConcurrentHashMap<>();
    private final AtomicBoolean recoveryInFlight = new AtomicBoolean();
    private volatile BiConsumer<CollaborationPlugin.TaskDispatch, TaskControl> controlRegistered =
            (task, control) -> { };
    private volatile BiConsumer<CollaborationPlugin.TaskDispatch, TaskControl> controlUnregistered =
            (task, control) -> { };
    // Local-only observation of tool_suspend freezes (TS-D / decision D4): no platform
    // progress is reported; hook exceptions must never break task execution.
    private volatile BiConsumer<String, List<String>> taskWaiting = (taskId, waitingCallIds) -> { };
    // Terminal completion of an adopted (restart-reconciled) task: the original execute()
    // unwound during the previous instance's local detach, so only this path can report the
    // final outcome after the platform resume drives the adopted session to DONE/ERROR.
    private volatile BiConsumer<CollaborationPlugin.TaskDispatch, Object> adoptedTaskSuccess =
            (task, result) -> { };
    private volatile BiConsumer<CollaborationPlugin.TaskDispatch, String> adoptedTaskFailure =
            (task, error) -> { };

    public AgentSessionTaskHandler(Function<String, TaiyiAgent> agentFactory) {
        this.agentFactory = agentFactory;
    }

    void onControl(BiConsumer<CollaborationPlugin.TaskDispatch, TaskControl> registered,
                   BiConsumer<CollaborationPlugin.TaskDispatch, TaskControl> unregistered) {
        this.controlRegistered = registered;
        this.controlUnregistered = unregistered;
    }

    void subtaskMcpResolver(SubtaskMcpResolver value) {
        this.mcpResolver = value == null ? (flowId, names) -> mapper.createObjectNode() : value;
    }

    /**
     * Default-flow fallback for dispatches whose payload carries no flow_id. The factory
     * receives null and resolves the server default flow ({@code /config default_flow_id},
     * same semantics as {@code TaiyiAgent.Builder} without an explicit flowId). An explicit
     * payload flow_id always wins; this never rewrites a platform-assigned flow.
     */
    void defaultFlowId(String value) {
        this.defaultFlowId = value == null || value.isBlank() ? null : value;
    }

    /**
     * PN-C: the worker's bound flow (DigitalWorker builder flowId). When set, a todo whose
     * payload flow_id differs is refused with an explicit failure — the platform resolved
     * that flow for the target principal, and silently switching flows is out of scope.
     * Null (server-default binding) keeps the payload-authoritative behavior.
     */
    void boundFlowId(String value) {
        this.boundFlowId = value == null || value.isBlank() ? null : value;
    }

    void onTaskWaiting(BiConsumer<String, List<String>> observer) {
        this.taskWaiting = observer == null ? (taskId, waitingCallIds) -> { } : observer;
    }

    void onAdoptedTaskOutcome(BiConsumer<CollaborationPlugin.TaskDispatch, Object> success,
                              BiConsumer<CollaborationPlugin.TaskDispatch, String> failure) {
        this.adoptedTaskSuccess = success == null ? (task, result) -> { } : success;
        this.adoptedTaskFailure = failure == null ? (task, error) -> { } : failure;
    }

    @Override
    public Object execute(CollaborationPlugin.TaskDispatch task, TaskProgress progress) throws Exception {
        // PN-C: refuse a cross-flow todo BEFORE any agent/session is created. The platform
        // resolved the todo's flow_id for the target principal's bound flow; a mismatch with
        // this worker's binding fails explicitly instead of silently switching flows.
        String bound = boundFlowId;
        if ("todo".equals(task.taskKind) && bound != null
                && task.flowId != null && !task.flowId.isBlank() && !bound.equals(task.flowId)) {
            throw new IllegalArgumentException("todo task flow_id " + task.flowId
                    + " does not match the worker's bound flow " + bound
                    + "; cross-flow todo execution is not supported");
        }
        if (task.flowId == null || task.flowId.isBlank()) {
            // Default-flow fallback: fill only a MISSING payload flow_id. The resolved value
            // is written back so session keys, checkpoints and platform reports all carry the
            // same flow identity. Without a configured fallback the fail-fast behavior stays.
            String fallback = defaultFlowId;
            if (fallback == null) {
                throw new IllegalArgumentException(
                        "Agent session task requires flowId (payload flow_id is missing and no default flow is configured)");
            }
            task.flowId = fallback;
            log.info("Task {} has no payload flow_id; falling back to default flow {}", task.taskId, fallback);
        }
        if (task.inputValue == null || task.inputValue.isBlank()) {
            throw new IllegalArgumentException("Agent session task requires inputValue");
        }
        TaiyiAgent agent = agents.computeIfAbsent(task.flowId, agentFactory);
        if (task.sessionId == null || task.sessionId.isBlank()) {
            return new SessionExecution(agent, null).run(task);
        }
        String key = task.flowId + "\0" + task.sessionId;
        SessionExecution execution = sessions.computeIfAbsent(
                key, ignored -> new SessionExecution(agent, task.sessionId));
        return execution.run(task);
    }

    /**
     * PN-C: todo tasks carry prompt/request_mode/flow_id (backend dispatch_todo_task).
     * The prompt already landed in inputValue via taskFromPayload; request_mode must be
     * forwarded explicitly — chat(String) would drop it and fall back to RequestDefaults.
     * A missing request_mode stays null so agent-level defaults apply (backend always
     * sends one, defaulting to "agent"); an invalid value fails fast before any stream.
     */
    private ChatRequest todoChatRequest(CollaborationPlugin.TaskDispatch task) {
        ChatRequest request = new ChatRequest();
        request.setInputValue(task.inputValue);
        if (task.requestMode != null && !task.requestMode.isBlank()) {
            if (!Set.of("ask", "plan", "agent").contains(task.requestMode)) {
                throw new IllegalArgumentException("todo task requires a valid request_mode, got: "
                        + task.requestMode);
            }
            request.setRequestType(task.requestMode);
        }
        return request;
    }

    private ChatRequest chatRequest(CollaborationPlugin.TaskDispatch task) throws Exception {
        if (!Set.of("ask", "plan", "agent").contains(task.requestMode)) {
            throw new IllegalArgumentException("dialogue_subtask requires a valid request_mode");
        }
        if (task.childRunId == null || task.childRunId.isBlank()
                || task.sessionId == null || task.sessionId.isBlank()
                || task.sourceRunId == null || task.sourceRunId.isBlank()) {
            throw new IllegalArgumentException("dialogue_subtask requires child and parent run correlation");
        }
        JsonNode command = task.payload.path("command_payload").isObject()
                ? task.payload.path("command_payload") : task.payload.path("command");
        JsonNode availableTools = command.get("available_tools");
        SubtaskCapabilitySnapshot snapshot = SubtaskCapabilitySnapshot.fromFeatures(
                command.get("features"), availableTools == null ? mapper.createArrayNode() : availableTools);
        ChatRequest request = new ChatRequest();
        request.setInputValue(task.inputValue);
        request.setRequestType(task.requestMode);
        request.setRunId(task.childRunId);
        request.setParentId(task.sourceRunId);
        snapshot.apply(request);
        Set<String> allowedServers = Set.copyOf(snapshot.getMcpServerNames());
        ObjectNode resolved = mcpResolver.resolve(task.flowId, allowedServers);
        ObjectNode filtered = mapper.createObjectNode();
        if (resolved != null) {
            resolved.fields().forEachRemaining(entry -> {
                if (allowedServers.contains(entry.getKey())) {
                    filtered.set(entry.getKey(), entry.getValue() == null ? null : entry.getValue().deepCopy());
                }
            });
        }
        request.setClientMcpServers(filtered);
        return request;
    }

    void flushResumeReports(ReportOutbox outbox) {
        outbox.list(ReportOutbox.Type.CHECKPOINT_TOOL_RESULTS).stream()
                .filter(ReportOutbox.Entry::isDue)
                .map(ReportOutbox.Entry::getFlowId)
                .distinct()
                .forEach(flowId -> agents.computeIfAbsent(flowId, agentFactory).flushResumeReports());
    }

    /**
     * Reconnect recovery round (Electron agent-loop-recovery): single-flight, callers flush
     * callback compensation first, then every disconnected session resumes in parallel on its
     * own virtual thread. Like platform-driven resume notifications this is an explicit external
     * trigger, so it also applies under MANUAL recovery policy. A session-level failure leaves
     * that session pending for the next round and never aborts the whole round.
     */
    void recoverDisconnectedSessions() {
        if (!recoveryInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            for (SessionExecution execution : sessions.values()) {
                try {
                    if (execution.session.getState() == SessionState.DISCONNECTED) {
                        execution.session.resume();
                    }
                } catch (Exception exception) {
                    log.warn("Recovery stays pending for session {}: {}",
                            execution.session.getSessionId(), exception.getMessage());
                }
            }
        } finally {
            recoveryInFlight.set(false);
        }
    }

    long countSessionsInState(SessionState state) {
        return sessions.values().stream()
                .filter(execution -> execution.session.getState() == state)
                .count();
    }

    /**
     * Restart reconciliation for RUNNING task snapshots (TS-D item 3): after a worker restart
     * the local registry is empty, so a platform-RUNNING task lands as REPORT_UNKNOWN and is
     * never re-executed. If its session still has waiting suspensions on the platform, adopt a
     * passive WAITING session so the later platform resume notification (checkpoint ready) can
     * drive {@link #resumeAgentLoop} on this instance. Read-only: never replays suspend
     * declarations or backfills, never reports task status.
     */
    void adoptWaitingTask(CollaborationPlugin.TaskDispatch task) {
        if (task.flowId == null || task.flowId.isBlank()
                || task.sessionId == null || task.sessionId.isBlank()) {
            return;
        }
        String key = task.flowId + "\0" + task.sessionId;
        synchronized (resumeGates.computeIfAbsent(key, ignored -> new Object())) {
            if (sessions.containsKey(key)) {
                return;
            }
            try {
                TaiyiAgent agent = agents.computeIfAbsent(task.flowId, agentFactory);
                List<io.taiyiflow.sdk.transport.rest.SuspendedToolCall> waitingCalls =
                        agent.suspendedToolCalls().listWaiting().stream()
                                .filter(call -> task.sessionId.equals(call.sessionId()))
                                .toList();
                if (waitingCalls.isEmpty()) {
                    return;
                }
                String runId = waitingCalls.get(0).runId();
                List<String> callIds = waitingCalls.stream()
                        .filter(call -> runId.equals(call.runId()))
                        .map(io.taiyiflow.sdk.transport.rest.SuspendedToolCall::callId)
                        .toList();
                SessionExecution execution = new SessionExecution(agent, task.sessionId);
                // Only the run identity is adopted locally. Seeding waitingCallIds from this
                // stale snapshot would trip the missed-event freeze fallback on the resumed
                // stream's close; the platform resume notification already proves readiness.
                execution.session.attachWaiting(runId, List.of());
                sessions.put(key, execution);
                notifyTaskWaiting(task.taskId, callIds);
                execution.watchAdoptedOutcome(task);
                log.info("Adopted waiting session {} for RUNNING task {} after restart",
                        task.sessionId, task.taskId);
            } catch (Exception exception) {
                // Reconciliation is best-effort: a failed probe leaves the task untouched
                // (REPORT_UNKNOWN) for the next round; never replay work on unknown state.
                log.warn("Waiting-task reconciliation stays pending for task {}: {}",
                        task.taskId, exception.getMessage());
            }
        }
    }

    private void notifyTaskWaiting(String taskId, List<String> waitingCallIds) {
        try {
            taskWaiting.accept(taskId, waitingCallIds);
        } catch (Exception exception) {
            // Observer failures must never break task execution (same policy as WorkerHook).
            log.warn("Task waiting observer failed", exception);
        }
    }

    /**
     * Platform-driven checkpoint resume (agent_loop.resume.v1). The ack consumer receives
     * Electron-compatible results; unacknowledged failures let the platform re-deliver.
     */
    void resumeAgentLoop(CollaborationPlugin.ResumeRequest request, Consumer<String> ack) throws Exception {
        TaiyiAgent agent = agents.computeIfAbsent(request.flowId, agentFactory);
        String key = request.flowId + "\0" + request.sessionId;
        synchronized (resumeGates.computeIfAbsent(key, ignored -> new Object())) {
            SessionExecution existing = sessions.get(key);
            if (existing != null && existing.isExecuting() && !existing.isWaitingForResults()) {
                // WAITING（tool_suspend 冻结）虽属执行中，但平台 resume 通知正是它的唤醒源：
                // 检查点 ready 后必须走下方 resumeCheckpoint 恢复，而不是回 already_running。
                ack.accept("already_running");
                return;
            }
            List<ResumableCheckpoint> checkpoints =
                    agent.executionControl().listResumable(request.flowId, request.sessionId);
            ResumableCheckpoint match = checkpoints.stream()
                    .filter(candidate -> request.checkpointId.equals(candidate.getId())
                            && candidate.getVersion() == request.checkpointVersion)
                    .findFirst().orElse(null);
            if (match == null) {
                ack.accept("ignored_stale");
                return;
            }
            if (existing != null && (existing.canAdoptCheckpoint() || existing.isWaitingForResults())) {
                String currentRunId = existing.session.getRunContext().getRunId();
                if (currentRunId != null && !currentRunId.equals(match.getRunId())) {
                    ack.accept("ignored_stale");
                    return;
                }
                existing.resumeCheckpoint(match, ack);
                return;
            }
            if (existing != null) {
                sessions.remove(key, existing);
            }
            // D-GS-RESUME-REG: the handler map entry may have been evicted while the core
            // SessionManager still holds a registration for this session id (e.g. a session
            // whose terminal transition has not detached yet, or a stale registration left by
            // an earlier execution). Blindly calling newSession(sessionId) then throws
            // "Session ID is already registered" on EVERY platform redelivery, stranding the
            // checkpoint forever. Reuse the registered session when it can adopt the
            // checkpoint; otherwise evict the stale registration before creating a fresh one.
            io.taiyiflow.sdk.core.session.AgentSessionImpl registered =
                    agent.getSessionManager().getSession(request.sessionId);
            SessionExecution execution;
            if (registered != null && canAdopt(registered.getState())) {
                String currentRunId = registered.getRunContext().getRunId();
                if (currentRunId != null && !currentRunId.equals(match.getRunId())) {
                    ack.accept("ignored_stale");
                    return;
                }
                // Reuse keeps any live execute() loop on the same session object: it waits
                // through RESUMING and reports the real terminal outcome itself.
                execution = new SessionExecution(registered);
            } else {
                if (registered != null) {
                    agent.getSessionManager().removeSession(request.sessionId);
                }
                execution = new SessionExecution(agent, request.sessionId);
            }
            sessions.put(key, execution);
            execution.resumeCheckpoint(match, ack);
        }
    }

    /** Mirror of core requireCheckpointResumeState: a checkpoint carries the full run identity. */
    private static boolean canAdopt(SessionState state) {
        return state == SessionState.IDLE || state == SessionState.DISCONNECTED
                || state == SessionState.ERROR || state.isFrozen();
    }

    @Override
    public void close() {
        agents.values().forEach(TaiyiAgent::shutdown);
        agents.clear();
        sessions.clear();
        resumeGates.clear();
    }

    private final class SessionExecution {
        private final AgentSession session;
        private final StringBuilder text = new StringBuilder();
        private final AtomicReference<String> protocolError = new AtomicReference<>();
        private final AtomicReference<Throwable> transportError = new AtomicReference<>();
        // One reusable resume-ack hook (registered once below) instead of a new permanent StreamHook
        // per resume, which would accumulate on the session and leak across repeated resumes.
        private final AtomicReference<Consumer<String>> resumeAck = new AtomicReference<>();
        private final AtomicBoolean resumeAccepted = new AtomicBoolean();

        private SessionExecution(TaiyiAgent agent, String sessionId) {
            this(sessionId == null ? agent.newSession() : agent.newSession(sessionId));
        }

        /** Wrap an already-registered core session (D-GS-RESUME-REG reuse path). */
        private SessionExecution(AgentSession session) {
            this.session = session;
            this.session.onStream(new StreamHook() {
                @Override
                public void onChunk(String ignored, String chunk) {
                    text.append(chunk);
                }

                @Override
                public void onEvent(String ignored, StreamEvent event) {
                    if (event.isError()) {
                        protocolError.set(event.getErrorMessage());
                    }
                    Consumer<String> ack = resumeAck.get();
                    // The first stream event proves the backend processed the resume first frame.
                    if (ack != null && resumeAccepted.compareAndSet(false, true)) {
                        ack.accept("accepted");
                    }
                }

                @Override
                public void onError(String ignored, Throwable error) {
                    transportError.set(error);
                }
            });
        }

        private synchronized ObjectNode run(CollaborationPlugin.TaskDispatch task) throws Exception {
            text.setLength(0);
            protocolError.set(null);
            transportError.set(null);
            AtomicBoolean waitingNotified = new AtomicBoolean();
            SessionControl control = new SessionControl(session);
            controlRegistered.accept(task, control);
            try {
                // Registration synchronously replays a pending cancel; re-check before opening the
                // stream so a cancel that arrived during preparation is never lost.
                if (control.cancelRequested) {
                    throw new TaskCancelledException();
                }
                if ("dialogue_subtask".equals(task.taskKind)) {
                    session.chat(chatRequest(task));
                } else if ("todo".equals(task.taskKind)) {
                    session.chat(todoChatRequest(task));
                } else {
                    session.chat(task.inputValue);
                }
                while (true) {
                    if (control.cancelRequested) {
                        // Covers a cancel that slipped between the pre-start check and chat().
                        if (session.isActive()) {
                            try {
                                session.cancel();
                            } catch (IllegalStateException ignored) {
                                // The run reached a non-cancellable state concurrently.
                            }
                        }
                        throw new TaskCancelledException();
                    }
                    try {
                        session.await(java.time.Duration.ofMillis(200));
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw exception;
                    }
                    SessionState state = session.getState();
                    if (state == SessionState.PAUSED || state == SessionState.WAITING) {
                        // WAITING（tool_suspend 冻结）与 PAUSED 同样等待外部唤醒：任务保持 RUNNING，
                        // 不回报 success/failure（G6）。平台在检查点 ready 后经 resume 通知恢复。
                        if (state == SessionState.WAITING && waitingNotified.compareAndSet(false, true)) {
                            notifyTaskWaiting(task.taskId, session.getRunContext().getWaitingCallIds());
                        }
                        control.awaitResume();
                        continue;
                    }
                    waitingNotified.set(false);
                    if (state == SessionState.CANCELLED || state == SessionState.INTERRUPTED) {
                        throw new TaskCancelledException();
                    }
                    if (state == SessionState.DISCONNECTED) {
                        // 断连是传输态而非任务终态：服务端 run 可能仍在执行，立即抛异常会经
                        // completeFailure 把任务误标 failed（终态锁死后续恢复回报）。与
                        // watchAdoptedOutcome 的等待语义对齐：保持 RUNNING，等待恢复轮
                        // （connection.ready → recoverDisconnectedSessions）、平台 resume
                        // 通知或 AUTO 恢复线程推进状态；确定性失败由 failRecovery → ERROR
                        // 表达，仍走下方失败分支回报。
                        control.awaitRecovery();
                        continue;
                    }
                    if (state == SessionState.CONNECTING || state == SessionState.STREAMING
                            || state == SessionState.TOOL_CALLING || state == SessionState.PAUSING
                            || state == SessionState.RESUMING || state == SessionState.RESTARTING) {
                        continue;
                    }
                    String error = protocolError.get();
                    if (error != null) {
                        throw new IllegalStateException("Agent session failed: " + error);
                    }
                    if (state != SessionState.DONE) {
                        throw new IllegalStateException("Agent session ended in state " + state,
                                transportError.get());
                    }
                    ObjectNode result = mapper.createObjectNode();
                    result.put("session_id", session.getSessionId());
                    result.put("run_id", session.getRunContext().getRunId());
                    result.put("text", visibleResultText());
                    return result;
                }
            } finally {
                controlUnregistered.accept(task, control);
            }
        }

        /**
         * Terminal result text with reasoning stripped (CLI splitThinkingContent parity):
         * the backend streams reasoning as &lt;think&gt;...&lt;/think&gt; inside data.chunk,
         * and the raw accumulation must not leak thinking into result_payload.text — the
         * platform's task_result notification quotes that field verbatim. All think blocks
         * (including an unclosed trailing one) are dropped; visible segments are trimmed
         * and joined with blank lines.
         */
        private String visibleResultText() {
            return stripThinking(text.toString());
        }

        private boolean isExecuting() {
            SessionState state = session.getState();
            return state == SessionState.CONNECTING || state == SessionState.STREAMING
                    || state == SessionState.TOOL_CALLING || state == SessionState.PAUSING
                    || state == SessionState.PAUSED || state == SessionState.WAITING
                    || state == SessionState.RESUMING || state == SessionState.RESTARTING
                    // DISCONNECTED 期间 execute() 循环仍在等待恢复（任务 RUNNING）：平台 resume
                    // 通知必须回 already_running，而不是替换 sessions 注册项造成孤儿执行。
                    || state == SessionState.DISCONNECTED;
        }

        private boolean canAdoptCheckpoint() {
            return canAdopt(session.getState());
        }

        /** tool_suspend 冻结：任务仍在执行（RUNNING），等待平台 ready 后的 resume 通知唤醒。 */
        private boolean isWaitingForResults() {
            return session.getState() == SessionState.WAITING;
        }

        private void resumeCheckpoint(ResumableCheckpoint checkpoint, Consumer<String> ack) {
            resumeAccepted.set(false);
            resumeAck.set(ack);
            session.resume(checkpoint);
        }

        /**
         * Adopted-task terminal watch (TS-7c): the original execute() loop unwound during the
         * previous instance's local detach, so after the platform resume drives this adopted
         * session to a terminal state, this watch reports the outcome exactly once. WAITING
         * re-freezes keep watching; DISCONNECTED/ERROR transport states stay pending for the
         * recovery round rather than reporting a false failure.
         */
        private void watchAdoptedOutcome(CollaborationPlugin.TaskDispatch task) {
            Thread.ofVirtual().name("adopted-task-watch-" + task.taskId).start(() -> {
                try {
                    while (true) {
                        session.await(java.time.Duration.ofMillis(500));
                        SessionState state = session.getState();
                        if (state == SessionState.WAITING || state == SessionState.PAUSED
                                || state == SessionState.CONNECTING || state == SessionState.STREAMING
                                || state == SessionState.TOOL_CALLING || state == SessionState.PAUSING
                                || state == SessionState.RESUMING || state == SessionState.RESTARTING
                                || state == SessionState.DISCONNECTED) {
                            continue;
                        }
                        if (state == SessionState.CANCELLED || state == SessionState.INTERRUPTED) {
                            // Platform-side cancel already reconciles the task; nothing to report.
                            return;
                        }
                        String error = protocolError.get();
                        if (state == SessionState.DONE && error == null) {
                            ObjectNode result = mapper.createObjectNode();
                            result.put("session_id", session.getSessionId());
                            result.put("run_id", session.getRunContext().getRunId());
                            result.put("text", visibleResultText());
                            adoptedTaskSuccess.accept(task, result);
                        } else {
                            adoptedTaskFailure.accept(task, error != null ? error
                                    : "Adopted session ended in state " + state);
                        }
                        return;
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                } catch (Exception exception) {
                    log.warn("Adopted-task outcome watch failed for task {}: {}",
                            task.taskId, exception.getMessage());
                }
            });
        }
    }

    /** Mirror of CLI splitThinkingContent: keep only non-think text segments. Package-private for tests. */
    static String stripThinking(String content) {
        final String openTag = "<think>";
        final String closeTag = "</think>";
        StringBuilder visible = new StringBuilder();
        int cursor = 0;
        while (cursor < content.length()) {
            int open = content.indexOf(openTag, cursor);
            if (open < 0) {
                appendSegment(visible, content.substring(cursor));
                break;
            }
            appendSegment(visible, content.substring(cursor, open));
            int afterOpen = open + openTag.length();
            int close = content.indexOf(closeTag, afterOpen);
            if (close < 0) {
                // Unclosed think block (interrupted run): everything after the tag is reasoning.
                break;
            }
            cursor = close + closeTag.length();
        }
        return visible.toString();
    }

    private static void appendSegment(StringBuilder visible, String segment) {
        String trimmed = segment.strip();
        if (trimmed.isEmpty()) {
            return;
        }
        if (visible.length() > 0) {
            visible.append("\n\n");
        }
        visible.append(trimmed);
    }

    private static final class SessionControl implements TaskControl {
        private final AgentSession session;
        private final Object monitor = new Object();
        private volatile boolean valid = true;
        private volatile boolean cancelRequested;
        private volatile boolean detached;

        private SessionControl(AgentSession session) {
            this.session = session;
        }

        @Override
        public void pause() throws Exception {
            if (valid) {
                session.pause();
            }
        }

        @Override
        public void resume() throws Exception {
            if (valid) {
                session.resume();
                synchronized (monitor) {
                    monitor.notifyAll();
                }
            }
        }

        @Override
        public void cancel() throws Exception {
            if (valid) {
                cancelRequested = true;
                // Before chat() there is no run to cancel remotely; the flag alone stops the start.
                // Frozen runs (PAUSED/WAITING) are not "active" but are cancellable: the server
                // marks their unfinished calls cancelled at the cancel checkpoint.
                SessionState current = session.getState();
                if (session.isActive() || current.isFrozen()) {
                    session.cancel();
                }
                synchronized (monitor) {
                    monitor.notifyAll();
                }
            }
        }

        /**
         * Local-only shutdown detach (constraint 8): release the local slot without touching
         * the platform run. interrupt() is a no-op on frozen states, so WAITING/PAUSED runs
         * stay frozen server-side for restart re-adoption; active runs are interrupted locally
         * only (no server cancel), letting attach/resume recover them after restart.
         */
        @Override
        public void detach() {
            detached = true;
            session.interrupt();
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }

        private void awaitResume() throws InterruptedException {
            synchronized (monitor) {
                while (valid && !detached && (session.getState() == SessionState.PAUSED
                        || session.getState() == SessionState.WAITING)) {
                    // WAITING 由平台 resume 通知唤醒（resumeAgentLoop → session.resume(checkpoint)
                    // 使状态离开 WAITING）；轮询兜底覆盖不经 monitor 通知的状态迁移。
                    monitor.wait(200);
                }
            }
            if (detached) {
                // Unwind the run loop; TaskExecutor.detachAll marks the execution
                // REPORT_UNKNOWN so no terminal status is reported to the platform.
                throw new TaskDetachedException();
            }
        }

        /**
         * DISCONNECTED is a transport state, not a task outcome: the server run may still be
         * executing. Wait for a recovery driver (connection.ready recovery round, platform
         * resume notification, or the AUTO recovery thread) to move the state forward, keeping
         * the cancel/detach/invalidate exits live. Only deterministic failures (failRecovery →
         * ERROR) leave this wait towards the failure branch; the run loop never reports a
         * false failure on the disconnect itself.
         */
        private void awaitRecovery() throws InterruptedException {
            synchronized (monitor) {
                while (valid && !detached && !cancelRequested
                        && session.getState() == SessionState.DISCONNECTED) {
                    // 恢复不经 monitor 通知（recoverDisconnectedSessions / AUTO recover 直接
                    // 驱动 session 状态机），轮询兜底观察状态迁移。
                    monitor.wait(200);
                }
            }
            if (detached) {
                throw new TaskDetachedException();
            }
        }

        @Override
        public void invalidate() {
            valid = false;
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }
    }
}
