package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

/**
 * Public tool call record carried by the {@code tool_call_status} stream event. Field names
 * mirror the backend serializer {@code serialize_agent_loop_tool_call}
 * (services/agent_loop/events.py) one-for-one; {@code approval_tally} is attached by
 * {@code publish_agent_loop_tool_call_status} when a tally exists and mirrors
 * {@code ApprovalTally.as_dict} (services/agent_loop/approval.py).
 *
 * <p>{@code suspend_metadata} here is the public version: the platform strips
 * {@code result_token_hash} before publishing ({@code _public_suspend_metadata}).
 * Never expect any credential in this model; {@link #toString()} stays credential-free.
 * Unknown fields are ignored for forward compatibility.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ToolCallStatus {

    private String id;
    private String callId;
    private Integer callIndex;
    private String callType;
    private String messageId;
    private String flowId;
    private String sessionId;
    private String runId;
    private String toolExecutionId;
    private String executionAttemptId;
    private String toolType;
    private String toolId;
    private String toolName;
    private JsonNode arguments;
    private String status;
    private String action;
    private Integer attemptNo;
    private Boolean viaClient;
    private String deviceType;
    private String serverName;
    private String waitReason;
    private String originWaitDeadline;
    private JsonNode result;
    private String errorMessage;
    private JsonNode suspendMetadata;
    private ApprovalTally approvalTally;
    private String createdAt;
    private String finishedAt;
    private String updatedAt;

    /**
     * Approval tally of a suspended call (all/quorum rules); mirrors ApprovalTally.as_dict.
     * Absent (null) for any-mode approvals and non-suspended calls.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class ApprovalTally {
        private List<String> approvedBy;
        private List<String> rejectedBy;
        private List<String> pending;
        private Integer approveThreshold;
        private Integer rejectMin;
        private String outcome;
        private String reason;

        public List<String> getApprovedBy() {
            return approvedBy == null ? List.of() : List.copyOf(approvedBy);
        }

        public void setApprovedBy(List<String> approvedBy) {
            this.approvedBy = approvedBy;
        }

        public List<String> getRejectedBy() {
            return rejectedBy == null ? List.of() : List.copyOf(rejectedBy);
        }

        public void setRejectedBy(List<String> rejectedBy) {
            this.rejectedBy = rejectedBy;
        }

        public List<String> getPending() {
            return pending == null ? List.of() : List.copyOf(pending);
        }

        public void setPending(List<String> pending) {
            this.pending = pending;
        }

        public Integer getApproveThreshold() {
            return approveThreshold;
        }

        public void setApproveThreshold(Integer approveThreshold) {
            this.approveThreshold = approveThreshold;
        }

        public Integer getRejectMin() {
            return rejectMin;
        }

        public void setRejectMin(Integer rejectMin) {
            this.rejectMin = rejectMin;
        }

        /** pending / approved / rejected */
        public String getOutcome() {
            return outcome;
        }

        public void setOutcome(String outcome) {
            this.outcome = outcome;
        }

        /** Reason text when rejection became unreachable; null otherwise. */
        public String getReason() {
            return reason;
        }

        public void setReason(String reason) {
            this.reason = reason;
        }
    }

    public static ToolCallStatus from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("tool_call payload must be an object");
        }
        ToolCallStatus status = new ToolCallStatus();
        status.id = text(node, "id");
        status.callId = text(node, "call_id");
        status.callIndex = integer(node, "call_index");
        status.callType = text(node, "call_type");
        status.messageId = text(node, "message_id");
        status.flowId = text(node, "flow_id");
        status.sessionId = text(node, "session_id");
        status.runId = text(node, "run_id");
        status.toolExecutionId = text(node, "tool_execution_id");
        status.executionAttemptId = text(node, "execution_attempt_id");
        status.toolType = text(node, "tool_type");
        status.toolId = text(node, "tool_id");
        status.toolName = text(node, "tool_name");
        status.arguments = node.get("arguments");
        status.status = text(node, "status");
        status.action = text(node, "action");
        status.attemptNo = integer(node, "attempt_no");
        JsonNode viaClient = node.get("via_client");
        status.viaClient = viaClient != null && viaClient.isBoolean() ? viaClient.asBoolean() : null;
        status.deviceType = text(node, "device_type");
        status.serverName = text(node, "server_name");
        status.waitReason = text(node, "wait_reason");
        status.originWaitDeadline = text(node, "origin_wait_deadline");
        status.result = node.get("result");
        status.errorMessage = text(node, "error_message");
        JsonNode metadata = node.get("suspend_metadata");
        status.suspendMetadata = metadata != null && metadata.isObject() ? metadata : null;
        JsonNode tally = node.get("approval_tally");
        if (tally != null && tally.isObject()) {
            ApprovalTally parsed = new ApprovalTally();
            parsed.approvedBy = textList(tally.get("approved_by"));
            parsed.rejectedBy = textList(tally.get("rejected_by"));
            parsed.pending = textList(tally.get("pending"));
            parsed.approveThreshold = integer(tally, "approve_threshold");
            parsed.rejectMin = integer(tally, "reject_min");
            parsed.outcome = text(tally, "outcome");
            parsed.reason = text(tally, "reason");
            status.approvalTally = parsed;
        }
        status.createdAt = text(node, "created_at");
        status.finishedAt = text(node, "finished_at");
        status.updatedAt = text(node, "updated_at");
        return status;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getCallId() {
        return callId;
    }

    public void setCallId(String callId) {
        this.callId = callId;
    }

    public Integer getCallIndex() {
        return callIndex;
    }

    public void setCallIndex(Integer callIndex) {
        this.callIndex = callIndex;
    }

    public String getCallType() {
        return callType;
    }

    public void setCallType(String callType) {
        this.callType = callType;
    }

    public String getMessageId() {
        return messageId;
    }

    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }

    public String getFlowId() {
        return flowId;
    }

    public void setFlowId(String flowId) {
        this.flowId = flowId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getToolExecutionId() {
        return toolExecutionId;
    }

    public void setToolExecutionId(String toolExecutionId) {
        this.toolExecutionId = toolExecutionId;
    }

    public String getExecutionAttemptId() {
        return executionAttemptId;
    }

    public void setExecutionAttemptId(String executionAttemptId) {
        this.executionAttemptId = executionAttemptId;
    }

    public String getToolType() {
        return toolType;
    }

    public void setToolType(String toolType) {
        this.toolType = toolType;
    }

    public String getToolId() {
        return toolId;
    }

    public void setToolId(String toolId) {
        this.toolId = toolId;
    }

    public String getToolName() {
        return toolName;
    }

    public void setToolName(String toolName) {
        this.toolName = toolName;
    }

    public JsonNode getArguments() {
        return arguments == null ? null : arguments.deepCopy();
    }

    public void setArguments(JsonNode arguments) {
        this.arguments = arguments;
    }

    /** Backend ToolCallStatus string: pending/dispatching/waiting_result/waiting/uncertain/... */
    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    /** Normalized action name (backend _safe_action); e.g. suspend. */
    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public Integer getAttemptNo() {
        return attemptNo;
    }

    public void setAttemptNo(Integer attemptNo) {
        this.attemptNo = attemptNo;
    }

    public Boolean getViaClient() {
        return viaClient;
    }

    public void setViaClient(Boolean viaClient) {
        this.viaClient = viaClient;
    }

    public String getDeviceType() {
        return deviceType;
    }

    public void setDeviceType(String deviceType) {
        this.deviceType = deviceType;
    }

    public String getServerName() {
        return serverName;
    }

    public void setServerName(String serverName) {
        this.serverName = serverName;
    }

    /** Wait reason such as tool_suspend / origin_offline; null when not waiting. */
    public String getWaitReason() {
        return waitReason;
    }

    public void setWaitReason(String waitReason) {
        this.waitReason = waitReason;
    }

    /** ISO timestamp of the origin wait deadline, or null. */
    public String getOriginWaitDeadline() {
        return originWaitDeadline;
    }

    public void setOriginWaitDeadline(String originWaitDeadline) {
        this.originWaitDeadline = originWaitDeadline;
    }

    /** Final result payload (may be JSON null); null when absent. */
    public JsonNode getResult() {
        return result == null ? null : result.deepCopy();
    }

    public void setResult(JsonNode result) {
        this.result = result;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    /** Public suspend metadata (result_token_hash stripped by the platform); null when absent. */
    public JsonNode getSuspendMetadata() {
        return suspendMetadata == null ? null : suspendMetadata.deepCopy();
    }

    public void setSuspendMetadata(JsonNode suspendMetadata) {
        this.suspendMetadata = suspendMetadata;
    }

    /** Approval tally for all/quorum rules; null for any-mode and non-suspended calls. */
    public ApprovalTally getApprovalTally() {
        return approvalTally;
    }

    public void setApprovalTally(ApprovalTally approvalTally) {
        this.approvalTally = approvalTally;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(String finishedAt) {
        this.finishedAt = finishedAt;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }

    /** The tool explicitly declared SUSPEND and awaits an external final result. */
    public boolean isSuspended() {
        return "waiting".equals(status);
    }

    /** Side effects may have happened but the result is unknown; never replay blindly. */
    public boolean isUncertain() {
        return "uncertain".equals(status);
    }

    /** waiting or uncertain: the call still blocks the checkpoint from becoming ready. */
    public boolean isOutstanding() {
        return isSuspended() || isUncertain();
    }

    /** correlation_id from the public suspend metadata, or null. */
    public String getCorrelationId() {
        if (suspendMetadata == null) {
            return null;
        }
        JsonNode value = suspendMetadata.get("correlation_id");
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static Integer integer(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.canConvertToInt() ? value.intValue() : null;
    }

    private static List<String> textList(JsonNode array) {
        if (array == null || !array.isArray()) {
            return null;
        }
        List<String> items = new ArrayList<>();
        for (JsonNode item : array) {
            if (item.isTextual() || item.isNumber()) {
                items.add(item.asText());
            }
        }
        return items;
    }

    @Override
    public String toString() {
        // suspend_metadata is public (token hash stripped) but may still carry business payloads;
        // keep the summary lean and credential-free.
        return "ToolCallStatus{callId='" + callId + "', runId='" + runId + "', status='" + status
                + "', waitReason='" + waitReason + "'}";
    }
}