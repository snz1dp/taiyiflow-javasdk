package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.dispatch.ApprovalBroker;
import io.taiyiflow.sdk.core.dispatch.ToolDispatcher;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.codemode.CodeMode;
import io.taiyiflow.sdk.core.codemode.CodeModeToolClient;
import io.taiyiflow.sdk.core.plugin.ToolCatalog;
import io.taiyiflow.sdk.core.report.CheckpointToolResultsAdapter;
import io.taiyiflow.sdk.core.report.ClientToolResultAdapter;
import io.taiyiflow.sdk.core.report.ReportAlert;
import io.taiyiflow.sdk.core.report.ReportOutbox;
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.core.skill.SkillQuery;
import io.taiyiflow.sdk.core.skill.SkillSelection;
import io.taiyiflow.sdk.core.skill.SkillSupplySnapshot;
import io.taiyiflow.sdk.core.subtask.SubtaskCapabilitySnapshot;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.hooks.SessionHook;
import io.taiyiflow.sdk.hooks.StreamHook;
import io.taiyiflow.sdk.hooks.ToolExecutionHook;
import io.taiyiflow.sdk.transport.envelope.AgentLoopControlResult;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.ClientToolCallParser;
import io.taiyiflow.sdk.transport.envelope.FlowMetadata;
import io.taiyiflow.sdk.transport.envelope.LicenseExpiredException;
import io.taiyiflow.sdk.transport.envelope.ResumableCheckpoint;
import io.taiyiflow.sdk.transport.envelope.StreamEvent;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolCallStatus;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.transport.rest.ToolResultReporter;
import io.taiyiflow.sdk.transport.stream.SseStreamClient;
import io.taiyiflow.sdk.transport.stream.StreamClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public class AgentSessionImpl implements AgentSession {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionImpl.class);
    private static final String RETRY_CONTINUATION = "请继续完成上面的任务";
    private static final Set<String> ACTIVE_RUN_STATUSES = Set.of(
            "running", "resuming", "network_freezing", "pause_requested", "pausing", "waiting");
    private static final Set<String> COMPLETED_RUN_STATUSES = Set.of(
            "completed", "complete", "done", "success", "succeeded");
    private static final Set<String> FAILED_RUN_STATUSES = Set.of(
            "failed", "error", "expired", "producer_lost");
    private static final ScheduledExecutorService WATCHDOG_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "taiyiflow-stream-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    private final TaiyiAgent agent;
    private volatile String sessionId;
    private final SessionManager sessionManager;
    private final Object executionLock = new Object();
    private final RunContext runContext = new RunContext();
    private final ApprovalBroker approvalBroker = new ApprovalBroker();
    private volatile String codeModeOverride;
    private final AtomicReference<SessionState> state = new AtomicReference<>(SessionState.IDLE);
    private final AtomicBoolean lifecycleClosed = new AtomicBoolean(false);
    private final AtomicBoolean fallbackUsed = new AtomicBoolean();
    private final List<StreamHook> streamHooks = new ArrayList<>();
    private final List<ToolExecutionHook> toolHooks = new ArrayList<>();
    private final List<PermissionHook> permissionHooks = new ArrayList<>();
    private final List<SessionHook> sessionHooks = new ArrayList<>();
    private final Map<String, ObjectNode> pendingToolResults = new ConcurrentHashMap<>();
    private final StreamIdleWatchdog streamWatchdog;
    private volatile StreamIdleWatchdog.Arm watchdogArm;
    private volatile Object streamIdentity;
    private volatile CountDownLatch completionLatch = new CountDownLatch(1);
    private volatile Future<?> runningTask;
    private volatile Future<?> eventTask;
    private volatile Future<?> recoveryTask;
    private volatile SessionEventQueue eventQueue;
    private volatile StreamClient.StreamHandle streamHandle;
    private volatile SseStreamClient sseClient;
    private volatile boolean serverCloseReceived;
    private volatile long firstEventGeneration = -1;
    private volatile Duration resumeEstablishTimeout = Duration.ofSeconds(60);
    private volatile boolean toolExecutionObserved;
    private volatile Throwable terminalStreamError;
    private volatile ReportOutbox.Entry activeResumeEntry;
    private volatile boolean activeResumePersisted;
    // Guarded by leaseLock (a leaf lock: never held across blocking I/O and never nested inside
    // executionLock acquisition), held for the whole resumed execution, renewed on stream activity.
    private final Object leaseLock = new Object();
    private String resumeLeaseKey;
    private String resumeLeaseOwner;
    private volatile ToolExecutionContext.CancellationSource toolCancellation =
            new ToolExecutionContext.CancellationSource();

    public AgentSessionImpl(TaiyiAgent agent, String sessionId, SessionManager sessionManager) {
        this.agent = agent;
        this.sessionId = sessionId;
        this.sessionManager = sessionManager;
        Duration toolTimeout = StreamIdleWatchdog.deriveToolTimeout(agent.getPluginManager().maxToolExecutionTime());
        Duration configured = agent.getToolExecutionTimeout();
        if (configured != null && configured.compareTo(toolTimeout) > 0) {
            toolTimeout = configured;
        }
        this.streamWatchdog = new StreamIdleWatchdog(WATCHDOG_SCHEDULER, agent.getStreamIdleTimeout(), toolTimeout);
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    StreamIdleWatchdog streamWatchdog() {
        return streamWatchdog;
    }

    @Override
    public AgentSession chat(String message) {
        return chat(message, null, List.of());
    }

    @Override
    public AgentSession chat(String message, Map<String, JsonNode> tweaks) {
        return chat(message, tweaks, List.of());
    }

    @Override
    public AgentSession chat(String message, List<String> inputFiles) {
        return chat(message, null, inputFiles);
    }

    @Override
    public AgentSession chat(String message, Map<String, JsonNode> tweaks, List<String> inputFiles) {
        ChatRequest request = new ChatRequest(message, sessionId);
        if (tweaks != null) {
            request.setTweaks(tweaks);
        }
        if (inputFiles != null) {
            request.setInputFiles(List.copyOf(inputFiles));
        }
        return chat(request);
    }

    @Override
    public AgentSession chat(ChatRequest request) {
        synchronized (executionLock) {
            SessionState previous = state.get();
            if (previous != SessionState.IDLE && previous != SessionState.DONE
                    && previous != SessionState.CANCELLED) {
                throw new IllegalStateException("Session is already active: " + previous);
            }
            if (request == null || request.getInputValue() == null) {
                throw new IllegalArgumentException("Chat request input is required");
            }
            agent.getSessionManager().checkExecutionConcurrency(agent, this);
            try {
                request.setSessionId(sessionId);
                agent.applyRequestDefaults(request);
                if (agent.getFlowAdapter() != null) {
                    agent.getFlowAdapter().customize(request);
                }
                if (Boolean.TRUE.equals(request.getAgentAutoLoopEnabled())
                        && request.getAgentAutoLoopMaxRounds() == null) {
                    Integer serverRounds = agent.getServerAutoLoopMaxRounds();
                    if (serverRounds != null) {
                        request.setAgentAutoLoopMaxRounds(serverRounds);
                    }
                }
                applyClientIdentity(request);
                request.setExecutionMode("start");
                prepareNewStart(request);
                // message_id references an EXISTING upstream message (backend
                // resolve_origin_input_message); never fabricate one for a new run.
                if (request.getSubscriptionId() == null) {
                    request.setSubscriptionId(newId());
                }
                pendingToolResults.clear();
                activeResumeEntry = null;
                agent.getToolRuntime().clearRecoverySafety(sessionId);
                resetToolCancellation();
                runContext.begin(request);
                return startExecution(request, SessionState.CONNECTING, previous, true, false, false);
            } catch (RuntimeException e) {
                sessionManager.releaseStartingReservation(this);
                throw e;
            }
        }
    }

    @Override
    public AgentSession attach() {
        synchronized (executionLock) {
            SessionState previous = requireRecoverableState();
            if (runContext.getRunId() == null) {
                throw new IllegalStateException("No run is available to attach");
            }
            return startExecution(buildAttachRequest(null), SessionState.RESUMING, previous, false, true, false);
        }
    }

    @Override
    public AgentSession attachWaiting(String runId, java.util.List<String> waitingCallIds) {
        synchronized (executionLock) {
            SessionState current = state.get();
            if (current != SessionState.IDLE) {
                throw new IllegalStateException("Waiting adoption requires a fresh session: " + current);
            }
            if (!runContext.adoptWaitingRun(runId, waitingCallIds)) {
                throw new IllegalStateException("A run identity is already known; cannot adopt waiting run");
            }
            // Passive freeze: no stream, no replay. The platform resume notification (ready
            // checkpoint) drives resume(checkpoint) later; cancel() still reaches the server.
            completionLatch = new CountDownLatch(1);
            sessionManager.registerSession(this);
            state.set(SessionState.WAITING);
            return this;
        }
    }

    @Override
    public AgentSession resume() {
        synchronized (executionLock) {
            SessionState previous = requireRecoverableState();
            if (runContext.getRunId() == null) {
                throw new IllegalStateException("No run is available to resume");
            }
            long generation = runContext.nextRecoveryGeneration();
            state.set(SessionState.RESUMING);
            completionLatch = new CountDownLatch(1);
            sessionManager.registerSession(this);
            recoveryTask = sessionManager.getExecutor().submit(() -> discoverAndResume(generation, previous));
            return this;
        }
    }

    @Override
    public AgentSession resume(ResumableCheckpoint checkpoint) {
        synchronized (executionLock) {
            SessionState previous = requireCheckpointResumeState();
            validateCheckpoint(checkpoint);
            holdResumeLease(checkpoint.getId());
            try {
                long generation = runContext.getRecoveryGeneration();
                runContext.update(checkpoint, generation);
                return startExecution(buildResumeRequest(checkpoint), SessionState.RESUMING, previous, false, true, false);
            } catch (RuntimeException e) {
                releaseResumeLease();
                throw e;
            }
        }
    }

    @Override
    public AgentSession retry() {
        synchronized (executionLock) {
            SessionState previous = requireRestartableState(false);
            String input = runContext.isPersisted() ? RETRY_CONTINUATION : runContext.getLastInputValue();
            return startFromTemplate(input, previous);
        }
    }

    @Override
    public AgentSession repeat() {
        synchronized (executionLock) {
            SessionState previous = requireRestartableState(true);
            if (previous.isFrozen()) {
                try {
                    cancel();
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to cancel frozen run before repeat", e);
                }
                previous = state.get();
            }
            return startFromTemplate(runContext.getLastInputValue(), previous);
        }
    }

    @Override
    public boolean approve(String toolCallId) {
        return approvalBroker.approve(toolCallId);
    }

    @Override
    public boolean deny(String toolCallId, String reason) {
        return approvalBroker.deny(toolCallId, reason);
    }

    private SessionState requireRestartableState(boolean allowFrozen) {
        SessionState current = state.get();
        boolean allowed = current == SessionState.DONE || current == SessionState.ERROR
                || current == SessionState.CANCELLED || current == SessionState.DISCONNECTED
                || (allowFrozen && current.isFrozen());
        if (!allowed) {
            throw new IllegalStateException("Session cannot start a new run: " + current);
        }
        if (runContext.getLastInputValue() == null) {
            throw new IllegalStateException("No previous input is available");
        }
        return current;
    }

    private void resetToolCancellation() {
        toolCancellation.cancel();
        toolCancellation = new ToolExecutionContext.CancellationSource();
    }

    private AgentSession startFromTemplate(String input, SessionState previous) {
        ChatRequest request = new ChatRequest(input, sessionId);
        request.setTweaks(runContext.getLastTweaks());
        request.setInputFiles(runContext.getLastInputFiles());
        request.setRequestType(runContext.getRequestType());
        request.copyOptionsFrom(runContext.getOptionsSnapshot());
        request.setAvailableTools(runContext.getAvailableTools());
        request.setClientMcpServers(runContext.getClientMcpServers());
        request.setRequestedSkillNames(runContext.getSkillSupply().requestedSkillNames());
        request.setClientSkillPackages(runContext.getSkillSupply().packages());
        agent.applyRequestDefaults(request);
        if (agent.getFlowAdapter() != null) {
            agent.getFlowAdapter().customize(request);
        }
        applyClientIdentity(request);
        request.setExecutionMode("start");
        prepareNewStart(request);
        request.setRunId(newId());
        // Fresh run: no upstream message exists, so message_id must stay unset.
        request.setMessageId(null);
        request.setSubscriptionId(newId());
        pendingToolResults.clear();
        activeResumeEntry = null;
        agent.getToolRuntime().clearRecoverySafety(sessionId);
        resetToolCancellation();
        runContext.begin(request);
        return startExecution(request, SessionState.CONNECTING, previous, true, false, false);
    }

    private void discoverAndResume(long generation, SessionState previous) {
        try {
            List<ResumableCheckpoint> checkpoints = agent.executionControl().listResumable(agent.getFlowId(), sessionId);
            synchronized (executionLock) {
                if (!isGenerationCurrent(generation) || state.get() != SessionState.RESUMING) {
                    return;
                }
                ResumableCheckpoint checkpoint = selectCheckpoint(checkpoints);
                if (checkpoint == null) {
                    throw new IllegalStateException("No resumable checkpoint found for run " + runContext.getRunId());
                }
                holdResumeLease(checkpoint.getId());
                runContext.update(checkpoint, generation);
                startExecution(buildResumeRequest(checkpoint), SessionState.RESUMING, previous, false, false, true);
            }
        } catch (Exception e) {
            failRecovery(generation, e);
        }
    }

    private ResumableCheckpoint selectCheckpoint(List<ResumableCheckpoint> checkpoints) {
        String checkpointId = runContext.getCheckpointId();
        String runId = runContext.getRunId();
        if (checkpointId == null && runId == null) {
            return checkpoints.size() == 1 ? checkpoints.get(0) : null;
        }
        return checkpoints.stream()
                .filter(candidate -> checkpointId != null
                        ? checkpointId.equals(candidate.getId()) : runId.equals(candidate.getRunId()))
                .findFirst()
                .orElse(null);
    }

    private void validateCheckpoint(ResumableCheckpoint checkpoint) {
        if (checkpoint == null || checkpoint.getId() == null || checkpoint.getRunId() == null) {
            throw new IllegalArgumentException("Checkpoint id and run id are required");
        }
        if (checkpoint.getSessionId() != null && !sessionId.equals(checkpoint.getSessionId())) {
            throw new IllegalArgumentException("Checkpoint belongs to another session");
        }
        if (runContext.getRunId() != null && !runContext.getRunId().equals(checkpoint.getRunId())) {
            throw new IllegalArgumentException("Checkpoint belongs to another run");
        }
    }

    /**
     * The lease spans the whole resumed execution (Electron holds its Web Lock until the resume
     * promise settles), not just the kickoff: a concurrent resume of the same checkpoint must fail
     * while the first one is still streaming. Released at every terminal/paused/disconnected
     * transition and renewed on stream activity so long runs do not lose the lease to TTL expiry.
     */
    private void holdResumeLease(String checkpointId) {
        synchronized (leaseLock) {
            String leaseKey = sessionId + "/" + checkpointId;
            String leaseOwner = newId();
            if (!sessionManager.getResumeLeases().tryAcquire(leaseKey, leaseOwner)) {
                throw new IllegalStateException("Resume lease is already held for checkpoint " + checkpointId);
            }
            releaseResumeLease();
            resumeLeaseKey = leaseKey;
            resumeLeaseOwner = leaseOwner;
        }
    }

    private void releaseResumeLease() {
        synchronized (leaseLock) {
            if (resumeLeaseKey != null) {
                sessionManager.getResumeLeases().release(resumeLeaseKey, resumeLeaseOwner);
                resumeLeaseKey = null;
                resumeLeaseOwner = null;
            }
        }
    }

    private void renewResumeLease() {
        synchronized (leaseLock) {
            if (resumeLeaseKey != null) {
                sessionManager.getResumeLeases().tryAcquire(resumeLeaseKey, resumeLeaseOwner);
            }
        }
    }

    private SessionState requireRecoverableState() {
        SessionState current = state.get();
        if (!current.isFrozen() && current != SessionState.DISCONNECTED
                && current != SessionState.ERROR) {
            throw new IllegalStateException("Session cannot be recovered: " + current);
        }
        return current;
    }

    /** A specific checkpoint carries the full run identity, so a fresh session may adopt it. */
    private SessionState requireCheckpointResumeState() {
        SessionState current = state.get();
        if (current != SessionState.IDLE && !current.isFrozen()
                && current != SessionState.DISCONNECTED && current != SessionState.ERROR) {
            throw new IllegalStateException("Session cannot be recovered: " + current);
        }
        return current;
    }

    private ChatRequest buildAttachRequest(String executionAttemptId) {
        activeResumeEntry = null;
        ChatRequest request = recoveryRequest("attach");
        request.setExecutionAttemptId(executionAttemptId != null
                ? executionAttemptId : runContext.getExecutionAttemptId());
        request.setAfterEventId(runContext.getAfterEventId());
        request.setSubscriptionId(newId());
        return request;
    }

    private ChatRequest buildResumeRequest(ResumableCheckpoint checkpoint) {
        ChatRequest request = recoveryRequest("resume");
        request.setRunId(checkpoint.getRunId());
        request.setCheckpointId(checkpoint.getId());
        request.setCheckpointVersion(checkpoint.getVersion());
        CheckpointToolResultsAdapter adapter = new CheckpointToolResultsAdapter(
                agent.getToolRuntime().getReportOutbox());
        CheckpointToolResultsAdapter.Prepared prepared;
        try {
            prepared = adapter.prepare(checkpoint, agent.getFlowId(), sessionId, pendingToolResults);
            activeResumePersisted = true;
        } catch (ReportOutbox.ReportConflictException conflict) {
            activeResumeEntry = null;
            throw new IllegalStateException("Checkpoint tool result requires reconciliation: "
                    + checkpoint.getId(), conflict);
        } catch (IOException persistenceFailure) {
            // The deterministic payload is still sent once, but a failed direct attempt makes
            // this session unsafe for automatic recovery and raises a severe worker alert.
            prepared = adapter.direct(checkpoint, agent.getFlowId(), sessionId, pendingToolResults);
            activeResumePersisted = false;
        }
        activeResumeEntry = prepared.entry();
        if (prepared.hasResults()) {
            // Restore the exact nodes without exposing or rebuilding any tool execution plan.
            List<JsonNode> results = new ArrayList<>();
            prepared.toolResults().forEach(result -> results.add(result.deepCopy()));
            request.setToolResults(results);
            request.setSubmissionId(prepared.entry().getSubmissionId());
        }
        request.setSubscriptionId(newId());
        return request;
    }

    private ChatRequest recoveryRequest(String mode) {
        ChatRequest request = new ChatRequest("", sessionId);
        request.setRunId(runContext.getRunId());
        request.setExecutionMode(mode);
        // Recovery must carry the original request_type (Electron assits-chat-core
        // sends request_type on resume too). Omitting it lets the backend fall back
        // to the client_type default (desktop -> agent -> hermes), which mismatches
        // the checkpoint's run mode for ask/plan runs and blocks resume.
        request.setRequestType(runContext.getRequestType());
        request.setAvailableTools(runContext.getAvailableTools());
        request.setClientMcpServers(runContext.getClientMcpServers());
        request.setRequestedSkillNames(runContext.getSkillSupply().requestedSkillNames());
        request.setClientSkillPackages(runContext.getSkillSupply().packages());
        applyClientIdentity(request);
        return request;
    }

    private void applyClientIdentity(ChatRequest request) {
        request.setClientId(agent.getClientId());
        request.setDeviceId(agent.getDeviceId());
        if (request.getClientType() == null || request.getClientType().isBlank()) {
            request.setClientType(agent.getClientType());
        }
    }

    private void prepareNewStart(ChatRequest request) {
        try {
            boolean automatic = request.getAvailableTools() == null
                    && !agent.getPluginManager().getDefinitions().isEmpty();
            boolean needsMetadata = automatic;
            if (request.getAvailableTools() != null) {
                needsMetadata = request.getAvailableTools().stream().map(tool -> tool.path("name").asText())
                        .map(agent.getPluginManager()::getDefinition)
                        .filter(java.util.Objects::nonNull)
                        .anyMatch(definition -> definition.getRequiredFeature() != null);
            }
            FlowMetadata metadata = needsMetadata ? agent.getFlowMetadata() : null;
            String mode = requestMode(request.getRequestType());
            if (automatic) {
                request.setAvailableTools(ToolCatalog.automatic(agent.getPluginManager(), metadata, mode,
                        null, agent.getPermissionPolicy()));
            } else if (request.getAvailableTools() != null) {
                request.setAvailableTools(ToolCatalog.explicit(agent.getPluginManager(), request.getAvailableTools(),
                        metadata, mode, null, agent.getPermissionPolicy()));
            }
            // Client tools bind to the model only through client_mcp_servers; available_tools
            // carries the derived c_{server}_{tool} names (Electron buildAvailableToolsList).
            // Definition objects in available_tools are silently dropped by the backend's
            // server-side MCP tool-ID selector, so both fields must be supplied together.
            if (request.getClientMcpServers() == null) {
                com.fasterxml.jackson.databind.node.ObjectNode servers =
                        ToolCatalog.clientMcpServers(request.getAvailableTools());
                if (servers.path(ToolCatalog.LOCAL_SERVER).isEmpty()) {
                    servers.remove(ToolCatalog.LOCAL_SERVER);
                }
                agent.getClientToolGroups().forEach((serverName, group) -> {
                    if (group != null && !group.isEmpty()) {
                        com.fasterxml.jackson.databind.node.ArrayNode copy = servers.putArray(serverName);
                        group.forEach(tool -> copy.add(tool == null ? null : tool.deepCopy()));
                    }
                });
                if (!servers.isEmpty()) {
                    request.setClientMcpServers(servers);
                    request.setAvailableTools(ToolCatalog.clientToolNames(servers));
                }
            }
            if (agent.getSkillSupplier() != null && request.getClientSkillPackages() == null) {
                Set<String> toolNames = request.getAvailableTools() == null ? null : request.getAvailableTools().stream()
                        .map(tool -> tool.path("name").asText()).collect(java.util.stream.Collectors.toSet());
                SkillSelection selection = new SkillSelection(request.getRequestedSkillNames(),
                        agent.getDefaultSkillNames(), true, null);
                SkillSupplySnapshot supply = agent.getSkillSupplier().supply(
                        new SkillQuery(agent.getFlowId(), sessionId, mode,
                                agent.getFlowId() + "\0" + sessionId, toolNames), selection);
                request.setClientSkillPackages(supply.packages());
                request.setRequestedSkillNames(supply.requestedSkillNames());
            }
            if (request.getClientInstructions() == null && !agent.getInstructionDirectories().isEmpty()) {
                request.setClientInstructions(
                        io.taiyiflow.sdk.core.instructions.ClientInstructionsLoader.load(
                                agent.getInstructionDirectories()));
            }
            if (agent.getExtraClientInstructions() != null) {
                request.setClientInstructions(
                        io.taiyiflow.sdk.core.instructions.ClientInstructionsLoader.append(
                                request.getClientInstructions(), agent.getExtraClientInstructions()));
            }
            io.taiyiflow.sdk.core.instructions.ClientEnvironmentHint.apply(request,
                    agent.getWorkspace() == null ? null : agent.workspaceFor(agent.getFlowId(), sessionId),
                    agent.getClientKind());
            prepareCodeMode(request);
            io.taiyiflow.sdk.core.skill.SkillPackageValidator.validate(request.getClientSkillPackages());
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to prepare first-frame tool definitions for flow "
                    + agent.getFlowId(), exception);
        }
    }

    private AgentSession startExecution(ChatRequest request, SessionState connectingState,
                                        SessionState previous, boolean notifyStart, boolean refreshProtocol,
                                        boolean preserveCompletion) {
        if (lifecycleClosed.get()) {
            throw new IllegalStateException("Session is closed");
        }
        long generation = runContext.nextRecoveryGeneration();
        state.set(connectingState);
        sessionManager.releaseStartingReservation(this);
        if (connectingState == SessionState.RESUMING || connectingState == SessionState.RESTARTING) {
            resetToolCancellation();
        }
        closeStreamResources();
        try {
            sessionManager.registerSession(this);
        } catch (RuntimeException e) {
            state.set(previous);
            throw e;
        }
        if (!preserveCompletion) {
            completionLatch = new CountDownLatch(1);
        }
        serverCloseReceived = false;
        firstEventGeneration = -1;
        terminalStreamError = null;
        // A real resume/restart supersedes the attach snapshot; its terminal close is authoritative.
        // attach() keeps the snapshot observable so its run_finished=true close is not misread DONE.
        if ("resume".equals(request.getExecutionMode()) || "restart".equals(request.getExecutionMode())) {
            runContext.consumeSnapshot();
            // GS: a real resume/restart supersedes the previous freeze observation; the resumed
            // execution's own terminal close is authoritative unless a NEW freeze arrives.
            // attach keeps the freeze observable (its run_finished=true close is subscription end).
            runContext.consumeNetworkFreeze();
        }
        if (notifyStart) {
            toolExecutionObserved = false;
        }
        fallbackUsed.set(false);
        SessionEventQueue queue = new SessionEventQueue(agent.getEventQueueCapacity());
        eventQueue = queue;
        Object identity = new Object();
        streamIdentity = identity;
        String runId = runContext.getRunId();
        watchdogArm = streamWatchdog.start(runId, generation, identity,
                () -> onStreamIdleTimeout(runId, generation, identity));
        eventTask = sessionManager.getExecutor().submit(() -> consumeEvents(queue, generation));
        if (notifyStart) {
            notifyLifecycleStart();
        }
        runningTask = sessionManager.getExecutor().submit(() -> openExecution(
                request, connectingState, generation, queue, refreshProtocol));
        if (connectingState == SessionState.RESUMING) {
            scheduleResumeEstablishTimeout(generation, identity);
        }
        return this;
    }

    /**
     * Recovery-initiated streams must produce a first event within the establishment window
     * (Electron RESUME_STREAM_TIMEOUT_MS); otherwise the intent is invalidated and AUTO recovery
     * retries with backoff. Zero disables the check.
     */
    private void scheduleResumeEstablishTimeout(long generation, Object identity) {
        Duration timeout = resumeEstablishTimeout;
        if (timeout.isZero() || timeout.isNegative()) {
            return;
        }
        sessionManager.getExecutor().submit(() -> {
            try {
                Thread.sleep(timeout.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (streamIdentity != identity || !isGenerationCurrent(generation)
                    || firstEventGeneration == generation) {
                return;
            }
            SessionEventQueue queue = eventQueue;
            if (queue != null && isActive()) {
                enqueueError(generation, queue, new java.util.concurrent.TimeoutException(
                        "Resume stream establishment timed out after " + timeout.toSeconds() + "s"));
            }
        });
    }

    void resumeEstablishTimeout(Duration timeout) {
        this.resumeEstablishTimeout = java.util.Objects.requireNonNull(timeout, "timeout");
    }

    private void openExecution(ChatRequest request, SessionState connectingState, long generation,
                               SessionEventQueue queue, boolean refreshProtocol) {
        Consumer<StreamEvent> onEvent = event -> enqueueEvent(generation, queue, event);
        Consumer<String> onClose = reason -> enqueueClose(generation, queue, reason);
        Consumer<Throwable> onError = error -> enqueueError(generation, queue, error);
        try {
            if ("attach".equals(request.getExecutionMode())) {
                replayPendingToolResults();
            }
            StreamProtocol protocol = refreshProtocol ? agent.refreshStreamProtocol() : agent.resolveStreamProtocol();
            SseStreamClient sse = null;
            StreamClient.StreamHandle handle = null;
            if (protocol == StreamProtocol.SSE) {
                sse = startSse(request, generation, onEvent, onClose, onError);
            } else {
                StreamClient client = new StreamClient(
                        agent.getBaseUrl(), agent.getAccessToken(), agent.getFlowId(), agent.getCredentialHeaders());
                Runnable fallback = agent.isSseFallbackEnabled()
                        ? () -> fallbackToSse(request, generation, queue, onEvent, onClose, onError)
                        : null;
                handle = client.stream(request, onEvent, onClose, onError, fallback);
                streamHandle = handle;
            }
            if (!isGenerationCurrent(generation)) {
                if (handle != null) {
                    handle.abort();
                }
                if (sse != null) {
                    sse.close();
                }
                return;
            }
            state.compareAndSet(connectingState, SessionState.STREAMING);
        } catch (Exception e) {
            log.error("Session {} failed to start", sessionId, e);
            enqueueError(generation, queue, e);
        }
    }

    private void replayPendingToolResults() {
        ToolResultReporter reporter = new ToolResultReporter(agent.getRestClient(), agent.getToolRuntime());
        reporter.flushNow();
        pruneAcknowledgedToolResults();
    }

    private void pruneAcknowledgedToolResults() {
        for (Map.Entry<String, ObjectNode> pending : pendingToolResults.entrySet()) {
            ObjectNode payload = pending.getValue();
            String id = ReportOutbox.idFor(ReportOutbox.Type.CLIENT_TOOL_RESULT,
                    payload.path("run_id").asText() + "\0" + payload.path("call_id").asText());
            ReportOutbox.Entry stored = agent.getToolRuntime().getReportOutbox().find(id).orElse(null);
            if (stored == null || stored.getStatus() == ReportOutbox.Status.DEAD_LETTER) {
                pendingToolResults.remove(pending.getKey(), pending.getValue());
            }
        }
    }

    @Override
    public AgentLoopControlResult pause() throws Exception {
        synchronized (executionLock) {
            SessionState previous = state.get();
            if (!isPausable(previous)) {
                throw new IllegalStateException("Session cannot be paused: " + previous);
            }
            state.set(SessionState.PAUSING);
            long generation = runContext.getRecoveryGeneration();
            try {
                AgentLoopControlResult result = agent.executionControl().pause(sessionId, runContext.getRunId());
                if (runContext.update(result, generation) && "paused".equals(result.getStatus())) {
                    finalizeUserPause();
                } else if ("pause_requested".equals(result.getStatus())) {
                    // The server accepted the request but the run is still executing. The durable
                    // pause lands at the next checkpoint; the checkpoint-created stream event (or
                    // the disconnect recovery probe) finalizes PAUSED. Stay PAUSING meanwhile so
                    // late tool results are discarded and concurrent chat() stays rejected.
                    log.debug("Pause accepted for session {} (pause_requested); awaiting checkpoint", sessionId);
                }
                return result;
            } catch (Exception e) {
                state.compareAndSet(SessionState.PAUSING, previous);
                throw e;
            }
        }
    }

    @Override
    public AgentLoopControlResult cancel() throws Exception {
        synchronized (executionLock) {
            toolCancellation.cancel();
            SessionState current = state.get();
            if (!isCancellable(current)) {
                throw new IllegalStateException("Session cannot be cancelled: " + current);
            }
            long generation = runContext.getRecoveryGeneration();
            AgentLoopControlResult result = agent.executionControl().cancel(sessionId, runContext.getRunId());
            if (runContext.update(result, generation)) {
                state.set(SessionState.CANCELLED);
                runContext.nextRecoveryGeneration();
                releaseResumeLease();
                closeLocalResources();
                notifyLifecycleInterrupt("Cancelled by user");
                agent.getPluginManager().notifySessionFinish(sessionId);
                completionLatch.countDown();
                sessionManager.detachSession(sessionId, this);
            }
            return result;
        }
    }

    @Override
    public void interrupt() {
        synchronized (executionLock) {
            interruptLocally();
        }
    }

    private void interruptLocally() {
        toolCancellation.cancel();
        SessionState current = state.get();
        if (current == SessionState.DONE || current == SessionState.ERROR
                || current == SessionState.CANCELLED || current.isFrozen()) {
            return;
        }
        log.info("Interrupting session: {}", sessionId);
        state.set(SessionState.INTERRUPTED);
        runContext.nextRecoveryGeneration();
        releaseResumeLease();
        closeLocalResources();
        notifyLifecycleInterrupt("User interrupted");
        agent.getPluginManager().notifySessionFinish(sessionId);
        completionLatch.countDown();
        sessionManager.detachSession(sessionId, this);
    }

    private void closeLocalResources() {
        approvalBroker.denyAll("Session execution was interrupted");
        closeStreamResources();
        Future<?> recovery = recoveryTask;
        if (recovery != null) {
            recovery.cancel(true);
        }
    }

    private void closeStreamResources() {
        stopStreamWatchdog();
        StreamClient.StreamHandle handle = streamHandle;
        if (handle != null) {
            handle.abort();
        }
        SseStreamClient sse = sseClient;
        if (sse != null) {
            sse.close();
        }
        streamHandle = null;
        sseClient = null;
        Future<?> streamTask = runningTask;
        if (streamTask != null) {
            streamTask.cancel(true);
        }
        Future<?> consumer = eventTask;
        if (consumer != null) {
            consumer.cancel(true);
        }
        SessionEventQueue queue = eventQueue;
        if (queue != null) {
            queue.clear();
        }
    }

    @Override
    public boolean isActive() {
        SessionState current = state.get();
        return current == SessionState.CONNECTING || current == SessionState.STREAMING
                || current == SessionState.TOOL_CALLING || current == SessionState.PAUSING
                || current == SessionState.RESUMING || current == SessionState.DISCONNECTED
                || current == SessionState.RESTARTING;
    }

    private static boolean isPausable(SessionState current) {
        return current == SessionState.CONNECTING || current == SessionState.STREAMING
                || current == SessionState.TOOL_CALLING;
    }

    private static boolean isCancellable(SessionState current) {
        return isPausable(current) || current == SessionState.PAUSING || current.isFrozen()
                || current == SessionState.RESUMING || current == SessionState.DISCONNECTED
                || current == SessionState.RESTARTING;
    }

    @Override
    public AgentSession onStream(StreamHook hook) {
        streamHooks.add(hook);
        return this;
    }

    @Override
    public AgentSession onToolExecution(ToolExecutionHook hook) {
        toolHooks.add(hook);
        return this;
    }

    @Override
    public AgentSession onPermission(PermissionHook hook) {
        permissionHooks.add(hook);
        return this;
    }

    @Override
    public AgentSession onLifecycle(SessionHook hook) {
        sessionHooks.add(hook);
        return this;
    }

    @Override
    public void await() throws InterruptedException {
        completionLatch.await();
    }

    @Override
    public boolean await(Duration timeout) throws InterruptedException {
        return completionLatch.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    @Override
    public SessionState getState() {
        return state.get();
    }

    private static String requestMode(String value) {
        return "ask".equals(value) || "plan".equals(value) || "agent".equals(value) ? value : "agent";
    }

    @Override
    public RunContext getRunContext() {
        return runContext;
    }

    TaiyiAgent getAgent() {
        return agent;
    }

    List<StreamHook> getStreamHooks() {
        List<StreamHook> all = new ArrayList<>(agent.getGlobalStreamHooks());
        all.addAll(streamHooks);
        return all;
    }

    List<ToolExecutionHook> getToolHooks() {
        List<ToolExecutionHook> all = new ArrayList<>(agent.getGlobalToolHooks());
        all.addAll(toolHooks);
        return all;
    }

    List<PermissionHook> getPermissionHooks() {
        List<PermissionHook> all = new ArrayList<>();
        all.add(agent.getPermissionHook() != null ? agent.getPermissionHook() : agent.getPermissionGate());
        all.addAll(agent.getGlobalPermissionHooks());
        all.addAll(permissionHooks);
        return all;
    }

    private void notifyLifecycleStart() {
        for (SessionHook hook : agent.getGlobalSessionHooks()) {
            try {
                hook.onStart(sessionId);
            } catch (Exception e) {
                log.warn("SessionHook.onStart failed", e);
            }
        }
        for (SessionHook hook : sessionHooks) {
            try {
                hook.onStart(sessionId);
            } catch (Exception e) {
                log.warn("SessionHook.onStart failed", e);
            }
        }
    }

    private void notifyLifecycleFinish() {
        for (SessionHook hook : sessionHooks) {
            try {
                hook.onFinish(sessionId);
            } catch (Exception e) {
                log.warn("SessionHook.onFinish failed", e);
            }
        }
        for (SessionHook hook : agent.getGlobalSessionHooks()) {
            try {
                hook.onFinish(sessionId);
            } catch (Exception e) {
                log.warn("SessionHook.onFinish failed", e);
            }
        }
    }

    void notifyLifecycleClose() {
        if (!lifecycleClosed.compareAndSet(false, true)) {
            return;
        }
        agent.getPluginManager().notifySessionClose(sessionId);
        for (SessionHook hook : sessionHooks) {
            try {
                hook.onClose(sessionId);
            } catch (Exception e) {
                log.warn("SessionHook.onClose failed", e);
            }
        }
        for (SessionHook hook : agent.getGlobalSessionHooks()) {
            try {
                hook.onClose(sessionId);
            } catch (Exception e) {
                log.warn("SessionHook.onClose failed", e);
            }
        }
    }

    private void notifyLifecycleInterrupt(String reason) {
        for (SessionHook hook : sessionHooks) {
            try {
                hook.onInterrupt(sessionId, reason);
            } catch (Exception e) {
                log.warn("SessionHook.onInterrupt failed", e);
            }
        }
        for (SessionHook hook : agent.getGlobalSessionHooks()) {
            try {
                hook.onInterrupt(sessionId, reason);
            } catch (Exception e) {
                log.warn("SessionHook.onInterrupt failed", e);
            }
        }
    }

    private void notifyStreamError(Throwable error) {
        for (StreamHook hook : getStreamHooks()) {
            try {
                hook.onError(sessionId, error);
            } catch (Exception e) {
                log.warn("StreamHook.onError failed", e);
            }
        }
    }

    private void notifyStreamClose(String reason) {
        for (StreamHook hook : getStreamHooks()) {
            try {
                hook.onClose(sessionId, reason);
            } catch (Exception e) {
                log.warn("StreamHook.onClose failed", e);
            }
        }
    }

    private void fallbackToSse(ChatRequest request, long generation, SessionEventQueue queue,
                               Consumer<StreamEvent> onEvent, Consumer<String> onClose,
                               Consumer<Throwable> onError) {
        if (!isGenerationCurrent(generation) || eventQueue != queue || !isActive()
                || !fallbackUsed.compareAndSet(false, true)) {
            return;
        }
        log.warn("WebSocket connection failed before the initial request; falling back to SSE for session {}", sessionId);
        try {
            startSse(request, generation, onEvent, onClose, onError);
        } catch (Exception e) {
            enqueueError(generation, queue, e);
        }
    }

    private SseStreamClient startSse(ChatRequest request, long generation, Consumer<StreamEvent> onEvent,
                                     Consumer<String> onClose, Consumer<Throwable> onError) {
        SseStreamClient client = new SseStreamClient(
                agent.getBaseUrl(), agent.getAccessToken(), agent.getFlowId(), agent.getCredentialHeaders());
        sseClient = client;
        client.stream(request, onEvent, onClose, onError,
                resolvedId -> updateSessionId(generation, resolvedId));
        return client;
    }

    @Override
    public AgentSession setCodeModeOverride(String override) {
        this.codeModeOverride = CodeMode.validateOverride(override);
        return this;
    }

    /** Null unless code mode is enabled for this session; "on"/"off" override the agent setting. */
    private String codeModeState() {
        if (codeModeOverride != null) {
            return codeModeOverride;
        }
        return agent.isCodeModeEnabled() ? "on" : null;
    }

    private boolean codeModeEnabled() {
        return "on".equals(codeModeState());
    }

    /**
     * Code mode supply, applied last like the other SDKs: the model's direct catalog keeps only
     * run_code and the conversation-control tools, available_tools lists every script-callable
     * name, and the code-mode instruction layer is appended. Must run after the regular supply,
     * which does not know run_code (handler-only registration).
     */
    private void prepareCodeMode(ChatRequest request) {
        boolean enabled = "agent".equals(request.getRequestType()) && codeModeEnabled();
        if (!enabled) {
            if (request.getAvailableTools() != null) {
                List<JsonNode> kept = new ArrayList<>();
                for (JsonNode item : request.getAvailableTools()) {
                    if (!CodeMode.RUN_CODE_TOOL_NAME.equals(item.path("name").asText())) {
                        kept.add(item);
                    }
                }
                request.setAvailableTools(kept);
            }
            return;
        }
        ObjectNode servers;
        if (request.getClientMcpServers() instanceof ObjectNode node) {
            servers = node.deepCopy();
        } else {
            servers = ToolCatalog.clientMcpServers(request.getAvailableTools());
            agent.getClientToolGroups().forEach((serverName, group) -> {
                if (group != null && !group.isEmpty()) {
                    ArrayNode copy = servers.putArray(serverName);
                    group.forEach(tool -> copy.add(tool == null ? null : tool.deepCopy()));
                }
            });
        }
        ArrayNode local = servers.get(ToolCatalog.LOCAL_SERVER) instanceof ArrayNode array
                ? array : servers.putArray(ToolCatalog.LOCAL_SERVER);
        for (int i = local.size() - 1; i >= 0; i--) {
            if (CodeMode.RUN_CODE_TOOL_NAME.equals(local.get(i).path("name").asText())) {
                local.remove(i);
            }
        }
        local.add(CodeMode.toolDefinition());
        Set<String> scriptNames = new java.util.TreeSet<>(CodeMode.availableTools(servers));
        List<JsonNode> supply = new ArrayList<>();
        for (String name : scriptNames) {
            supply.add(JsonNodeFactory.instance.textNode(name));
        }
        for (JsonNode item : request.getAvailableTools() == null ? List.<JsonNode>of() : request.getAvailableTools()) {
            String name = item.isTextual() ? item.asText() : item.path("name").asText(null);
            if (name == null || (!scriptNames.contains(name) && !scriptNames.contains("c_local_" + name))) {
                supply.add(item);
            }
        }
        request.setAvailableTools(supply);
        ObjectNode filtered = CodeMode.filterDirectTools(servers);
        request.setClientMcpServers(filtered);
        List<JsonNode> serverTools = discoverServerTools(request, scriptNames);
        request.setClientInstructions(CodeMode.appendInstructions(request.getClientInstructions(),
                CodeMode.instructions(request.getParentId() != null, serverTools, servers)));
    }

    private static List<String> textList(JsonNode array) {
        if (array == null || !array.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : array) {
            if (item.isTextual()) {
                values.add(item.asText());
            }
        }
        return values;
    }

    private List<JsonNode> discoverServerTools(ChatRequest request, Set<String> scriptNames) {
        try {
            return new CodeModeToolClient(agent.getRestClient()).listTools(agent.getFlowId(), sessionId,
                    request.getClientType(), new ArrayList<>(scriptNames),
                    textList(request.getKnowledgeScopes()), textList(request.getKnowledgeDocs()));
        } catch (Exception e) {
            log.warn("Code mode server tool discovery failed for session {}: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    private void consumeEvents(SessionEventQueue queue, long generation) {
        ToolDispatcher dispatcher = new ToolDispatcher(
                agent.getPluginManager(), getToolHooks(), getPermissionHooks(),
                agent.getPermissionTimeout(), approvalBroker, agent.getToolRuntime());
        ToolResultReporter resultReporter = new ToolResultReporter(agent.getRestClient(), agent.getToolRuntime());
        try {
            while (true) {
                SessionEventQueue.Item item = queue.take();
                if (!isGenerationCurrent(generation) || eventQueue != queue) {
                    return;
                }
                if (item.event() != null) {
                    handleStreamEvent(generation, item.event(), dispatcher, resultReporter);
                } else if (item.error() != null) {
                    handleStreamError(generation, item.error());
                } else {
                    handleStreamClose(generation, item.closeReason());
                }
                if (item.isTerminal()) {
                    if (state.get().isFrozen()) {
                        // A tool-suspend freeze keeps unfinished calls alive: tool events that
                        // arrived between the freeze and the terminal close must still execute
                        // and report (late results stay reportable). Drain them before exiting.
                        SessionEventQueue.Item pending;
                        while ((pending = queue.poll()) != null) {
                            StreamEvent event = pending.event();
                            if (event != null
                                    && (event.isClientTool() || event.isMcpTool() || event.isBuiltIn())) {
                                handleClientToolEvent(generation, event, dispatcher, resultReporter);
                            }
                        }
                    }
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            handleStreamError(generation, e);
        }
    }

    private void enqueueEvent(long generation, SessionEventQueue queue, StreamEvent event) {
        if (!isGenerationCurrent(generation) || eventQueue != queue) {
            return;
        }
        firstEventGeneration = generation;
        onStreamActivity();
        try {
            queue.event(event);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void enqueueClose(long generation, SessionEventQueue queue, String reason) {
        if (!isGenerationCurrent(generation) || eventQueue != queue) {
            return;
        }
        try {
            queue.close(reason);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void enqueueError(long generation, SessionEventQueue queue, Throwable error) {
        if (!isGenerationCurrent(generation) || eventQueue != queue) {
            return;
        }
        try {
            queue.error(error);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void onStreamActivity() {
        renewResumeLease();
        StreamIdleWatchdog.Arm arm = watchdogArm;
        if (arm != null) {
            streamWatchdog.activity(arm, () -> onStreamIdleTimeout(
                    arm.runId(), arm.recoveryGeneration(), arm.handleIdentity()));
        }
    }

    private void onStreamToolStarted() {
        StreamIdleWatchdog.Arm arm = watchdogArm;
        if (arm != null) {
            streamWatchdog.toolStarted(arm, () -> onStreamIdleTimeout(
                    arm.runId(), arm.recoveryGeneration(), arm.handleIdentity()));
        }
    }

    private void onStreamToolFinished() {
        StreamIdleWatchdog.Arm arm = watchdogArm;
        if (arm != null) {
            streamWatchdog.toolFinished(arm, () -> onStreamIdleTimeout(
                    arm.runId(), arm.recoveryGeneration(), arm.handleIdentity()));
        }
    }

    private void onStreamIdleTimeout(String runId, long generation, Object identity) {
        if (streamIdentity != identity || !isGenerationCurrent(generation)
                || !java.util.Objects.equals(runContext.getRunId(), runId)) {
            return;
        }
        SessionEventQueue queue = eventQueue;
        if (queue != null && isActive()) {
            enqueueError(generation, queue,
                    new java.util.concurrent.TimeoutException("Stream idle watchdog timed out"));
        }
    }

    private void stopStreamWatchdog() {
        StreamIdleWatchdog.Arm arm = watchdogArm;
        watchdogArm = null;
        streamIdentity = null;
        if (arm != null) {
            streamWatchdog.stop(arm);
        }
    }

    private boolean isGenerationCurrent(long generation) {
        return runContext.getRecoveryGeneration() == generation;
    }

    private void updateSessionId(long generation, String resolvedSessionId) {
        if (!isGenerationCurrent(generation) || resolvedSessionId == null || resolvedSessionId.isBlank()
                || resolvedSessionId.equals(sessionId)) {
            return;
        }
        sessionManager.updateSessionId(sessionId, resolvedSessionId, this);
        sessionId = resolvedSessionId;
    }

    private void handleStreamClose(long generation, String reason) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        if (!serverCloseReceived) {
            failResumeSubmission(new IOException("resume-stream-ended-before-acknowledgement"));
        }
        SessionState current = state.get();
        if (current == SessionState.INTERRUPTED || current == SessionState.CANCELLED
                || current.isFrozen()
                || current == SessionState.DISCONNECTED || current == SessionState.DONE
                || current == SessionState.ERROR) {
            return;
        }
        if (current == SessionState.PAUSING && serverCloseReceived) {
            // The server ends the stream at the pause checkpoint even when the checkpoint-created
            // event was missed (cross-instance publish failure). The control request was already
            // accepted, so the durable pause is confirmed by this close: finalize PAUSED instead
            // of misreading it as normal completion.
            finalizeUserPause();
            return;
        }
        if (serverCloseReceived && runContext.hasOutstandingSuspensions()) {
            // Missed-event fallback: the checkpoint-created event may be lost (cross-instance
            // publish failure), but tool_call_status / agent_loop_waiting already proved the run
            // is frozen waiting for external results. Never misread this close as DONE.
            finalizeToolSuspend();
            return;
        }
        if (serverCloseReceived && runContext.hasSeenToolSuspendCheckpoint()) {
            // D-AT-RESUME-RACE-2: the tool_suspend checkpoint was observed on THIS stream, but
            // the backfill's resolving tool_call_status may never arrive before the terminal
            // close (the backend bridge is best-effort: a full origin buffer evicts it, and a
            // fast backfill can settle the checkpoint before the origin loop drains). The
            // suspension set is then empty and the close would misread DONE — the deferred
            // platform resume notification is acked ignored_stale and the ready checkpoint
            // strands forever. A checkpoint seen waiting on this stream is a durable freeze
            // fact: settle WAITING; the platform resume notification (or the worker's waiting
            // reconciliation) owns the wake-up. A ready checkpoint observed on this stream
            // cleared the flag in RunContext, so a genuinely finished run still settles DONE.
            finalizeToolSuspend();
            return;
        }
        if (serverCloseReceived && runContext.isSnapshotResumable()) {
            // Attach to a network-frozen run: the run_snapshot proved run_status=ready with a
            // ready auto-resumable checkpoint, and the attach stream closes with run_finished=true
            // merely because the subscription ended (the producer loop is not executing). The
            // model has NOT continued — only an explicit resume(checkpoint) drives it forward.
            // Settle DISCONNECTED (recoverable) instead of a false DONE so the caller/worker can
            // discover the checkpoint and resume; AUTO recovery resumes it directly.
            beginDisconnect(generation, "attach-snapshot-resumable", null);
            return;
        }
        if (serverCloseReceived && runContext.isNetworkFreezeSeen()
                && !LicenseExpiredException.isLicenseCode(terminalErrorType())) {
            // GS: server-initiated network freeze (graceful shutdown). The freeze fact outranks
            // run_finished=true on the close (attach subscription end / cross-instance replay):
            // the run is frozen at a resumable checkpoint, NOT completed. User pause / cancel /
            // tool_suspend keep their precedence above; a license terminal error still fails
            // recovery (renewal required, never auto-resumed). Other residual stream errors do
            // not mask the durable freeze fact — the checkpoint probe decides recoverability.
            // Settle DISCONNECTED so AUTO recovery / the worker recovery round resumes from the
            // checkpoint without replaying the start.
            beginDisconnect(generation, "network-freeze", null);
            return;
        }
        log.info("Session {} stream closed: {}", sessionId, reason);
        if (terminalStreamError != null) {
            failRecovery(generation, terminalStreamError);
            return;
        }
        if (!serverCloseReceived) {
            LicenseExpiredException license = LicenseExpiredException.fromCloseReason(reason);
            if (license != null) {
                failRecovery(generation, license);
            } else if (isNonRecoverableClose(reason)) {
                failRecovery(generation, new IllegalStateException(reason));
            } else {
                beginDisconnect(generation, reason, null);
            }
            return;
        }
        completeDone(generation, reason);
    }

    private void handleStreamError(long generation, Throwable error) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        failResumeSubmission(error);
        SessionState current = state.get();
        if (current == SessionState.INTERRUPTED || current == SessionState.CANCELLED
                || current.isFrozen()
                || current == SessionState.DISCONNECTED || current == SessionState.DONE
                || current == SessionState.ERROR) {
            return;
        }
        log.error("Session {} stream error", sessionId, error);
        if (isNonRecoverable(error)) {
            failRecovery(generation, asLicenseError(error));
        } else {
            beginDisconnect(generation, null, error);
        }
    }

    private void beginDisconnect(long generation, String closeReason, Throwable error) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        SessionState current = state.get();
        if (current.isFrozen()
                || current == SessionState.INTERRUPTED || current == SessionState.CANCELLED
                || current == SessionState.DONE || current == SessionState.ERROR
                || !state.compareAndSet(current, SessionState.DISCONNECTED)) {
            return;
        }
        // GS: one freeze fact drives exactly one disconnect settlement; a later freeze on the
        // resumed execution re-arms the marker via RunContext.update.
        runContext.consumeNetworkFreeze();
        noteDrainingRetryAfter(error);
        releaseResumeLease();
        stopStreamWatchdog();
        StreamClient.StreamHandle handle = streamHandle;
        if (handle != null) {
            handle.abort();
        }
        SseStreamClient sse = sseClient;
        if (sse != null) {
            sse.close();
        }
        streamHandle = null;
        sseClient = null;
        if (error != null) {
            notifyStreamError(error);
        } else {
            notifyStreamClose(closeReason);
        }
        if (agent.getRecoveryPolicy() == RecoveryPolicy.AUTO
                && agent.getToolRuntime().isAutomaticRecoverySafe(sessionId)) {
            recoveryTask = sessionManager.getExecutor().submit(() -> recover(generation, error));
        } else if (agent.getRecoveryPolicy() == RecoveryPolicy.AUTO) {
            failRecovery(generation, new IllegalStateException(
                    "Automatic recovery is unsafe after an unpersisted tool result report failure"));
        } else {
            completionLatch.countDown();
        }
    }

    private void recover(long disconnectedGeneration, Throwable disconnectCause) {
        Throwable lastError = disconnectCause;
        for (int attempt = 1; attempt <= agent.getRecoveryMaxAttempts(); attempt++) {
            if (!recoveryBackoff(attempt)) {
                return;
            }
            synchronized (executionLock) {
                if (!isGenerationCurrent(disconnectedGeneration) || state.get() != SessionState.DISCONNECTED) {
                    return;
                }
            }
            // Blocking recovery probes run outside executionLock so pause()/cancel()/chat() and the
            // stream event thread are never stalled behind recovery REST round-trips. The decision
            // phase re-checks the generation/state guard before acting on these (possibly stale) results.
            List<ResumableCheckpoint> checkpoints = null;
            JsonNode session = null;
            boolean sessionMissing = false;
            Exception probeError = null;
            try {
                agent.refreshStreamProtocol();
                checkpoints = agent.executionControl().listResumable(agent.getFlowId(), sessionId);
                try {
                    session = agent.sessions().get(agent.getFlowId(), sessionId);
                } catch (RestClient.RestException e) {
                    if (e.getStatusCode() != 404) {
                        throw e;
                    }
                    sessionMissing = true;
                }
            } catch (Exception e) {
                probeError = e;
            }
            synchronized (executionLock) {
                if (!isGenerationCurrent(disconnectedGeneration) || state.get() != SessionState.DISCONNECTED) {
                    return;
                }
                if (probeError != null) {
                    lastError = probeError;
                    noteDrainingRetryAfter(probeError);
                    if (isNonRecoverable(probeError)) {
                        failRecovery(disconnectedGeneration, probeError);
                        return;
                    }
                    log.warn("Recovery attempt {} failed for session {}: {}", attempt, sessionId, probeError.getMessage());
                    continue;
                }
                try {
                    ResumableCheckpoint checkpoint = selectCheckpoint(checkpoints);
                    if (isUsableCheckpoint(checkpoint)) {
                        if (checkpoint.isRequiresUserResume()) {
                            runContext.update(checkpoint, disconnectedGeneration);
                            pauseForUser(disconnectedGeneration);
                        } else if (isWaitingCheckpoint(checkpoint)) {
                            // Still waiting for external tool results: never resume or replay;
                            // the platform drives the wake-up once the checkpoint becomes ready.
                            runContext.update(checkpoint, disconnectedGeneration);
                            finalizeToolSuspend();
                        } else {
                            holdResumeLease(checkpoint.getId());
                            try {
                                runContext.update(checkpoint, disconnectedGeneration);
                                startExecution(buildResumeRequest(checkpoint), SessionState.RESUMING,
                                        SessionState.DISCONNECTED, false, false, true);
                            } catch (Exception e) {
                                releaseResumeLease();
                                throw e;
                            }
                        }
                        return;
                    }

                    String runStatus = text(session, "run_status");
                    if ("waiting".equals(runStatus) && runContext.hasOutstandingSuspensions()) {
                        // Waiting checkpoints are not listed by /checkpoints/resumable; the
                        // session run_status plus observed suspensions prove the durable freeze.
                        finalizeToolSuspend();
                        return;
                    }
                    if (runContext.getRunId() == null && session != null
                            && (session.path("executing").asBoolean(false)
                            || ACTIVE_RUN_STATUSES.contains(runStatus))) {
                        runContext.adoptExecution(text(session, "executing_run_id"),
                                text(session, "execution_attempt_id"), disconnectedGeneration);
                    }
                    if (isOriginalRunActive(session)) {
                        startExecution(buildAttachRequest(text(session, "execution_attempt_id")),
                                SessionState.RESUMING, SessionState.DISCONNECTED, false, false, true);
                        return;
                    }
                    if (COMPLETED_RUN_STATUSES.contains(runStatus)) {
                        completeDone(disconnectedGeneration, "Run completed on server");
                        return;
                    }
                    if ("cancelled".equals(runStatus) || "cancel_requested".equals(runStatus)) {
                        state.set(SessionState.CANCELLED);
                        runContext.nextRecoveryGeneration();
                        releaseResumeLease();
                        notifyLifecycleInterrupt("Cancelled on server");
                        agent.getPluginManager().notifySessionFinish(sessionId);
                        completionLatch.countDown();
                        sessionManager.detachSession(sessionId, this);
                        return;
                    }

                    boolean checkpointLost = checkpoint != null && "expired".equals(checkpoint.getStatus());
                    boolean executionLost = sessionMissing || FAILED_RUN_STATUSES.contains(runStatus) || checkpointLost;
                    if (executionLost && canRestart(checkpoint)) {
                        restartAfterExecutionLoss(disconnectedGeneration, sessionMissing);
                        return;
                    }
                    if (executionLost && !agent.isAutoRestartOnExecutionLoss()) {
                        throw new IllegalStateException("Server execution is no longer recoverable");
                    }
                    lastError = new IllegalStateException("Server execution state is not yet recoverable: " + runStatus);
                } catch (Exception e) {
                    lastError = e;
                    if (isNonRecoverable(e)) {
                        failRecovery(disconnectedGeneration, e);
                        return;
                    }
                    log.warn("Recovery attempt {} failed for session {}: {}", attempt, sessionId, e.getMessage());
                }
            }
        }
        failRecovery(disconnectedGeneration, new IllegalStateException(
                "Recovery attempts exhausted", lastError));
    }

    private boolean recoveryBackoff(int attempt) {
        Duration min = agent.getRecoveryMinBackoff();
        Duration max = agent.getRecoveryMaxBackoff();
        double factor = Math.pow(2, attempt - 1);
        long baseMillis = Math.max(1, (long) Math.min(max.toMillis(), min.toMillis() * factor));
        long delay = ThreadLocalRandom.current().nextLong(Math.max(1, baseMillis / 2), baseMillis + 1);
        // GS/D3: retry_after from the freeze event / 503 server_draining is a lower-bound hint
        // only — it never shortens the client's own bounded backoff nor changes the attempt
        // budget, and stays capped by recoveryMaxBackoff.
        Integer hintSeconds = runContext.getRetryAfterHintSeconds();
        if (hintSeconds != null) {
            delay = Math.max(delay, Math.min(max.toMillis(), hintSeconds * 1000L));
        }
        try {
            Thread.sleep(delay);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Machine error type of the residual terminal stream error, or null. */
    private String terminalErrorType() {
        Throwable error = terminalStreamError;
        return error instanceof LicenseExpiredException license ? license.getCode() : null;
    }

    /** Extract a retry_after hint from a draining rejection (HTTP 503 type=server_draining). */
    private void noteDrainingRetryAfter(Throwable error) {
        Throwable current = error instanceof CompletionException && error.getCause() != null
                ? error.getCause() : error;
        if (!(current instanceof RestClient.RestException rest) || rest.getStatusCode() != 503) {
            return;
        }
        JsonNode detail = rest.getDetail();
        if (detail == null || !detail.isObject()) {
            return;
        }
        JsonNode retryAfter = detail.get("retry_after");
        if (retryAfter != null && retryAfter.isNumber() && retryAfter.canConvertToInt()
                && retryAfter.intValue() >= 0) {
            runContext.noteRetryAfterHint(retryAfter.intValue());
        }
    }

    private boolean isOriginalRunActive(JsonNode session) {
        if (session == null || runContext.getRunId() == null) {
            return false;
        }
        String executingRunId = text(session, "executing_run_id");
        if (!runContext.getRunId().equals(executingRunId)) {
            return false;
        }
        return session.path("executing").asBoolean(false)
                || ACTIVE_RUN_STATUSES.contains(text(session, "run_status"));
    }

    private static boolean isUsableCheckpoint(ResumableCheckpoint checkpoint) {
        if (checkpoint == null || checkpoint.getStatus() == null) {
            return false;
        }
        return Set.of("ready", "paused", "waiting").contains(checkpoint.getStatus());
    }

    /**
     * A checkpoint still waiting for external tool results must not be resumed: the backend
     * resume path answers such attempts with agent_loop_waiting + close, and replaying suspend
     * declarations or submitting results blindly is forbidden (state unknown, no replay).
     */
    private static boolean isWaitingCheckpoint(ResumableCheckpoint checkpoint) {
        return "waiting".equals(checkpoint.getStatus())
                || !checkpoint.getWaitingCallIds().isEmpty()
                || !checkpoint.getUncertainCallIds().isEmpty();
    }

    private boolean canRestart(ResumableCheckpoint checkpoint) {
        if (!agent.isAutoRestartOnExecutionLoss() || runContext.getLastInputValue() == null
                || toolExecutionObserved || !agent.getToolRuntime().isAutomaticRecoverySafe(sessionId)) {
            return false;
        }
        return checkpoint == null || (checkpoint.getWaitingCallIds().isEmpty()
                && !checkpoint.hasUncertainSideEffects());
    }

    private void restartAfterExecutionLoss(long generation, boolean sessionMissing) throws Exception {
        releaseResumeLease();
        if (sessionMissing) {
            String previousSessionId = sessionId;
            String resolvedSessionId = agent.sessions().createSessionId();
            sessionManager.updateSessionId(previousSessionId, resolvedSessionId, this);
            sessionId = resolvedSessionId;
            log.warn("Session {} was lost; restarting as session {}", previousSessionId, resolvedSessionId);
        }
        ChatRequest request = new ChatRequest(runContext.getLastInputValue(), sessionId);
        request.setTweaks(runContext.getLastTweaks());
        request.setInputFiles(runContext.getLastInputFiles());
        request.setRequestType(runContext.getRequestType());
        request.copyOptionsFrom(runContext.getOptionsSnapshot());
        request.setAvailableTools(runContext.getAvailableTools());
        request.setClientMcpServers(runContext.getClientMcpServers());
        request.setRequestedSkillNames(runContext.getSkillSupply().requestedSkillNames());
        request.setClientSkillPackages(runContext.getSkillSupply().packages());
        agent.applyRequestDefaults(request);
        if (agent.getFlowAdapter() != null) {
            agent.getFlowAdapter().customize(request);
        }
        applyClientIdentity(request);
        request.setExecutionMode("start");
        prepareNewStart(request);
        request.setRunId(newId());
        // Fresh run: no upstream message exists, so message_id must stay unset.
        request.setMessageId(null);
        request.setSubscriptionId(newId());
        pendingToolResults.clear();
        runContext.begin(request);
        startExecution(request, SessionState.RESTARTING, SessionState.DISCONNECTED, false, false, true);
    }

    private void pauseForUser(long generation) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        state.set(SessionState.PAUSED);
        releaseResumeLease();
        approvalBroker.denyAll("Execution requires user resume");
        notifyStreamClose("Execution requires user resume");
        completionLatch.countDown();
        sessionManager.detachSession(sessionId, this);
    }

    /**
     * Finalize a user pause once the server confirms the durable checkpoint (status "paused"
     * from the control response, or the checkpoint-created stream event after "pause_requested").
     * Must be called under executionLock. Unfinished calls are marked cancelled by the server at
     * the pause checkpoint; in-flight tools must stop and their late results must not be reported.
     */
    private void finalizeUserPause() {
        state.set(SessionState.PAUSED);
        toolCancellation.cancel();
        closeLocalResources();
        finalizeFrozen("Paused");
    }

    /**
     * Finalize a tool-suspend freeze (checkpoint pause_reason=tool_suspend, status waiting).
     * Must be called under executionLock. Unlike a user pause the server keeps unfinished calls
     * alive: in-flight tools are NOT cancelled, the result report channel stays usable for late
     * results, and the platform drives the wake-up once external results make the checkpoint
     * ready. Only the (already server-closed) stream resources are torn down.
     * <p>
     * The event loop is intentionally NOT cancelled here: the server may still deliver tool
     * events after the freeze event on the same stream (unfinished calls stay alive), and those
     * late events must still execute and report. The loop exits on its own at the terminal
     * close/error item, which handleStreamClose/handleStreamError early-return for WAITING.
     */
    private void finalizeToolSuspend() {
        state.set(SessionState.WAITING);
        stopStreamWatchdog();
        closeTransportOnly();
        finalizeFrozen("Waiting for external tool results");
    }

    /**
     * Tear down only the transport (stream handle / SSE client / reader task) without touching
     * the event queue or the event-loop task, so events already buffered or still arriving can
     * be consumed. Used by the tool-suspend freeze where late tool events remain legitimate.
     */
    private void closeTransportOnly() {
        StreamClient.StreamHandle handle = streamHandle;
        if (handle != null) {
            handle.abort();
        }
        SseStreamClient sse = sseClient;
        if (sse != null) {
            sse.close();
        }
        streamHandle = null;
        sseClient = null;
        Future<?> streamTask = runningTask;
        if (streamTask != null) {
            streamTask.cancel(true);
        }
    }

    /** Shared tail of the durable frozen transitions (PAUSED / WAITING). */
    private void finalizeFrozen(String reason) {
        releaseResumeLease();
        notifyStreamClose(reason);
        completionLatch.countDown();
        sessionManager.detachSession(sessionId, this);
    }

    private void completeDone(long generation, String reason) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        state.set(SessionState.DONE);
        releaseResumeLease();
        stopStreamWatchdog();
        pendingToolResults.clear();
        notifyStreamClose(reason);
        notifyLifecycleFinish();
        agent.getPluginManager().notifySessionFinish(sessionId);
        completionLatch.countDown();
        sessionManager.detachSession(sessionId, this);
    }

    private void failRecovery(long generation, Throwable error) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        state.set(SessionState.ERROR);
        releaseResumeLease();
        stopStreamWatchdog();
        approvalBroker.denyAll("Session execution failed");
        notifyStreamError(error);
        completionLatch.countDown();
        sessionManager.detachSession(sessionId, this);
    }

    private static boolean isNonRecoverableClose(String reason) {
        return reason != null && (reason.startsWith("Authentication failed")
                || reason.startsWith("Permission, quota")
                || reason.startsWith("Flow not found")
                || reason.startsWith("Invalid WebSocket")
                || reason.startsWith("First frame timeout"));
    }

    private static boolean isNonRecoverable(Throwable error) {
        Throwable current = error;
        if (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        if (current instanceof RestClient.RestException rest) {
            return switch (rest.getStatusCode()) {
                case 400, 401, 403, 404, 402, 422 -> true;
                default -> false;
            };
        }
        String message = current.getMessage();
        return message != null && (message.contains("SSE request failed: 400")
                || message.contains("SSE request failed: 401")
                || message.contains("SSE request failed: 403")
                || message.contains("SSE request failed: 404")
                || message.contains("SSE request failed: 422"));
    }

    /** Surface a license-derived HTTP 403 (REST/SSE) as the distinct terminal type; other errors pass through. */
    private static Throwable asLicenseError(Throwable error) {
        Throwable current = error instanceof CompletionException && error.getCause() != null
                ? error.getCause() : error;
        if (current instanceof RestClient.RestException rest) {
            String detail = rest.getDetailCode();
            if (LicenseExpiredException.isLicenseDetail(detail)) {
                return new LicenseExpiredException(LicenseExpiredException.ERROR_CODE, detail);
            }
        }
        return error;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private void acknowledgeResumeSubmission() {
        ReportOutbox.Entry entry = activeResumeEntry;
        if (entry == null) {
            return;
        }
        activeResumeEntry = null;
        if (activeResumePersisted) {
            try {
                new CheckpointToolResultsAdapter(agent.getToolRuntime().getReportOutbox()).accepted(entry);
            } catch (IOException exception) {
                log.warn("Unable to clean acknowledged checkpoint submission {}", entry.getId());
            }
        }
    }

    private void failResumeSubmission(Throwable error) {
        ReportOutbox.Entry entry = activeResumeEntry;
        if (entry == null) {
            return;
        }
        activeResumeEntry = null;
        if (!activeResumePersisted) {
            agent.getToolRuntime().reportFailure(ReportAlert.directResumeFailed(
                    ReportOutbox.Type.CHECKPOINT_TOOL_RESULTS, agent.getFlowId(), sessionId,
                    entry.getRunId(), entry.getCheckpointId()));
            return;
        }
        try {
            Exception exception = error instanceof Exception value ? value : new IOException("resume-report-failed");
            new CheckpointToolResultsAdapter(agent.getToolRuntime().getReportOutbox()).failed(entry, exception);
        } catch (Exception storageFailure) {
            log.warn("Unable to update checkpoint submission {}", entry.getId());
        }
    }

    /** Restart compensation entry point: loads a checkpoint and only submits its stored final results. */
    public void recoverReport(ReportOutbox.Entry entry) {
        synchronized (executionLock) {
            if (state.get() != SessionState.IDLE) {
                return;
            }
            long generation = runContext.nextRecoveryGeneration();
            runContext.adoptExecution(entry.getRunId(), null, generation);
            state.set(SessionState.RESUMING);
            completionLatch = new CountDownLatch(1);
            sessionManager.registerSession(this);
            recoveryTask = sessionManager.getExecutor().submit(() -> recoverStoredReport(generation, entry));
        }
    }

    private void recoverStoredReport(long generation, ReportOutbox.Entry entry) {
        try {
            List<ResumableCheckpoint> checkpoints = agent.executionControl()
                    .listResumable(agent.getFlowId(), sessionId);
            ResumableCheckpoint checkpoint = checkpoints.stream()
                    .filter(candidate -> entry.getCheckpointId().equals(candidate.getId()))
                    .findFirst().orElse(null);
            if (checkpoint == null) {
                io.taiyiflow.sdk.core.report.PlatformResultReconciler.Verdict verdict =
                        new io.taiyiflow.sdk.core.report.PlatformResultReconciler(agent.toolCallRecords(),
                                agent.suspendedToolCalls())
                                .classifyCheckpointPayload(entry.getPayload(), entry.getFlowId(),
                                        sessionId, entry.getRunId());
                if (verdict != io.taiyiflow.sdk.core.report.PlatformResultReconciler.Verdict.UNKNOWN) {
                    // Platform already holds every final result (or pause-frozen them): close, never replay.
                    agent.getToolRuntime().getReportOutbox().delete(entry.getId());
                    state.set(SessionState.DONE);
                    agent.getPluginManager().notifySessionFinish(sessionId);
                    completionLatch.countDown();
                    sessionManager.detachSession(sessionId, this);
                    return;
                }
                agent.getToolRuntime().getReportOutbox().markDeadLetter(
                        entry.getId(), "checkpoint-not-resumable");
                throw new IllegalStateException("Checkpoint is not resumable: " + entry.getCheckpointId());
            }
            synchronized (executionLock) {
                if (!isGenerationCurrent(generation)) {
                    return;
                }
                // Preparation performs identity/version/waiting/uncertain reconciliation before I/O.
                new CheckpointToolResultsAdapter(agent.getToolRuntime().getReportOutbox())
                        .reconcile(entry, checkpoint, agent.getFlowId(), sessionId, agent.toolCallRecords(),
                                agent.suspendedToolCalls());
                if (agent.getToolRuntime().getReportOutbox().find(entry.getId()).isEmpty()) {
                    state.set(SessionState.DONE);
                    agent.getPluginManager().notifySessionFinish(sessionId);
                    completionLatch.countDown();
                    sessionManager.detachSession(sessionId, this);
                    return;
                }
                runContext.update(checkpoint, generation);
                holdResumeLease(checkpoint.getId());
                try {
                    startExecution(buildResumeRequest(checkpoint), SessionState.RESUMING,
                            SessionState.RESUMING, false, true, true);
                } catch (RuntimeException e) {
                    releaseResumeLease();
                    throw e;
                }
            }
        } catch (Exception exception) {
            failRecovery(generation, exception);
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }

    private void handleStreamEvent(long generation, StreamEvent event, ToolDispatcher dispatcher,
                                   ToolResultReporter resultReporter) {
        if (!isGenerationCurrent(generation)) {
            return;
        }
        acknowledgeResumeSubmission();
        runContext.update(event);
        if (event.isClose()) {
            serverCloseReceived = true;
        }
        for (StreamHook hook : getStreamHooks()) {
            try {
                hook.onEvent(sessionId, event);
            } catch (Exception e) {
                log.warn("StreamHook.onEvent failed", e);
            }
        }

        if (event.isToolSuspendCheckpoint()) {
            synchronized (executionLock) {
                SessionState current = state.get();
                if (current != SessionState.WAITING && current != SessionState.PAUSED
                        && current != SessionState.CANCELLED && current != SessionState.INTERRUPTED) {
                    // 工具挂起冻结：服务端保留其余在途调用，不取消本地工具、保留迟到结果回传通道
                    finalizeToolSuspend();
                }
            }
            return;
        }
        if (event.isAgentLoopWaiting()) {
            synchronized (executionLock) {
                SessionState current = state.get();
                if (current != SessionState.WAITING && current != SessionState.PAUSED
                        && current != SessionState.CANCELLED && current != SessionState.INTERRUPTED) {
                    // resume 触达仍在等待外部结果的检查点：服务端随后 close，落 WAITING 而非 DONE
                    finalizeToolSuspend();
                }
            }
            return;
        }
        if (event.isToolCallStatus()) {
            notifyToolCallStatus(event);
        }
        if (event.isUserPauseCheckpoint()) {
            synchronized (executionLock) {
                SessionState current = state.get();
                if (current == SessionState.PAUSING) {
                    // pause() 已受理（pause_requested），服务端检查点在此落地：终态化 PAUSED
                    runContext.update(event);
                    finalizeUserPause();
                } else if (current != SessionState.PAUSED && current != SessionState.WAITING
                        && current != SessionState.CANCELLED && current != SessionState.INTERRUPTED) {
                    // 观察端/远端发起的暂停：服务端在暂停检查点把未完成的调用标记为取消
                    toolCancellation.cancel();
                    pauseForUser(generation);
                }
            }
            return;
        }
        if (event.isMessage()) {
            String text = event.getMessageText();
            if (text != null) {
                for (StreamHook hook : getStreamHooks()) {
                    try {
                        hook.onChunk(sessionId, text);
                    } catch (Exception e) {
                        log.warn("StreamHook.onChunk failed", e);
                    }
                }
            }
        } else if (event.isClientTool() || event.isMcpTool() || event.isBuiltIn()) {
            handleClientToolEvent(generation, event, dispatcher, resultReporter);
        } else if (event.isError()) {
            String errorMsg = event.getErrorMessage();
            String errorType = event.getErrorType();
            if (LicenseExpiredException.isLicenseCode(errorType)) {
                terminalStreamError = new LicenseExpiredException(errorType,
                        errorMsg != null ? errorMsg : LicenseExpiredException.EXPIRED_DETAIL);
            } else {
                terminalStreamError = new RuntimeException(
                        "Agent error: " + (errorMsg != null ? errorMsg : "Unknown error"));
            }
        }
    }

    private void notifyToolCallStatus(StreamEvent event) {
        ToolCallStatus status = event.getToolCallStatus();
        if (status == null) {
            return;
        }
        for (StreamHook hook : getStreamHooks()) {
            try {
                hook.onToolCallStatus(sessionId, status);
            } catch (Exception e) {
                log.warn("StreamHook.onToolCallStatus failed", e);
            }
        }
    }

    private void handleClientToolEvent(long generation, StreamEvent event, ToolDispatcher dispatcher,
                                       ToolResultReporter resultReporter) {
        SessionState current = state.get();
        if (current == SessionState.PAUSING || current == SessionState.PAUSED
                || current == SessionState.CANCELLED || current == SessionState.INTERRUPTED) {
            return;
        }
        // WAITING 不在此列：tool_suspend 冻结保留其余在途调用，新到/迟到的工具事件仍执行并回传。
        // 冻结期间不改写状态（WAITING 是持久事实，不能被 TOOL_CALLING→STREAMING 覆盖）。
        boolean frozen = current.isFrozen();
        if (!frozen) {
            state.set(SessionState.TOOL_CALLING);
        }
        toolExecutionObserved = true;
        onStreamToolStarted();
        try {
            ToolCall call = ClientToolCallParser.parse(event, agent.getFlowId(), sessionId);
            java.util.concurrent.atomic.AtomicReference<ToolExecutionContext> contextRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            ToolExecutionContext context = ToolExecutionContext.builder(agent.getFlowId(), sessionId)
                    .runId(call.getRunId())
                    .taskId(call.getId())
                    .messageId(call.getMessageId())
                    .workspace(agent.getWorkspace() == null ? null : agent.workspaceFor(agent.getFlowId(), sessionId))
                    .requestMode(requestMode(runContext.getRequestType()))
                    .capabilities(runContext.getCapabilities())
                    .cancellation(toolCancellation)
                    .subCallDispatcher(sub -> dispatcher.dispatchSubCall(contextRef.get(), sub))
                    .build();
            contextRef.set(context);
            ToolResult result = dispatcher.dispatch(context, call);
            // Late results after abort/pause must not drive a terminated run; the server marks
            // unfinished calls cancelled at its cancel/pause checkpoint. WAITING is exempt:
            // a tool-suspend freeze keeps unfinished calls alive and late results reportable.
            SessionState afterDispatch = state.get();
            if (!isGenerationCurrent(generation) || toolCancellation.isCancellationRequested()
                    || afterDispatch == SessionState.PAUSING || afterDispatch == SessionState.PAUSED
                    || afterDispatch == SessionState.CANCELLED || afterDispatch == SessionState.INTERRUPTED) {
                log.debug("Discarding late tool result for call {} in session {}", call.getId(), sessionId);
                return;
            }
            ObjectNode payload = ToolResultReporter.buildPayload(call, result);
            pendingToolResults.put(call.getId(), payload);
            ClientToolResultAdapter.Result reported = resultReporter.reportPersisted(payload);
            if (reported.terminal()) {
                pendingToolResults.remove(call.getId());
            }
            if (reported.outcome() != ClientToolResultAdapter.Outcome.REPORTED) {
                throw new ToolResultReporter.ToolResultReportException(call.getId(), reported.error());
            }
        } catch (Exception e) {
            notifyStreamError(e);
        } finally {
            onStreamToolFinished();
            if (!state.compareAndSet(SessionState.TOOL_CALLING, SessionState.STREAMING)
                    && state.get() == SessionState.TOOL_CALLING) {
                // The stream was already closed/frozen while this tool was still running:
                // settle the durable state instead of leaving TOOL_CALLING behind.
                synchronized (executionLock) {
                    if (state.get() == SessionState.TOOL_CALLING) {
                        settleAfterStreamClose();
                    }
                }
            }
        }
    }

    /**
     * Settle the state when the stream ended while a tool was still executing. Mirrors the
     * close-handler precedence: server close + accepted pause → PAUSED; server close +
     * outstanding suspensions → WAITING (late results stay reportable); otherwise delegate
     * to the normal close handling. Must be called under executionLock.
     */
    private void settleAfterStreamClose() {
        if (serverCloseReceived && state.get() == SessionState.PAUSING) {
            finalizeUserPause();
        } else if (serverCloseReceived && (runContext.hasOutstandingSuspensions()
                || runContext.hasSeenToolSuspendCheckpoint())) {
            finalizeToolSuspend();
        } else {
            handleStreamClose(runContext.getRecoveryGeneration(), "stream-closed-during-tool-execution");
        }
    }
}
