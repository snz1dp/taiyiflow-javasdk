package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.core.skill.SkillSupplySnapshot;
import io.taiyiflow.sdk.core.subtask.SubtaskCapabilitySnapshot;
import io.taiyiflow.sdk.transport.envelope.AgentLoopControlResult;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.ResumableCheckpoint;
import io.taiyiflow.sdk.transport.envelope.StreamEvent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;

public class RunContext {

    private String runId;
    private String checkpointId;
    private Integer checkpointVersion;
    private String afterEventId;
    private String executionAttemptId;
    private String lastInputValue;
    private Map<String, JsonNode> lastTweaks = Map.of();
    private List<String> lastInputFiles = List.of();
    private String requestType;
    private SubtaskCapabilitySnapshot capabilities = SubtaskCapabilitySnapshot.empty();
    private List<JsonNode> availableTools;
    private JsonNode clientMcpServers;
    private SkillSupplySnapshot skillSupply = SkillSupplySnapshot.empty();
    private ChatRequest optionsSnapshot;
    private long recoveryGeneration;
    private boolean persisted;
    // Calls observed as explicitly suspended (tool_call_status status=waiting) or listed by an
    // agent_loop_waiting event; used as the missed-checkpoint-event fallback at stream close.
    private final Set<String> waitingCallIds = new LinkedHashSet<>();
    private final Set<String> uncertainCallIds = new LinkedHashSet<>();
    // D-AT-RESUME-RACE-2: a tool_suspend checkpoint event observed WAITING on this stream is a
    // durable freeze fact even when the resolving tool_call_status never arrives before the
    // terminal close (the backend origin bridge is best-effort). Cleared when a ready
    // tool_suspend checkpoint is observed on this stream (backfill landed, run may finish).
    private boolean toolSuspendCheckpointSeen;
    // Authoritative run state from the attach run_snapshot: a run frozen at a resumable
    // checkpoint reports run_status=ready with a ready checkpoint even though the attach
    // stream closes with run_finished=true. The close handler must not misread that as DONE.
    private String snapshotRunStatus;
    private boolean snapshotCheckpointResumable;
    // The run_snapshot is an attach-time observation. Once a resume(checkpoint) begins it is
    // stale: the resumed run's own terminal close must finalize DONE, not re-trigger the
    // attach-snapshot DISCONNECTED fallback. Cleared when a new execution begins or when a
    // fresh run_snapshot arrives (new observation supersedes the consumed one, D-AI2-CONSUMED).
    private boolean snapshotConsumed;
    // Server-initiated network freeze (graceful shutdown): proven by an
    // agent_loop_network_freeze_requested event or a network checkpoint with explicit
    // requires_user_resume=false. The freeze fact outranks a run_finished=true close (attach
    // subscription end / replay): the run is frozen, NOT done. Cleared when a new execution
    // begins (begin) and consumed once the freeze drove a DISCONNECTED settlement, so one
    // freeze drives exactly one disconnect decision; a later freeze re-arms it.
    private boolean networkFreezeSeen;
    // retry_after seconds hint from the latest freeze event / draining rejection; only a
    // lower bound for the client's own bounded recovery backoff, never a retry-count change.
    private Integer retryAfterHintSeconds;

    public synchronized void begin(ChatRequest request) {
        runId = request.getRunId();
        checkpointId = request.getCheckpointId();
        checkpointVersion = request.getCheckpointVersion();
        afterEventId = request.getAfterEventId();
        executionAttemptId = request.getExecutionAttemptId();
        lastInputValue = request.getInputValue();
        lastTweaks = copyTweaks(request.getTweaks());
        lastInputFiles = request.getInputFiles() == null ? List.of() : List.copyOf(request.getInputFiles());
        requestType = request.getRequestType();
        capabilities = SubtaskCapabilitySnapshot.fromChatRequest(request);
        availableTools = request.getAvailableTools() == null ? null : request.getAvailableTools().stream()
                .<JsonNode>map(JsonNode::deepCopy).toList();
        clientMcpServers = request.getClientMcpServers() == null ? null : request.getClientMcpServers().deepCopy();
        skillSupply = new SkillSupplySnapshot(request.getClientSkillPackages(), request.getRequestedSkillNames(), List.of());
        optionsSnapshot = new ChatRequest();
        optionsSnapshot.copyOptionsFrom(request);
        persisted = false;
        waitingCallIds.clear();
        uncertainCallIds.clear();
        toolSuspendCheckpointSeen = false;
        snapshotRunStatus = null;
        snapshotCheckpointResumable = false;
        snapshotConsumed = false;
        networkFreezeSeen = false;
        retryAfterHintSeconds = null;
    }

