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
    // Caller-identity attribution: lazy session-principal read (DigitalWorker wiring) and a
    // read-only same-owner probe over the whole dispatch. Defaults keep the legacy
    // no-injection behavior: an unknown session principal and a probe that always answers
    // "unknown" never forward an actor.
    private volatile java.util.function.Supplier<String> sessionPrincipalIdSupplier = () -> null;
    private volatile Function<CollaborationPlugin.TaskDispatch, Boolean> sameOwnerProbe = task -> null;
    // D10: sessions of one source user share a workspace; the owner never contains a raw
    // account literal, so directory names do not disclose who the user is.
    private volatile Function<CollaborationPlugin.TaskDispatch, String> sessionOwner =
            AgentSessionTaskHandler::sessionWorkspaceOwner;
    // Bindings outlive the agent's memory when a state directory is configured; the default
    // store keeps them in memory only.
    private volatile SessionOwnerStore sessionOwnerStore = new SessionOwnerStore(null);
    private volatile SubtaskMcpResolver mcpResolver = (flowId, names) -> mapper.createObjectNode();
    // S-9: schedule command-mode executor. Default rejects (a command task fails explicitly
    // instead of being silently sent to the model). DigitalWorker injects a ShellPlugin-backed
    // executor only when builtin tools + workspace/whitelist are configured (decision D3).
    private volatile ScheduleCommandExecutor scheduleCommandExecutor = command -> {
        throw new IllegalStateException(
                "schedule command-mode execution is not configured; enable builtin shell tools "
                        + "with a workspace and command whitelist on the worker");
    };
    private final Map<String, TaiyiAgent> agents = new ConcurrentHashMap<>();
    private final Map<String, SessionExecution> sessions = new ConcurrentHashMap<>();
    // Per-key gate so concurrent resume notifications for one session can't race the
    // check-then-put below into two SessionExecution objects (double resume / orphaned entry).
    private final Map<String, Object> resumeGates = new ConcurrentHashMap<>();
    // S-12: test seam — scales the ladder delays (production = 1). Tests inject a small
    // scale so the full 10-round ladder runs in milliseconds instead of ~2 minutes.
    private volatile double recoveryDelayScale = 1.0;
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
    // D6/D9: per-flow task file delivery and platform MCP connector owned by DigitalWorker.
    private volatile Function<String, FileDelivery> fileDeliveryFor = flowId -> null;
    private volatile Function<String, PlatformMcpConnector> platformMcpFor = flowId -> null;

    public AgentSessionTaskHandler(Function<String, TaiyiAgent> agentFactory) {
        this.agentFactory = agentFactory;
    }

    void platformTools(Function<String, FileDelivery> delivery, Function<String, PlatformMcpConnector> mcp) {
        this.fileDeliveryFor = delivery == null ? flowId -> null : delivery;
        this.platformMcpFor = mcp == null ? flowId -> null : mcp;
    }

    void onControl(BiConsumer<CollaborationPlugin.TaskDispatch, TaskControl> registered,
                   BiConsumer<CollaborationPlugin.TaskDispatch, TaskControl> unregistered) {
        this.controlRegistered = registered;
        this.controlUnregistered = unregistered;
    }

    void subtaskMcpResolver(SubtaskMcpResolver value) {
        this.mcpResolver = value == null ? (flowId, names) -> mapper.createObjectNode() : value;
    }

    /** S-12 test seam: scale factor for ladder delays; values &lt;= 0 restore real-time delays. */
    void recoveryDelayScale(double value) {
        this.recoveryDelayScale = value > 0 ? value : 1.0;
    }

    /**
     * S-9: wires the schedule command-mode executor. A null value restores the default rejecting
     * executor (command tasks fail explicitly rather than reaching the model).
     */
    void scheduleCommandExecutor(ScheduleCommandExecutor value) {
        this.scheduleCommandExecutor = value == null ? command -> {
            throw new IllegalStateException(
                    "schedule command-mode execution is not configured; enable builtin shell tools "
                            + "with a workspace and command whitelist on the worker");
        } : value;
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

    /**
     * Caller-identity wiring: lazy read of this worker's session principal (the same value
     * injected as principal_id on chat requests). Null restores the unknown-principal default.
     */
    void sessionPrincipalIdSupplier(java.util.function.Supplier<String> value) {
        this.sessionPrincipalIdSupplier = value == null ? () -> null : value;
    }

    /**
     * Read-only same-owner probe for actor_principal_id forwarding: TRUE = the dispatching
     * principal is owned by this worker's account (forward), FALSE = foreign account (never
     * forward), null = unknown (probe failed / not configured — never forward, never block
     * execution). Receives the whole dispatch so ownership can be anchored on the task's
     * own platform record. The probe must not perform any write; the platform stays
     * authoritative for admission.
     */
    void sameOwnerProbe(Function<CollaborationPlugin.TaskDispatch, Boolean> value) {
        this.sameOwnerProbe = value == null ? task -> null : value;
    }

    /** Overrides how a task's workspace owner is derived; null restores the default. */
    void sessionOwner(Function<CollaborationPlugin.TaskDispatch, String> value) {
        this.sessionOwner = value == null ? AgentSessionTaskHandler::sessionWorkspaceOwner : value;
    }

    void sessionOwnerStore(SessionOwnerStore value) {
        this.sessionOwnerStore = value == null ? new SessionOwnerStore(null) : value;
    }

    private TaiyiAgent agentFor(String flowId) {
        return agents.computeIfAbsent(flowId, id -> {
            TaiyiAgent agent = agentFactory.apply(id);
            sessionOwnerStore.restore(agent, id);
            return agent;
        });
    }

    /** Owner of the worker's own tasks: those the worker starts itself have no source user. */
    static final String WORKER_OWNED_SESSION_OWNER = "worker";

    static String sessionWorkspaceOwner(CollaborationPlugin.TaskDispatch task) {
        String kind = task.sourcePrincipalType == null ? "" : task.sourcePrincipalType.trim();
        String identity = task.sourcePrincipalId == null ? "" : task.sourcePrincipalId.trim();
        if (kind.isEmpty() || "worker".equals(kind) || identity.isEmpty()) {
            return WORKER_OWNED_SESSION_OWNER;
        }
        return kind + "\0" + identity;
    }

    private void bindSessionOwner(TaiyiAgent agent, CollaborationPlugin.TaskDispatch task, String sessionId) {
        if (agent != null) {
            String owner = sessionOwner.apply(task);
            agent.bindSessionOwner(task.flowId, sessionId, owner);
            sessionOwnerStore.save(task.flowId, sessionId, owner);
        }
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
        // S-9: a schedule command task runs the prompt directly as a shell command inside the
        // ShellPlugin sandbox boundary — it never reaches the model, so it needs no agent/session
        // and is dispatched before any flow/session resolution. An unconfigured executor fails
        // explicitly (default rejecting executor) instead of silently sending the command text.
        if (isScheduleCommand(task)) {
            return runScheduleCommand(task);
        }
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
        // 平台为待办下发的子会话 / 运行标识：在其下执行，服务端据本次运行反查派活人；
        // 缺失（旧服务端）时保持临时新建会话的旧行为。
        if ("todo".equals(task.taskKind) && task.childSessionId != null && !task.childSessionId.isBlank()) {
            task.sessionId = task.childSessionId;
        }
        TaiyiAgent agent = agentFor(task.flowId);
        if (task.sessionId == null || task.sessionId.isBlank()) {
            SessionExecution fresh = new SessionExecution(agent, (String) null);
            bindSessionOwner(agent, task, fresh.session.getSessionId());
            return fresh.run(task);
        }
        bindSessionOwner(agent, task, task.sessionId);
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
        // Dispatch attachments ride along as the run's input files (same field the chat API
        // names "files"); the backend resolves them against the uploading session's records.
        if (task.files != null && !task.files.isEmpty()) {
            request.setInputFiles(List.copyOf(task.files));
        }
        if (task.requestMode != null && !task.requestMode.isBlank()) {
            if (!Set.of("ask", "plan", "agent").contains(task.requestMode)) {
                throw new IllegalArgumentException("todo task requires a valid request_mode, got: "
                        + task.requestMode);
            }
            request.setRequestType(task.requestMode);
        }
        if (task.childRunId != null && !task.childRunId.isBlank()) {
            request.setRunId(task.childRunId);
        }
        // D1-D5: dialog run options ride as top-level keys of the dispatch command (next to the
        // backend's own fields); invalid values are dropped by FileDelivery.runOptions instead
        // of failing the task.
        JsonNode command = task.payload == null ? null
                : (task.payload.path("command_payload").isObject()
                        ? task.payload.path("command_payload") : task.payload.path("command"));
        FileDelivery.runOptions(command).forEach((key, value) -> {
            switch (key) {
                case "reasoning" -> request.setReasoning(value.asBoolean());
                case "thinking_effort" -> request.setThinkingEffort(value.asText());
                case "model" -> request.setModel(value.asText());
                case "internet_search" -> request.setInternetSearch(value.asBoolean());
                case "knowledge_scopes" -> request.setKnowledgeScopes(value.deepCopy());
                case "knowledge_docs" -> request.setKnowledgeDocs(value.deepCopy());
                default -> { }
            }
        });
        // Caller identity: forward the dispatching principal as actor_principal_id only when
        // the platform marked the source as an agent principal AND a read-only ownership
        // probe confirms it belongs to this worker's account (backend process.py rejects an
        // actor principal owned by another account). The user source form carries a raw
        // userid, never a principal id — it is never forwarded. Any probe failure or unknown
        // ownership falls back to no injection (backend defaults actor to the session
        // principal); attribution loss is logged, execution is never blocked by the probe.
        // The probe receives the whole dispatch so it can anchor ownership on THIS task's
        // record (task.owner_user_id is the worker account by backend admission).
        if ("agent".equals(task.sourcePrincipalType)
                && task.sourcePrincipalId != null && !task.sourcePrincipalId.isBlank()) {
            String actor = task.sourcePrincipalId;
            if (!actor.equals(sessionPrincipalIdSupplier.get())) {
                Boolean sameOwner;
                try {
                    sameOwner = sameOwnerProbe.apply(task);
                } catch (RuntimeException exception) {
                    // Attribution is best-effort: a broken probe must never fail the task.
                    log.debug("Same-owner probe threw for todo {}; actor_principal_id not forwarded",
                            task.taskId, exception);
                    sameOwner = null;
                }
                if (Boolean.TRUE.equals(sameOwner)) {
                    request.setActorPrincipalId(actor);
                } else {
                    log.info("Todo {} caller principal {} not forwarded as actor_principal_id "
                            + "(same-owner probe result: {}); backend will attribute the run "
                            + "to the session principal", task.taskId, actor, sameOwner);
                }
            }
        }
        return request;
    }

    /**
     * S-8/S-9: builds the chat request for a schedule (dialogue) task. The backend dispatch
     * payload carries {@code request_mode} at the top level and the task's extended fields under
     * {@code metadata} (reasoning/model). Both must be consumed — chat(String) would drop them
     * and fall back to agent-level RequestDefaults, so a schedule that set reasoning/model would
     * silently ignore them (the S-8 gap). A missing request_mode stays null so agent defaults
     * apply; an invalid one fails fast before any stream. Command mode never reaches this method
     * (it is executed directly by {@link ScheduleCommandExecutor}, see {@link #runScheduleCommand}).
     */
    private ChatRequest scheduleChatRequest(CollaborationPlugin.TaskDispatch task) {
        ChatRequest request = new ChatRequest();
        request.setInputValue(task.inputValue);
        if (task.requestMode != null && !task.requestMode.isBlank()) {
            if (!Set.of("ask", "plan", "agent").contains(task.requestMode)) {
                throw new IllegalArgumentException("schedule task requires a valid request_mode, got: "
                        + task.requestMode);
            }
            request.setRequestType(task.requestMode);
        }
        JsonNode metadata = task.payload == null ? null : task.payload.path("metadata");
        if (metadata != null && metadata.isObject()) {
            JsonNode reasoning = metadata.get("reasoning");
            if (reasoning != null && !reasoning.isNull()) {
                request.setReasoning(reasoning.isBoolean() ? reasoning.asBoolean()
                        : Boolean.parseBoolean(reasoning.asText("")));
            }
            JsonNode model = metadata.get("model");
            if (model != null && model.isTextual() && !model.asText().isBlank()) {
                request.setModel(model.asText());
            }
        }
        return request;
    }

    /**
     * S-9: a schedule task whose request_mode is "command" (Electron _executeScheduleCommand
     * parity). Only schedule tasks carry this mode; todo/subtask never use it. The prompt is the
     * command line, executed directly by the configured {@link ScheduleCommandExecutor}.
     */
    private static boolean isScheduleCommand(CollaborationPlugin.TaskDispatch task) {
        return "schedule".equals(task.taskType) && "command".equals(task.requestMode);
    }

    /**
     * S-9/S-10: runs a schedule command task directly (no model, no session). The command goes
     * through the injected {@link ScheduleCommandExecutor} (ShellPlugin sandbox + whitelist +
     * dangerous-command guard, decision D3). The task-level timeout_seconds budget is enforced
     * here as well: on expiry a {@link TaskTimeoutException} is raised so the platform run is
     * reported as timeout, mirroring the dialogue path. The result carries text/summary/duration_ms
     * with the same shape as a dialogue result so the schedule panel renders it uniformly.
     */
    private ObjectNode runScheduleCommand(CollaborationPlugin.TaskDispatch task) throws Exception {
        if (task.inputValue == null || task.inputValue.isBlank()) {
            throw new IllegalArgumentException("schedule command task requires a command prompt");
        }
        long startedAt = System.currentTimeMillis();
        long budgetSeconds = scheduleTimeoutSeconds(task);
        ScheduleCommandExecutor executor = scheduleCommandExecutor;
        String output;
        if (budgetSeconds > 0) {
            output = executorWithBudget(executor, task.inputValue, budgetSeconds, startedAt);
        } else {
            output = executor.execute(task.inputValue);
        }
        long durationMs = System.currentTimeMillis() - startedAt;
        String visible = stripThinking(output == null ? "" : output);
        ObjectNode result = mapper.createObjectNode();
        result.put("text", visible);
        result.put("summary", summarize(visible));
        result.put("duration_ms", durationMs);
        return result;
    }

    /** Runs the command on a watchdog thread; raises TaskTimeoutException when the budget expires. */
    private String executorWithBudget(ScheduleCommandExecutor executor, String command,
                                      long budgetSeconds, long startedAt) throws Exception {
        AtomicReference<String> output = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        Thread worker = Thread.ofVirtual().name("schedule-command-" + command.hashCode()).start(() -> {
            try {
                output.set(executor.execute(command));
            } catch (Exception exception) {
                failure.set(exception);
            } finally {
                done.set(true);
            }
        });
        long deadline = startedAt + budgetSeconds * 1000;
        while (!done.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        if (!done.get()) {
            // The executor runs inside the ShellPlugin sandbox which owns its own process timeout;
            // we cannot force-kill an arbitrary executor, so we stop waiting and report timeout.
            // The underlying process is reaped by the executor's sandbox boundary.
            worker.interrupt();
            throw new TaskTimeoutException(budgetSeconds, System.currentTimeMillis() - startedAt);
        }
        if (failure.get() != null) {
            throw failure.get();
        }
        return output.get();
    }

    /**
     * S-10: the task-level timeout budget in seconds. The backend dispatch payload carries
     * {@code timeout_seconds} at the top level (default 300, see schedule/router.py). A missing
     * or non-positive value means "no client-side budget" (the platform fallback reclaims the
     * run); only a positive integer activates the client watchdog.
     */
    static long scheduleTimeoutSeconds(CollaborationPlugin.TaskDispatch task) {
        if (task.payload == null) {
            return 0;
        }
        JsonNode node = task.payload.get("timeout_seconds");
        if (node == null || node.isNull()) {
            return 0;
        }
        try {
            long seconds = node.isNumber() ? node.asLong() : Long.parseLong(node.asText("").trim());
            return seconds > 0 ? seconds : 0;
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    /**
     * S-11: the schedule result summary — the LAST assistant message segment, thinking stripped,
     * truncated to 100 characters (Electron 034d03c7 parity; the schedule panel reads
     * result_payload.summary). Used for both command output and dialogue terminal text.
     */
    static String summarize(String visibleText) {
        if (visibleText == null) {
            return "";
        }
        String trimmed = visibleText.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        return trimmed.length() <= 100 ? trimmed : trimmed.substring(0, 100);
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
                .forEach(flowId -> agentFor(flowId).flushResumeReports());
    }

    /**
     * S-12: disconnect recovery ladder (Electron agent-loop-recovery-policy parity).
     * The first probe runs immediately; each later round waits one delay step; the last
     * three steps are all 30 seconds. Ten rounds total.
     */
    static final long[] RECOVERY_RETRY_DELAYS_MS = {1000, 2000, 5000, 10000, 20000, 30000, 30000, 30000, 30000};
    static final int RECOVERY_ROUNDS = RECOVERY_RETRY_DELAYS_MS.length + 1;

    /** Wait before round {@code nextAttempt}; beyond the ladder the last step repeats. */
    static long recoveryDelayMs(int nextAttempt) {
        int index = Math.min(Math.max(nextAttempt - 1, 0), RECOVERY_RETRY_DELAYS_MS.length - 1);
        return RECOVERY_RETRY_DELAYS_MS[index];
    }

    /**
     * Reconnect recovery entry (Electron agent-loop-recovery): callers flush callback
     * compensation first, then every disconnected session gets a bounded ladder driver on
     * its own virtual thread. Like platform-driven resume notifications this is an explicit
     * external trigger, so it also applies under MANUAL recovery policy. S-12: unlike the
     * former single-shot round, each session now retries on the 10-round delay ladder;
     * probe/query failures never consume a round. A session-level failure leaves that
     * session pending and never aborts the other drivers.
     */
    void recoverDisconnectedSessions() {
        for (SessionExecution execution : sessions.values()) {
            try {
                if (execution.session.getState() == SessionState.DISCONNECTED) {
                    execution.startRecoveryLadder();
                }
            } catch (Exception exception) {
                log.warn("Recovery stays pending for session {}: {}",
                        execution.session.getSessionId(), exception.getMessage());
            }
        }
    }

    long countSessionsInState(SessionState state) {
        return sessions.values().stream()
                .filter(execution -> execution.session.getState() == state)
                .count();
    }

    /** Test seam: any registered session has observed outstanding suspensions on its run. */
    boolean anySessionHasOutstandingSuspensions() {
        return sessions.values().stream().anyMatch(SessionExecution::hasObservedSuspensions);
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
                TaiyiAgent agent = agentFor(task.flowId);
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
                bindSessionOwner(agent, task, task.sessionId);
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
        TaiyiAgent agent = agentFor(request.flowId);
        String key = request.flowId + "\0" + request.sessionId;
        synchronized (resumeGates.computeIfAbsent(key, ignored -> new Object())) {
            SessionExecution existing = sessions.get(key);
            if (existing != null && existing.isExecuting() && !existing.isWaitingForResults()) {
                // D-AT-RESUME-RACE: the platform resume notification can arrive BEFORE the
                // frozen origin stream closes (backfill → ready notification is immediate,
                // the origin close follows only after the backend freeze settles). The local
                // state is then still STREAMING/CONNECTING/TOOL_CALLING with observed
                // outstanding suspensions. Answering already_running here acks the
                // notification away; once the origin stream finally closes to WAITING no
                // further notification ever comes and the task strands forever. Defer the
                // resume until the session settles into an adoptable state instead.
                if (existing.hasObservedSuspensions() && existing.isPreFreezeActive()) {
                    existing.deferResumeUntilSettled(request, ack);
                    return;
                }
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
                execution = new SessionExecution(agent, registered);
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
        // Mirrors core ACTIVE_RUN_STATUSES (backend session.run_status vocabulary).
        private static final Set<String> ACTIVE_SERVER_RUN_STATUSES = Set.of(
                "running", "resuming", "network_freezing", "pause_requested", "pausing", "waiting");

        private final TaiyiAgent agent;
        private final AgentSession session;
        private final StringBuilder text = new StringBuilder();
        // S-11: assistant-message segment tracking for the schedule summary. `segmentText`
        // accumulates the current segment; when a split_assistant_message event arrives the
        // segment is complete and moves to `lastSegmentText` (the previous segment is dropped —
        // the summary takes the LAST assistant message, Electron 034d03c7 parity). When no split
        // ever arrives, the whole run is one segment and the summary falls back to `text`.
        private final StringBuilder segmentText = new StringBuilder();
        private final AtomicReference<String> lastSegmentText = new AtomicReference<>("");
        // The last closed segment that had visible text; the todo result is the final AI message
        // and a pure-thinking tail must not replace it.
        private final AtomicReference<String> lastVisibleText = new AtomicReference<>("");
        private final AtomicReference<String> protocolError = new AtomicReference<>();
        private final AtomicReference<Throwable> transportError = new AtomicReference<>();
        // One reusable resume-ack hook (registered once below) instead of a new permanent StreamHook
        // per resume, which would accumulate on the session and leak across repeated resumes.
        private final AtomicReference<Consumer<String>> resumeAck = new AtomicReference<>();
        private final AtomicBoolean resumeAccepted = new AtomicBoolean();
        // S-12: one ladder driver per session; a new connection.ready round while a driver
        // is still running is a no-op (the driver keeps its own bounded retry budget).
        private final AtomicBoolean recoveryLadderActive = new AtomicBoolean();
        // D-AT-RESUME-RACE: one parked resume waiter per execution (redeliveries while
        // parked are absorbed without a second driver and without an early ack).
        private final AtomicBoolean deferredResume = new AtomicBoolean();
        private static final long DEFERRED_RESUME_WAIT_MS = 120_000;

        private SessionExecution(TaiyiAgent agent, String sessionId) {
            this(agent, sessionId == null ? agent.newSession() : agent.newSession(sessionId));
        }

        /** Wrap an already-registered core session (D-GS-RESUME-REG reuse path). */
        private SessionExecution(AgentSession session) {
            this(null, session);
        }

        private SessionExecution(TaiyiAgent agent, AgentSession session) {
            this.agent = agent;
            this.session = session;
            this.session.onStream(new StreamHook() {
                @Override
                public void onChunk(String ignored, String chunk) {
                    text.append(chunk);
                    segmentText.append(chunk);
                }

                @Override
                public void onEvent(String ignored, StreamEvent event) {
                    if (event.isError()) {
                        protocolError.set(event.getErrorMessage());
                    }
                    // S-11: a split_assistant_message event closes the current assistant segment;
                    // the summary takes the LAST one, so the closed segment becomes the candidate
                    // and a fresh segment starts accumulating.
                    if (event.isSplitAssistantMessage()) {
                        if (!stripThinking(segmentText.toString()).isEmpty()) {
                            lastVisibleText.set(segmentText.toString());
                        }
                        lastSegmentText.set(segmentText.toString());
                        segmentText.setLength(0);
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
            segmentText.setLength(0);
            lastSegmentText.set("");
            lastVisibleText.set("");
            protocolError.set(null);
            transportError.set(null);
            AtomicBoolean waitingNotified = new AtomicBoolean();
            FileDelivery delivery = null;
            // S-10: schedule tasks carry a client-side timeout budget; dialogue_subtask/todo do
            // not (their lifecycle is driven by the platform/subtask protocol). startedAt anchors
            // both the budget deadline and the reported duration_ms.
            boolean schedule = "schedule".equals(task.taskType);
            long budgetSeconds = schedule ? scheduleTimeoutSeconds(task) : 0;
            long startedAt = System.currentTimeMillis();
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
                                delivery = fileDeliveryFor.apply(task.flowId);
                    connectPlatformMcp(task);
                    if (delivery != null && agent != null) {
                        try {
                            delivery.begin(session.getSessionId(), task.flowId,
                                    agent.workspaceFor(task.flowId, session.getSessionId()));
                        } catch (Exception exception) {
                            // Without a workspace there is nothing to collect; the run proceeds.
                            log.debug("Task file delivery is off for todo {}: {}", task.taskId,
                                    exception.getMessage());
                            delivery = null;
                        }
                    }
                    session.chat(todoChatRequest(task));
                } else {
                    // S-8: schedule dialogue tasks consume metadata.reasoning/model and the
                    // top-level request_mode; chat(String) would drop them.
                    session.chat(scheduleChatRequest(task));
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
                    // S-10: schedule client-side timeout budget. On expiry interrupt the LOCAL
                    // run only (never cancel the platform task — the terminal status is decided
                    // by the timeout report, mirroring the detach "stop() must not cancel the
                    // platform task" fix) and raise TaskTimeoutException so TaskExecutor reports
                    // status=timeout. Frozen/waiting runs are not interrupted (they stay frozen
                    // server-side); the budget only fires on an actively running stream.
                    if (budgetSeconds > 0
                            && System.currentTimeMillis() - startedAt >= budgetSeconds * 1000) {
                        SessionState currentState = session.getState();
                        if (session.isActive() && !currentState.isFrozen()) {
                            session.interrupt();
                        }
                        throw new TaskTimeoutException(budgetSeconds,
                                System.currentTimeMillis() - startedAt);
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
                    if (delivery != null) {
                        // D6: task output files are uploaded with the task's session; a failed
                        // upload drops that file only and never fails the task.
                        result.set("files", delivery.flush(session.getSessionId()));
                        delivery = null;
                    }
                    result.put("text", "todo".equals(task.taskKind) ? todoResultText() : visibleResultText());
                    // S-11: schedule results carry a summary (last assistant segment, thinking
                    // stripped, <=100 chars) and duration_ms for the schedule panel. Non-schedule
                    // tasks keep the historical session_id/run_id/text-only shape.
                    if (schedule) {
                        result.put("summary", summarize(summarySourceText()));
                        result.put("duration_ms", System.currentTimeMillis() - startedAt);
                    }
                    return result;
                }
            } finally {
                controlUnregistered.accept(task, control);
                if (delivery != null) {
                    delivery.discard(session.getSessionId());
                }
            }
        }

        /** D9: connects the flow's platform MCP servers and supplies their tools to the session. */
        private void connectPlatformMcp(CollaborationPlugin.TaskDispatch task) {
            PlatformMcpConnector connector = platformMcpFor.apply(task.flowId);
            if (connector == null || agent == null) {
                return;
            }
            try {
                agent.getClientToolGroups().clear();
                connector.connect(task.flowId, agent.getPluginManager())
                        .forEach((name, group) -> agent.getClientToolGroups().put(name, group));
            } catch (Exception exception) {
                log.warn("Platform MCP servers for flow {} unavailable: {}", task.flowId, exception.getMessage());
            }
        }

        /**
         * S-11: the text the summary is derived from — the LAST assistant segment. A split
         * closes the current segment into {@code lastSegmentText} and starts a fresh one in
         * {@code segmentText}, so the most recent segment is the current {@code segmentText}
         * while it is non-empty; only when it is empty (e.g. the run ended exactly on a split)
         * do we fall back to the previously closed segment, and finally to the whole visible
         * run text when no split ever occurred. Thinking is stripped here so a trailing unclosed
         * think block never leaks into the summary.
         */
        private String summarySourceText() {
            String current = segmentText.toString();
            String source;
            if (!current.isEmpty()) {
                source = current;
            } else {
                String last = lastSegmentText.get();
                source = last != null && !last.isEmpty() ? last : text.toString();
            }
            return stripThinking(source);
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

        /**
         * The todo result is the final AI message: earlier rounds only narrate tool calls. The
         * current segment wins, then the last closed segment with visible text, then the whole
         * run text when no split ever occurred.
         */
        private String todoResultText() {
            String current = stripThinking(segmentText.toString());
            if (!current.isEmpty()) {
                return current;
            }
            String last = stripThinking(lastVisibleText.get());
            return last.isEmpty() ? visibleResultText() : last;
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

        /**
         * D-AT-RESUME-RACE: active pre-freeze states where a ready resume notification may
         * legitimately arrive before the origin stream closes. PAUSING/RESUMING/RESTARTING
         * are control transitions, not the suspend race; DISCONNECTED keeps its
         * already_running semantics (the recovery ladder owns it).
         */
        private boolean isPreFreezeActive() {
            SessionState state = session.getState();
            return state == SessionState.CONNECTING || state == SessionState.STREAMING
                    || state == SessionState.TOOL_CALLING;
        }

        /** Suspensions observed on the live stream (tool_call_status waiting / agent_loop_waiting). */
        private boolean hasObservedSuspensions() {
            return session.getRunContext().hasOutstandingSuspensions();
        }

        /**
         * D-AT-RESUME-RACE: park the resume request until the origin stream settles. The
         * waiter re-enters resumeAgentLoop (full stale/version/identity re-validation) once
         * the session reaches WAITING (or another adoptable state); a run that instead ends
         * DONE/ERROR/CANCELLED/INTERRUPTED settles the notification as ignored_stale —
         * the checkpoint no longer needs this resume. Bounded wait: on expiry NO ack is
         * sent so the platform re-delivers (unacknowledged notifications retry).
         */
        private void deferResumeUntilSettled(CollaborationPlugin.ResumeRequest request, Consumer<String> ack) {
            if (!deferredResume.compareAndSet(false, true)) {
                // One waiter per execution; a redelivery while parked needs no second driver.
                // No ack: the platform re-delivers until the parked attempt settles it.
                return;
            }
            Thread.ofVirtual().name("deferred-resume-" + session.getSessionId()).start(() -> {
                try {
                    long deadline = System.currentTimeMillis() + DEFERRED_RESUME_WAIT_MS;
                    while (System.currentTimeMillis() < deadline) {
                        SessionState state = session.getState();
                        if (state == SessionState.WAITING || canAdopt(state)) {
                            resumeAgentLoop(request, ack);
                            return;
                        }
                        if (state == SessionState.DONE || state == SessionState.ERROR
                                || state == SessionState.CANCELLED || state == SessionState.INTERRUPTED) {
                            // The run settled without needing this checkpoint resume.
                            ack.accept("ignored_stale");
                            return;
                        }
                        Thread.sleep(200);
                    }
                    log.warn("Deferred resume for checkpoint {} timed out; leaving notification "
                            + "unacknowledged for platform redelivery", request.checkpointId);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (Exception exception) {
                    // No ack on failure: the platform re-delivers the notification.
                    log.warn("Deferred resume for checkpoint {} failed", request.checkpointId, exception);
                } finally {
                    deferredResume.set(false);
                }
            });
        }

        private void resumeCheckpoint(ResumableCheckpoint checkpoint, Consumer<String> ack) {
            resumeAccepted.set(false);
            resumeAck.set(ack);
            session.resume(checkpoint);
        }

        /**
         * S-12: starts the bounded recovery ladder for this session (one driver at a time).
         * The driver owns the retry budget; connection.ready re-entries while it runs are
         * no-ops. Platform resume notifications and the AUTO recovery thread stay independent
         * drivers — the per-round DISCONNECTED guard makes them race-safe.
         */
        private void startRecoveryLadder() {
            if (agent == null || !recoveryLadderActive.compareAndSet(false, true)) {
                return;
            }
            Thread.ofVirtual().name("session-recovery-ladder-" + session.getSessionId()).start(() -> {
                try {
                    runRecoveryLadder();
                } finally {
                    recoveryLadderActive.set(false);
                    // A disconnect that landed after the final round check re-arms one more
                    // ladder on the next entry; a live driver above keeps this a no-op.
                    if (session.getState() == SessionState.DISCONNECTED) {
                        log.debug("Session {} still disconnected after ladder exit; next ready round re-arms",
                                session.getSessionId());
                    }
                }
            });
        }

        /**
         * S-12 ladder (Electron _recoverScheduleRun parity, worker adaptation): first probe
         * immediately, then one delay step per round (1/2/5/10/20/30×4 seconds, 10 rounds).
         * Each round probes read-only BEFORE resuming: a usable checkpoint resumes the run
         * (the checkpoint carries the full run identity — resuming through it IS the
         * state-checked continuation); an executing server loop without a checkpoint yet
         * waits for the next round (the backend writes the checkpoint at a safe point ~2s
         * after the disconnect, later while a model request is in flight). Probe/query
         * failures never consume a round (bounded by the same delay ladder). Exhaustion
         * gives up LOCALLY only (interrupt → INTERRUPTED, execute() reports cancelled) —
         * never a server cancel: the platform run may still be executing and remains
         * authoritative (constraint 8). Definitive server terminal states (completed/
         * failed/cancelled) are NOT settled here: the core AUTO recover path owns that
         * reconciliation (completeDone/failRecovery with the proper run identity); under
         * MANUAL the ladder keeps probing until the checkpoint appears or rounds run out,
         * mirroring Electron's "轮次用尽才收尾" — a false local terminal is never invented.
         */
        private void runRecoveryLadder() {
            int round = 1;
            int probeFailures = 0;
            while (round <= RECOVERY_ROUNDS) {
                if (session.getState() != SessionState.DISCONNECTED) {
                    return;
                }
                try {
                    List<ResumableCheckpoint> checkpoints =
                            agent.executionControl().listResumable(agent.getFlowId(), session.getSessionId());
                    ResumableCheckpoint checkpoint = selectRecoveryCheckpoint(checkpoints);
                    if (checkpoint != null) {
                        if (isWaitingRecoveryCheckpoint(checkpoint)) {
                            // Still waiting for external tool results: never resume or replay.
                            // The platform resume notification wakes the session once ready;
                            // this driver has nothing left to do.
                            return;
                        }
                        if (checkpoint.isRequiresUserResume()) {
                            // User-initiated pause (requires_user_resume): only an explicit
                            // user resume may continue the run. The ladder must not silently
                            // replay it (parity with core pauseForUser and Electron
                            // waiting_user_resume). Leave the session DISCONNECTED; the
                            // platform resume notification drives the continuation.
                            log.info("Recovery ladder skips user-paused checkpoint {} for session {}: "
                                    + "waiting for explicit user resume", checkpoint.getId(), session.getSessionId());
                            return;
                        }
                        session.resume(checkpoint);
                        return;
                    }
                    // No usable checkpoint: read the session execution state (每轮续跑前
                    // 查会话状态). An executing loop means the checkpoint is not at a safe
                    // point yet — wait one ladder step. Any other status (terminal or
                    // unknown) also just waits: settlement belongs to the core recover
                    // path / platform reconciliation, never to a blind local guess.
                    JsonNode serverSession = agent.sessions().get(agent.getFlowId(), session.getSessionId());
                    String runStatus = serverSession.path("run_status").asText("");
                    boolean executing = serverSession.path("executing").asBoolean(false)
                            || ACTIVE_SERVER_RUN_STATUSES.contains(runStatus);
                    log.debug("Recovery round {}/{} for session {}: checkpoint absent, run_status={} executing={}",
                            round, RECOVERY_ROUNDS, session.getSessionId(), runStatus, executing);
                    probeFailures = 0;
                } catch (Exception exception) {
                    // Query failure does NOT consume a round (Electron 查询失败不计轮):
                    // back off on the same ladder, bounded by its length.
                    probeFailures++;
                    log.warn("Recovery probe failed for session {} (consecutive {}): {}",
                            session.getSessionId(), probeFailures, exception.getMessage());
                    if (probeFailures > RECOVERY_RETRY_DELAYS_MS.length) {
                        giveUpRecovery("recovery probes kept failing");
                        return;
                    }
                    if (!sleepRecoveryDelay(recoveryDelayMs(probeFailures))) {
                        return;
                    }
                    continue;
                }
                if (round >= RECOVERY_ROUNDS) {
                    break;
                }
                if (!sleepRecoveryDelay(recoveryDelayMs(round))) {
                    return;
                }
                round++;
            }
            giveUpRecovery("recovery rounds exhausted");
        }

        /** Mirrors core selectCheckpoint: match the current run identity, else a lone checkpoint. */
        private ResumableCheckpoint selectRecoveryCheckpoint(List<ResumableCheckpoint> checkpoints) {
            String runId = session.getRunContext().getRunId();
            ResumableCheckpoint match = checkpoints.stream()
                    .filter(candidate -> runId != null && runId.equals(candidate.getRunId())
                            && candidate.getStatus() != null
                            && Set.of("ready", "paused", "waiting").contains(candidate.getStatus()))
                    .findFirst().orElse(null);
            if (match != null) {
                return match;
            }
            if (runId == null && checkpoints.size() == 1) {
                ResumableCheckpoint only = checkpoints.get(0);
                if (only.getStatus() != null
                        && Set.of("ready", "paused", "waiting").contains(only.getStatus())) {
                    return only;
                }
            }
            return null;
        }

        private boolean isWaitingRecoveryCheckpoint(ResumableCheckpoint checkpoint) {
            return "waiting".equals(checkpoint.getStatus())
                    || !checkpoint.getWaitingCallIds().isEmpty()
                    || !checkpoint.getUncertainCallIds().isEmpty();
        }

        private boolean sleepRecoveryDelay(long delayMs) {
            try {
                long scaled = Math.max(1, Math.round(delayMs * recoveryDelayScale));
                Thread.sleep(scaled);
                return true;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        /**
         * Give up locally after the bounded ladder: interrupt() detaches the local run
         * (INTERRUPTED → execute() reports cancelled) WITHOUT cancelling the platform run —
         * the server loop may still be executing and stays authoritative for reconciliation.
         */
        private void giveUpRecovery(String reason) {
            if (session.getState() != SessionState.DISCONNECTED) {
                return;
            }
            log.warn("Giving up local recovery for session {}: {} (server run left untouched)",
                    session.getSessionId(), reason);
            session.interrupt();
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
                            // S-11: keep the schedule summary consistent on the adopted path too.
                            // duration_ms is omitted here — the adopted run spans a worker restart,
                            // so a single-instance duration would be misleading.
                            if ("schedule".equals(task.taskType)) {
                                result.put("summary", summarize(summarySourceText()));
                            }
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
