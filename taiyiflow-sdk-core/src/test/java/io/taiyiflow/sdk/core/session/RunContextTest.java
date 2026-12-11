package io.taiyiflow.sdk.core.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.transport.envelope.AgentLoopControlResult;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.ResumableCheckpoint;
import io.taiyiflow.sdk.transport.envelope.StreamEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RunContextTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void retainsRequestTemplateAndStreamExecutionIdentity() throws Exception {
        ChatRequest request = new ChatRequest("hello", "session-1");
        request.setTweaks(Map.of("node", mapper.createObjectNode().put("value", 1)));
        request.setInputFiles(List.of("/tmp/input.txt"));
        request.setRequestType("agent");
        RunContext context = new RunContext();

        context.begin(request);
        ((ObjectNode) request.getTweaks().get("node")).put("value", 2);
        context.update(new StreamEvent("message", mapper.readTree("""
                {"chunk":"ok","run_id":"run-1","execution_attempt_id":"attempt-1",
                 "event_id":"event-1","checkpoint_id":"checkpoint-1","checkpoint_version":2}
                """)));

        assertEquals("hello", context.getLastInputValue());
        assertEquals("agent", context.getRequestType());
        assertEquals(List.of("/tmp/input.txt"), context.getLastInputFiles());
        assertEquals(1, context.getLastTweaks().get("node").required("value").asInt());
        assertEquals("run-1", context.getRunId());
        assertEquals("attempt-1", context.getExecutionAttemptId());
        assertEquals("event-1", context.getAfterEventId());
        assertEquals("checkpoint-1", context.getCheckpointId());
        assertEquals(2, context.getCheckpointVersion());
        assertTrue(context.isPersisted());
    }

    @Test
    void ignoresEventsFromAnotherRun() throws Exception {
        RunContext context = new RunContext();
        ChatRequest request = new ChatRequest("hello", "session-1");
        request.setRunId("run-current");
        context.begin(request);

        context.update(new StreamEvent("message", mapper.readTree("""
                {"run_id":"run-old","event_id":"event-old"}
                """)));

        assertEquals("run-current", context.getRunId());
        assertNull(context.getAfterEventId());
    }

    @Test
    void staleControlAndCheckpointResponsesCannotAdvanceContext() {
        RunContext context = new RunContext();
        long generation = context.nextRecoveryGeneration();
        AgentLoopControlResult control = new AgentLoopControlResult();
        control.setRunId("run-control");
        control.setCheckpointId("checkpoint-control");
        ResumableCheckpoint checkpoint = new ResumableCheckpoint();
        checkpoint.setRunId("run-checkpoint");
        checkpoint.setId("checkpoint-1");
        checkpoint.setVersion(4);

        context.nextRecoveryGeneration();

        assertFalse(context.update(control, generation));
        assertFalse(context.update(checkpoint, generation));
        assertNull(context.getRunId());
        assertNull(context.getCheckpointId());
        assertTrue(context.update(control, context.getRecoveryGeneration()));
        assertEquals("run-control", context.getRunId());
        assertTrue(context.update(checkpoint, context.getRecoveryGeneration()));
        assertEquals(4, context.getCheckpointVersion());
        assertTrue(context.isPersisted());
    }

    // ---- TS-B: waiting/uncertain call tracking (missed-checkpoint-event fallback) ----

    private RunContext startedContext() {
        RunContext context = new RunContext();
        ChatRequest request = new ChatRequest("hello", "session-1");
        request.setRunId("run-1");
        context.begin(request);
        return context;
    }

    private StreamEvent toolCallStatus(String callId, String status) throws Exception {
        return new StreamEvent("message", mapper.readTree(
                "{\"name\":\"tool_call_status\",\"run_id\":\"run-1\",\"tool_call\":"
                        + "{\"call_id\":\"" + callId + "\",\"status\":\"" + status + "\"}}"));
    }

    @Test
    void tracksSuspendedCallsFromToolCallStatus() throws Exception {
        RunContext context = startedContext();
        assertFalse(context.hasOutstandingSuspensions());

        context.update(toolCallStatus("c-1", "waiting"));
        context.update(toolCallStatus("c-2", "uncertain"));

        assertEquals(List.of("c-1"), context.getWaitingCallIds());
        assertEquals(List.of("c-2"), context.getUncertainCallIds());
        assertTrue(context.hasOutstandingSuspensions());
    }

    @Test
    void resolvedStatusRemovesOutstandingSuspension() throws Exception {
        RunContext context = startedContext();
        context.update(toolCallStatus("c-1", "waiting"));
        context.update(toolCallStatus("c-1", "success"));
        assertFalse(context.hasOutstandingSuspensions());
        assertEquals(List.of(), context.getWaitingCallIds());

        context.update(toolCallStatus("c-2", "uncertain"));
        context.update(toolCallStatus("c-2", "error"));
        assertFalse(context.hasOutstandingSuspensions());
    }

    @Test
    void agentLoopWaitingReplacesCallIdSets() throws Exception {
        RunContext context = startedContext();
        context.update(toolCallStatus("c-old", "waiting"));

        context.update(new StreamEvent("message", mapper.readTree(
                "{\"name\":\"agent_loop_waiting\",\"run_id\":\"run-1\",\"checkpoint_id\":\"cp-1\","
                        + "\"run_status\":\"waiting\",\"waiting_call_ids\":[\"c-1\",\"c-2\"],"
                        + "\"uncertain_call_ids\":[\"c-3\"]}")));

        assertEquals(List.of("c-1", "c-2"), context.getWaitingCallIds());
        assertEquals(List.of("c-3"), context.getUncertainCallIds());
        assertEquals("cp-1", context.getCheckpointId());
    }

    @Test
    void eventsFromAnotherRunDoNotPolluteSuspensions() throws Exception {
        RunContext context = startedContext();
        context.update(new StreamEvent("message", mapper.readTree(
                "{\"name\":\"tool_call_status\",\"run_id\":\"run-other\",\"tool_call\":"
                        + "{\"call_id\":\"c-x\",\"status\":\"waiting\"}}")));
        assertFalse(context.hasOutstandingSuspensions());
    }

    @Test
    void beginResetsSuspensions() throws Exception {
        RunContext context = startedContext();
        context.update(toolCallStatus("c-1", "waiting"));
        assertTrue(context.hasOutstandingSuspensions());

        ChatRequest next = new ChatRequest("again", "session-1");
        next.setRunId("run-2");
        context.begin(next);
        assertFalse(context.hasOutstandingSuspensions());
        assertEquals(List.of(), context.getWaitingCallIds());
        assertEquals(List.of(), context.getUncertainCallIds());
    }

    // ---- D-AT-RESUME-RACE: tool_suspend 检查点同步挂起集合 ----

    private StreamEvent toolSuspendCheckpoint(String checkpointStatus, String waitingCallIdsJson) throws Exception {
        return new StreamEvent("message", mapper.readTree(
                "{\"name\":\"agent_loop_checkpoint_created\",\"run_id\":\"run-1\",\"checkpoint_id\":\"cp-ts\","
                        + "\"checkpoint_status\":\"" + checkpointStatus + "\",\"pause_reason\":\"tool_suspend\","
                        + "\"requires_user_resume\":false,\"waiting_call_ids\":" + waitingCallIdsJson + "}"));
    }

    @Test
    void readyToolSuspendCheckpointClearsStaleWaitingCalls() throws Exception {
        RunContext context = startedContext();
        // waiting 状态观察播种挂起集合（冻结前）
        context.update(toolCallStatus("c-1", "waiting"));
        assertTrue(context.hasOutstandingSuspensions());

        // 外部回填成功后 ready 检查点是权威「已无挂起」：必须清除陈旧集合，
        // 否则恢复流的终态 close 会被误判为仍在等待外部结果（误落 WAITING 而非 DONE）
        context.update(toolSuspendCheckpoint("ready", "[\"c-1\"]"));
        assertFalse(context.hasOutstandingSuspensions());
        assertEquals(List.of(), context.getWaitingCallIds());
        assertEquals("cp-ts", context.getCheckpointId());
    }

    @Test
    void waitingToolSuspendCheckpointSeedsSuspensions() throws Exception {
        RunContext context = startedContext();
        context.update(toolSuspendCheckpoint("waiting", "[\"c-1\",\"c-2\"]"));
        assertEquals(List.of("c-1", "c-2"), context.getWaitingCallIds());
        assertTrue(context.hasOutstandingSuspensions());
    }

    @Test
    void readyResumableCheckpointClearsStaleWaitingCalls() throws Exception {
        RunContext context = startedContext();
        context.update(toolCallStatus("c-1", "waiting"));
        assertTrue(context.hasOutstandingSuspensions());

        ResumableCheckpoint checkpoint = new ResumableCheckpoint();
        checkpoint.setRunId("run-1");
        checkpoint.setId("cp-ready");
        checkpoint.setVersion(3);
        checkpoint.setStatus("ready");
        checkpoint.setWaitingCallIds(List.of());
        assertTrue(context.update(checkpoint, context.getRecoveryGeneration()));

        assertFalse(context.hasOutstandingSuspensions());
        assertEquals(List.of(), context.getWaitingCallIds());
    }

    private StreamEvent runSnapshot(String runStatus, String checkpointJson) throws Exception {
        return new StreamEvent("message", mapper.readTree(
                "{\"name\":\"run_snapshot\",\"run_id\":\"run-1\",\"run_status\":\"" + runStatus
                        + "\",\"checkpoint\":" + checkpointJson + "}"));
    }

    @Test
    void readySnapshotWithResumableCheckpointIsRecoverableNotDone() throws Exception {
        RunContext context = startedContext();
        assertFalse(context.isSnapshotResumable());

        context.update(runSnapshot("ready",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"resume_stage\":\"request_model\","
                        + "\"waiting_call_ids\":[],\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));

        assertTrue(context.isSnapshotResumable());
        assertEquals("cp-1", context.getCheckpointId());
        assertEquals(1, context.getCheckpointVersion());
    }

    @Test
    void snapshotNotResumableWhenRunStillRunning() throws Exception {
        RunContext context = startedContext();
        context.update(runSnapshot("running",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"waiting_call_ids\":[],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));
        assertFalse(context.isSnapshotResumable());
    }

    @Test
    void snapshotNotResumableWhenCheckpointStillWaiting() throws Exception {
        RunContext context = startedContext();
        context.update(runSnapshot("ready",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"waiting\",\"waiting_call_ids\":[\"c-1\"],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));
        assertFalse(context.isSnapshotResumable());
    }

    @Test
    void snapshotNotResumableWhenUserResumeRequired() throws Exception {
        RunContext context = startedContext();
        context.update(runSnapshot("ready",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"waiting_call_ids\":[],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":true}"));
        assertFalse(context.isSnapshotResumable());
    }

    @Test
    void snapshotWithoutCheckpointIsNotResumable() throws Exception {
        RunContext context = startedContext();
        context.update(runSnapshot("ready", "null"));
        assertFalse(context.isSnapshotResumable());
    }

    @Test
    void consumeSnapshotMakesResumedCloseAuthoritative() throws Exception {
        RunContext context = startedContext();
        context.update(runSnapshot("ready",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"waiting_call_ids\":[],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));
        assertTrue(context.isSnapshotResumable());

        context.consumeSnapshot();
        assertFalse(context.isSnapshotResumable());
    }

    @Test
    void freshSnapshotSupersedesConsumedOne() throws Exception {
        // D-AI2-CONSUMED (Python 17.8 parity): resume consumed the earlier snapshot, then the
        // stream dropped and AUTO re-attached; the attach replays a fresh frozen ready snapshot.
        // The new observation must be resumable again, not blocked by the stale consumed flag.
        RunContext context = startedContext();
        String readyCheckpoint = "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"waiting_call_ids\":[],"
                + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}";
        context.update(runSnapshot("ready", readyCheckpoint));
        context.consumeSnapshot();
        assertFalse(context.isSnapshotResumable());

        context.update(runSnapshot("ready", readyCheckpoint));
        assertTrue(context.isSnapshotResumable());
    }

    @Test
    void freshNonResumableSnapshotStillNotResumableAfterConsumedReset() throws Exception {
        // The reset only reopens observation; it must not make a running/waiting run resumable.
        RunContext context = startedContext();
        context.update(runSnapshot("ready",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"waiting_call_ids\":[],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));
        context.consumeSnapshot();

        context.update(runSnapshot("running",
                "{\"id\":\"cp-2\",\"version\":2,\"status\":\"ready\",\"waiting_call_ids\":[],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));
        assertFalse(context.isSnapshotResumable());
    }

    @Test
    void beginResetsSnapshot() throws Exception {
        RunContext context = startedContext();
        context.update(runSnapshot("ready",
                "{\"id\":\"cp-1\",\"version\":1,\"status\":\"ready\",\"waiting_call_ids\":[],"
                        + "\"uncertain_call_ids\":[],\"requires_user_resume\":false}"));
        assertTrue(context.isSnapshotResumable());

        ChatRequest next = new ChatRequest("again", "session-1");
        next.setRunId("run-2");
        context.begin(next);
        assertFalse(context.isSnapshotResumable());
    }

    // ---- GS-B: server-initiated network freeze marker ----

    private StreamEvent networkFreezeRequested(String runId) throws Exception {
        return new StreamEvent("message", mapper.readTree(
                "{\"name\":\"agent_loop_network_freeze_requested\",\"run_id\":\"" + runId + "\","
                        + "\"run_status\":\"network_freezing\",\"pause_reason\":\"network\","
                        + "\"requires_user_resume\":false,\"retry_after\":1}"));
    }

    private StreamEvent networkCheckpoint(String runId) throws Exception {
        return new StreamEvent("message", mapper.readTree(
                "{\"name\":\"agent_loop_checkpoint_created\",\"run_id\":\"" + runId + "\","
                        + "\"checkpoint_id\":\"cp-n1\",\"checkpoint_status\":\"ready\","
                        + "\"pause_reason\":\"network\",\"requires_user_resume\":false}"));
    }

    @Test
    void freezeRequestedEventArmsMarkerAndRetryHint() throws Exception {
        RunContext context = startedContext();
        assertFalse(context.isNetworkFreezeSeen());

        context.update(networkFreezeRequested("run-1"));

        assertTrue(context.isNetworkFreezeSeen());
        assertEquals(1, context.getRetryAfterHintSeconds());
    }

    @Test
    void networkCheckpointAloneArmsMarkerWhenFreezeEventLost() throws Exception {
        RunContext context = startedContext();
        context.update(networkCheckpoint("run-1"));
        assertTrue(context.isNetworkFreezeSeen());
        assertEquals("cp-n1", context.getCheckpointId());
    }

    @Test
    void freezeEventsFromAnotherRunDoNotArmMarker() throws Exception {
        RunContext context = startedContext();
        context.update(networkFreezeRequested("run-other"));
        context.update(networkCheckpoint("run-other"));
        assertFalse(context.isNetworkFreezeSeen());
    }

    @Test
    void userPauseCheckpointNeverArmsFreezeMarker() throws Exception {
        RunContext context = startedContext();
        context.update(new StreamEvent("message", mapper.readTree(
                "{\"name\":\"agent_loop_checkpoint_created\",\"run_id\":\"run-1\","
                        + "\"checkpoint_status\":\"paused\",\"pause_reason\":\"user\","
                        + "\"requires_user_resume\":true}")));
        assertFalse(context.isNetworkFreezeSeen());
    }

    @Test
    void consumeFreezeDrivesOneSettlementAndLaterFreezeRearms() throws Exception {
        RunContext context = startedContext();
        context.update(networkFreezeRequested("run-1"));
        context.update(networkCheckpoint("run-1"));
        assertTrue(context.isNetworkFreezeSeen());

        context.consumeNetworkFreeze();
        assertFalse(context.isNetworkFreezeSeen());

        context.update(networkFreezeRequested("run-1"));
        assertTrue(context.isNetworkFreezeSeen());
    }

    @Test
    void beginResetsFreezeMarkerAndRetryHint() throws Exception {
        RunContext context = startedContext();
        context.update(networkFreezeRequested("run-1"));
        assertTrue(context.isNetworkFreezeSeen());

        ChatRequest next = new ChatRequest("again", "session-1");
        next.setRunId("run-2");
        context.begin(next);
        assertFalse(context.isNetworkFreezeSeen());
        assertNull(context.getRetryAfterHintSeconds());
    }

    @Test
    void drainingRetryHintRecordedAndInvalidValuesIgnored() {
        RunContext context = startedContext();
        context.noteRetryAfterHint(3);
        assertEquals(3, context.getRetryAfterHintSeconds());
        context.noteRetryAfterHint(-1);
        context.noteRetryAfterHint(null);
        assertEquals(3, context.getRetryAfterHintSeconds());
    }
}