    public synchronized void update(StreamEvent event) {
        JsonNode data = event == null ? null : event.getData();
        if (data == null || !data.isObject()) {
            return;
        }
        String eventRunId = text(data, "run_id");
        if (runId != null && eventRunId != null && !runId.equals(eventRunId)) {
            return;
        }
        if (eventRunId != null) {
            runId = eventRunId;
        }
        String attemptId = text(data, "execution_attempt_id");
        if (attemptId != null) {
            executionAttemptId = attemptId;
        }
        String eventId = text(data, "event_id");
        if (eventId != null) {
            afterEventId = eventId;
            persisted = true;
        }
        String eventCheckpointId = text(data, "checkpoint_id");
        if (eventCheckpointId != null) {
            checkpointId = eventCheckpointId;
        }
        JsonNode version = data.get("checkpoint_version");
        if (version != null && version.canConvertToInt()) {
            checkpointVersion = version.intValue();
        }
        if (event.isNetworkFreezeRequested() || event.isNetworkResumableCheckpoint()) {
            // GS: the freeze fact is recorded regardless of event order (freeze before/after
            // checkpoint, or checkpoint alone when the freeze event was lost). A user pause
            // checkpoint never reaches here (isNetworkResumableCheckpoint excludes it).
            networkFreezeSeen = true;
            Integer hint = event.getRetryAfterSeconds();
            if (hint != null) {
                retryAfterHintSeconds = hint;
            }
        }
        if (event.isToolCallStatus()) {
            JsonNode toolCall = data.get("tool_call");
            if (toolCall != null && toolCall.isObject()) {
                String callId = text(toolCall, "call_id");
                String status = text(toolCall, "status");
                if (callId != null) {
                    if ("waiting".equals(status)) {
                        waitingCallIds.add(callId);
                    } else if ("uncertain".equals(status)) {
                        uncertainCallIds.add(callId);
                    } else if (status != null) {
                        // Any other status (success/error/cancelled/...) resolves the wait.
                        waitingCallIds.remove(callId);
                        uncertainCallIds.remove(callId);
                    }
                }
            }
        } else if (event.isAgentLoopWaiting()) {
            replaceIds(waitingCallIds, data.get("waiting_call_ids"));
            replaceIds(uncertainCallIds, data.get("uncertain_call_ids"));
        } else if (event.isToolSuspendCheckpoint()) {
            // D-AT-RESUME-RACE: a checkpoint-created event is the authoritative suspension
            // set for this run. A ready tool_suspend checkpoint (backfill landed, empty
            // waiting/uncertain arrays) clears stale waiting ids observed earlier on the
            // stream — otherwise the resumed run's terminal close misreads the stale set
            // as outstanding suspensions and missettles WAITING instead of DONE. A waiting
            // checkpoint seeds the ids so the missed-event close fallback stays correct
            // even when no tool_call_status was ever observed. Missing arrays (older
            // backend) keep the observed set untouched.
            if ("ready".equals(event.getCheckpointStatus())) {
                waitingCallIds.clear();
                uncertainCallIds.clear();
                toolSuspendCheckpointSeen = false;
            } else {
                replaceIds(waitingCallIds, data.get("waiting_call_ids"));
                replaceIds(uncertainCallIds, data.get("uncertain_call_ids"));
                if ("waiting".equals(event.getCheckpointStatus())) {
                    toolSuspendCheckpointSeen = true;
                }
            }
        } else if (event.isRunSnapshot()) {
            // D-AI2-CONSUMED: a fresh snapshot is a new attach observation and supersedes any
            // consumed one. Without this reset, a stale consumed=true (set when an earlier
            // resume began) would make a later attach's frozen ready snapshot read as
            // non-resumable and missettle DONE. Python SDK 17.8 parity.
            snapshotConsumed = false;
            snapshotRunStatus = event.getRunStatus();
            JsonNode checkpoint = event.getSnapshotCheckpoint();
            snapshotCheckpointResumable = checkpoint != null
                    && "ready".equals(text(checkpoint, "status"))
                    && !checkpoint.path("requires_user_resume").asBoolean(false)
                    && isEmptyArray(checkpoint.get("waiting_call_ids"))
                    && isEmptyArray(checkpoint.get("uncertain_call_ids"));
            if (checkpoint != null) {
                String snapshotCheckpointId = text(checkpoint, "id");
                if (snapshotCheckpointId != null) {
                    checkpointId = snapshotCheckpointId;
                }
                JsonNode snapshotVersion = checkpoint.get("version");
                if (snapshotVersion != null && snapshotVersion.canConvertToInt()) {
                    checkpointVersion = snapshotVersion.intValue();
                }
            }
        }
    }

