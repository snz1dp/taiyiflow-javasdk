package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Field-by-field comparison against the backend serializer
 * {@code serialize_agent_loop_tool_call} (services/agent_loop/events.py) and
 * {@code ApprovalTally.as_dict} (services/agent_loop/approval.py).
 */
class ToolCallStatusTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** Mirrors every key emitted by serialize_agent_loop_tool_call plus approval_tally. */
    private static final String FULL_JSON = "{"
            + "\"id\":\"rec-1\",\"call_id\":\"c-1\",\"call_index\":0,\"call_type\":\"client_tool\","
            + "\"message_id\":\"m-1\",\"flow_id\":\"f-1\",\"session_id\":\"s-1\",\"run_id\":\"r-1\","
            + "\"tool_execution_id\":\"te-1\",\"execution_attempt_id\":\"a-1\","
            + "\"tool_type\":\"client_tool\",\"tool_id\":\"t-1\",\"tool_name\":\"approve_me\","
            + "\"arguments\":{\"path\":\"/tmp/x\"},\"status\":\"waiting\",\"action\":\"suspend\","
            + "\"attempt_no\":1,\"via_client\":true,\"device_type\":\"desktop\","
            + "\"server_name\":\"builtin\",\"wait_reason\":\"tool_suspend\","
            + "\"origin_wait_deadline\":\"2026-11-30T12:00:00+08:00\","
            + "\"result\":null,\"error_message\":null,"
            + "\"suspend_metadata\":{\"correlation_id\":\"corr-1\",\"approvers\":[\"u-1\",\"u-2\"],"
            + "\"approval\":{\"mode\":\"quorum\",\"min\":2,\"reject_min\":1},\"notify\":true},"
            + "\"approval_tally\":{\"approved_by\":[\"u-1\"],\"rejected_by\":[],\"pending\":[\"u-2\"],"
            + "\"approve_threshold\":2,\"reject_min\":1,\"outcome\":\"pending\",\"reason\":null},"
            + "\"created_at\":\"2026-11-30T11:00:00+08:00\",\"finished_at\":null,"
            + "\"updated_at\":\"2026-11-30T11:00:01+08:00\"}";

    @Test
    void parsesAllBackendFields() throws Exception {
        ToolCallStatus status = mapper.readValue(FULL_JSON, ToolCallStatus.class);
        assertEquals("rec-1", status.getId());
        assertEquals("c-1", status.getCallId());
        assertEquals(0, status.getCallIndex());
        assertEquals("client_tool", status.getCallType());
        assertEquals("m-1", status.getMessageId());
        assertEquals("f-1", status.getFlowId());
        assertEquals("s-1", status.getSessionId());
        assertEquals("r-1", status.getRunId());
        assertEquals("te-1", status.getToolExecutionId());
        assertEquals("a-1", status.getExecutionAttemptId());
        assertEquals("client_tool", status.getToolType());
        assertEquals("t-1", status.getToolId());
        assertEquals("approve_me", status.getToolName());
        assertEquals("/tmp/x", status.getArguments().get("path").asText());
        assertEquals("waiting", status.getStatus());
        assertEquals("suspend", status.getAction());
        assertEquals(1, status.getAttemptNo());
        assertTrue(status.getViaClient());
        assertEquals("desktop", status.getDeviceType());
        assertEquals("builtin", status.getServerName());
        assertEquals("tool_suspend", status.getWaitReason());
        assertEquals("2026-11-30T12:00:00+08:00", status.getOriginWaitDeadline());
        assertTrue(status.getResult().isNull());
        assertNull(status.getErrorMessage());
        assertEquals("corr-1", status.getSuspendMetadata().get("correlation_id").asText());
        assertEquals("2026-11-30T11:00:00+08:00", status.getCreatedAt());
        assertNull(status.getFinishedAt());
        assertEquals("2026-11-30T11:00:01+08:00", status.getUpdatedAt());
    }

    @Test
    void approvalTallyMirrorsBackendAsDict() throws Exception {
        ToolCallStatus status = mapper.readValue(FULL_JSON, ToolCallStatus.class);
        ToolCallStatus.ApprovalTally tally = status.getApprovalTally();
        assertNotNull(tally);
        assertEquals(java.util.List.of("u-1"), tally.getApprovedBy());
        assertEquals(java.util.List.of(), tally.getRejectedBy());
        assertEquals(java.util.List.of("u-2"), tally.getPending());
        assertEquals(2, tally.getApproveThreshold());
        assertEquals(1, tally.getRejectMin());
        assertEquals("pending", tally.getOutcome());
        assertNull(tally.getReason());
    }

    @Test
    void suspendedAndUncertainHelpers() throws Exception {
        ToolCallStatus waiting = mapper.readValue(FULL_JSON, ToolCallStatus.class);
        assertTrue(waiting.isSuspended());
        assertFalse(waiting.isUncertain());

        ToolCallStatus uncertain = mapper.readValue("{\"status\":\"uncertain\"}", ToolCallStatus.class);
        assertTrue(uncertain.isUncertain());
        assertFalse(uncertain.isSuspended());

        ToolCallStatus success = mapper.readValue("{\"status\":\"success\"}", ToolCallStatus.class);
        assertFalse(success.isSuspended());
        assertFalse(success.isUncertain());
    }

    @Test
    void unknownFieldsAreIgnored() throws Exception {
        ToolCallStatus status = mapper.readValue(
                "{\"call_id\":\"c-1\",\"status\":\"waiting\",\"future_field\":{\"x\":1}}",
                ToolCallStatus.class);
        assertEquals("c-1", status.getCallId());
        assertTrue(status.isSuspended());
    }

    @Test
    void publicSuspendMetadataNeverCarriesTokenHash() throws Exception {
        // The backend strips result_token_hash before publishing (_public_suspend_metadata).
        // Even if a rogue payload contained it, toString must not leak metadata contents.
        ToolCallStatus status = mapper.readValue(
                "{\"call_id\":\"c-1\",\"status\":\"waiting\","
                        + "\"suspend_metadata\":{\"correlation_id\":\"corr-1\",\"result_token_hash\":\"deadbeef\"}}",
                ToolCallStatus.class);
        String text = status.toString();
        assertFalse(text.contains("deadbeef"));
        assertFalse(text.contains("corr-1"));
        assertTrue(text.contains("c-1"));
        assertTrue(text.contains("waiting"));
    }

    @Test
    void nullListsDefaultToEmpty() throws Exception {
        ToolCallStatus status = mapper.readValue(
                "{\"approval_tally\":{\"approved_by\":null,\"rejected_by\":null,\"pending\":null}}",
                ToolCallStatus.class);
        assertEquals(java.util.List.of(), status.getApprovalTally().getApprovedBy());
        assertEquals(java.util.List.of(), status.getApprovalTally().getRejectedBy());
        assertEquals(java.util.List.of(), status.getApprovalTally().getPending());
    }
}