    private static boolean isEmptyArray(JsonNode array) {
        return array == null || !array.isArray() || array.isEmpty();
    }

    /**
     * True when the attach run_snapshot proved the run is frozen at a ready, auto-resumable
     * checkpoint (run_status=ready). The attach stream's run_finished=true close only means the
     * subscription ended; the model still needs an explicit resume(checkpoint) to continue.
     */
    public synchronized boolean isSnapshotResumable() {
        return snapshotCheckpointResumable && "ready".equals(snapshotRunStatus) && !snapshotConsumed;
    }

    /** Mark the attach snapshot consumed: a resume has begun, so its terminal close is authoritative. */
    public synchronized void consumeSnapshot() {
        snapshotConsumed = true;
    }

    /**
     * True when a server-initiated network freeze was observed for this run and has not yet
     * driven a disconnect settlement. Outranks a run_finished=true close: the run is frozen
     * at a resumable checkpoint, not completed.
     */
    public synchronized boolean isNetworkFreezeSeen() {
        return networkFreezeSeen;
    }

    /** Consume the freeze fact: it drove one DISCONNECTED settlement; a later freeze re-arms it. */
    public synchronized void consumeNetworkFreeze() {
        networkFreezeSeen = false;
    }

    /** Latest retry_after seconds hint (freeze event / draining rejection), or null. */
    public synchronized Integer getRetryAfterHintSeconds() {
        return retryAfterHintSeconds;
    }

    /** Record a retry_after hint from a draining rejection (HTTP 503 server_draining). */
    public synchronized void noteRetryAfterHint(Integer seconds) {
        if (seconds != null && seconds >= 0) {
            retryAfterHintSeconds = seconds;
        }
    }

    private static void replaceIds(Set<String> target, JsonNode array) {
        if (array == null || !array.isArray()) {
            return;
        }
        target.clear();
        for (JsonNode item : array) {
            if (item.isTextual() && !item.asText().isBlank()) {
                target.add(item.asText());
            }
        }
    }

    /** Calls observed as explicitly suspended and not yet resolved by a later status event. */
    public synchronized List<String> getWaitingCallIds() {
        return List.copyOf(waitingCallIds);
    }

    /** Calls whose side effects may have happened but whose result is unknown. */
    public synchronized List<String> getUncertainCallIds() {
        return List.copyOf(uncertainCallIds);
    }

    /** True when any suspended/uncertain call is still outstanding for this run. */
    public synchronized boolean hasOutstandingSuspensions() {
        return !waitingCallIds.isEmpty() || !uncertainCallIds.isEmpty();
    }

    /**
     * D-AT-RESUME-RACE-2: a waiting tool_suspend checkpoint was observed on this stream and no
     * ready checkpoint superseded it. The close handler settles WAITING on this fact even when
     * the suspension id set is already empty (the resolving tool_call_status was lost to the
     * best-effort origin bridge), so the platform resume notification still finds an adoptable
     * session instead of a false DONE.
     */
    public synchronized boolean hasSeenToolSuspendCheckpoint() {
        return toolSuspendCheckpointSeen;
    }

    /**
     * Restart reconciliation of a platform-confirmed waiting freeze: the run identity and the
     * waiting call ids come from a trusted platform query (tool-calls/waiting), not from a
     * replayed local declaration. Only valid while no run identity is known locally.
     */
    public synchronized boolean adoptWaitingRun(String runId, List<String> waitingCallIds) {
        if (this.runId != null || runId == null || runId.isBlank()) {
            return false;
        }
        this.runId = runId;
        this.waitingCallIds.clear();
        if (waitingCallIds != null) {
            for (String callId : waitingCallIds) {
                if (callId != null && !callId.isBlank()) {
                    this.waitingCallIds.add(callId);
                }
            }
        }
        return true;
    }

    public synchronized boolean update(AgentLoopControlResult result, long expectedGeneration) {
        if (recoveryGeneration != expectedGeneration) {
            return false;
        }
        if (result.getRunId() != null) {
            runId = result.getRunId();
        }
        if (result.getCheckpointId() != null) {
            checkpointId = result.getCheckpointId();
        }
        return true;
    }

    public synchronized boolean adoptExecution(String runId, String executionAttemptId, long expectedGeneration) {
        if (recoveryGeneration != expectedGeneration || runId == null
                || (this.runId != null && !this.runId.equals(runId))) {
            return false;
        }
        this.runId = runId;
        if (executionAttemptId != null) {
            this.executionAttemptId = executionAttemptId;
        }
        return true;
    }

    public synchronized boolean update(ResumableCheckpoint checkpoint, long expectedGeneration) {
        if (recoveryGeneration != expectedGeneration) {
            return false;
        }
        runId = checkpoint.getRunId();
        checkpointId = checkpoint.getId();
        checkpointVersion = checkpoint.getVersion();
        persisted = true;
        // D-AT-RESUME-RACE: the platform checkpoint is the authoritative suspension set.
        // A ready checkpoint (external results backfilled) clears stale waiting ids
        // observed on the earlier stream — otherwise the resumed run's terminal close
        // misreads them as outstanding suspensions and missettles WAITING instead of DONE.
        if ("ready".equals(checkpoint.getStatus())) {
            waitingCallIds.clear();
            uncertainCallIds.clear();
            // D-AT-RESUME-RACE-2: resuming from a ready checkpoint supersedes the earlier
            // waiting observation — the resumed run's own terminal close is a genuine finish
            // (DONE), not another freeze. Without this reset the seen-waiting flag would
            // missettle the resumed run WAITING forever.
            toolSuspendCheckpointSeen = false;
        } else {
            waitingCallIds.clear();
            if (checkpoint.getWaitingCallIds() != null) {
                waitingCallIds.addAll(checkpoint.getWaitingCallIds());
            }
            uncertainCallIds.clear();
            if (checkpoint.getUncertainCallIds() != null) {
                uncertainCallIds.addAll(checkpoint.getUncertainCallIds());
            }
        }
        return true;
    }

    public synchronized long nextRecoveryGeneration() {
        return ++recoveryGeneration;
    }

    public synchronized String getRunId() {
        return runId;
    }

    public synchronized String getCheckpointId() {
        return checkpointId;
    }

    public synchronized Integer getCheckpointVersion() {
        return checkpointVersion;
    }

    public synchronized String getAfterEventId() {
        return afterEventId;
    }

    public synchronized String getExecutionAttemptId() {
        return executionAttemptId;
    }

    public synchronized String getLastInputValue() {
        return lastInputValue;
    }

    public synchronized Map<String, JsonNode> getLastTweaks() {
        return copyTweaks(lastTweaks);
    }

    public synchronized List<String> getLastInputFiles() {
        return lastInputFiles;
    }

    public synchronized String getRequestType() {
        return requestType;
    }

    public synchronized SubtaskCapabilitySnapshot getCapabilities() {
        return capabilities;
    }

    public synchronized List<JsonNode> getAvailableTools() {
        return availableTools == null ? null : availableTools.stream().<JsonNode>map(JsonNode::deepCopy).toList();
    }

    public synchronized JsonNode getClientMcpServers() {
        return clientMcpServers == null ? null : clientMcpServers.deepCopy();
    }

    public synchronized SkillSupplySnapshot getSkillSupply() {
        return skillSupply;
    }

    public synchronized ChatRequest getOptionsSnapshot() {
        ChatRequest copy = new ChatRequest();
        if (optionsSnapshot != null) {
            copy.copyOptionsFrom(optionsSnapshot);
        }
        return copy;
    }

    public synchronized long getRecoveryGeneration() {
        return recoveryGeneration;
    }

    public synchronized boolean isPersisted() {
        return persisted;
    }

    private static Map<String, JsonNode> copyTweaks(Map<String, JsonNode> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, JsonNode> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(key, value == null ? null : value.deepCopy()));
        return Collections.unmodifiableMap(copy);
    }

    private static String text(JsonNode data, String field) {
        JsonNode value = data.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
