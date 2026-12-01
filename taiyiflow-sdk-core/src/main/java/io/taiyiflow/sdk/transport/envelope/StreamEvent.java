package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Stream event received from the agent.
 * Events are wrapped in a JSON envelope: {"event": "...", "data": {...}}
 */
public class StreamEvent {

    @JsonProperty("event")
    private String event;

    @JsonProperty("data")
    private JsonNode data;

    public StreamEvent() {
    }

    public StreamEvent(String event, JsonNode data) {
        this.event = event;
        this.data = data;
    }

    public String getEvent() {
        return event;
    }

    public void setEvent(String event) {
        this.event = event;
    }

    public JsonNode getData() {
        return data;
    }

    public void setData(JsonNode data) {
        this.data = data;
    }

    public boolean isMessage() {
        return EventConstants.MESSAGE.equals(event);
    }

    public boolean isHeartbeat() {
        return EventConstants.HEARTBEAT.equals(event);
    }

    public boolean isError() {
        return EventConstants.ERROR.equals(event);
    }

    public boolean isClose() {
        return EventConstants.CLOSE.equals(event);
    }

    public boolean isCustom() {
        return EventConstants.CUSTOM.equals(event);
    }

    public boolean isBytes() {
        return EventConstants.BYTES.equals(event);
    }

    public boolean isToolCall() {
        return EventConstants.TOOL_CALL.equals(event);
    }

    public boolean isFileWritten() {
        return EventConstants.FILE_WRITTEN.equals(event);
    }

    public boolean isClientTool() {
        return EventConstants.CLIENT_TOOL.equals(event);
    }

    public boolean isMcpTool() {
        return EventConstants.MCP_TOOL.equals(event);
    }

    public boolean isBuiltIn() {
        return EventConstants.BUILT_IN.equals(event);
    }

    public String getMessageText() {
        if (data == null) {
            return null;
        }
        JsonNode chunk = data.get("chunk");
        return chunk != null && chunk.isTextual() ? chunk.asText() : null;
    }

    public String getErrorMessage() {
        if (data == null) {
            return null;
        }
        JsonNode error = data.get("error");
        if (error == null || error.isNull()) {
            return null;
        }
        return error.isTextual() ? error.asText() : error.toString();
    }

    /** Machine-readable error code on an {@code error} event ({@code data.type}), e.g. license_expired. */
    public String getErrorType() {
        if (data == null) {
            return null;
        }
        JsonNode type = data.get("type");
        return type != null && type.isTextual() ? type.asText() : null;
    }

    /**
     * Checkpoint event ({@code data.name}) of a run that stays paused until the user explicitly
     * resumes it; the server ends the stream with a {@code close} right after it.
     */
    public boolean isUserPauseCheckpoint() {
        if (!isCheckpointCreated()) {
            return false;
        }
        JsonNode requiresUserResume = data.get("requires_user_resume");
        JsonNode pauseReason = data.get("pause_reason");
        return (requiresUserResume != null && requiresUserResume.asBoolean(false))
                || (pauseReason != null && "user".equals(pauseReason.asText()));
    }

    /**
     * Checkpoint event of a run frozen because a tool declared SUSPEND
     * ({@code pause_reason=tool_suspend}); the run stays {@code waiting} until external results
     * are submitted and the platform drives the resume. Unlike a user pause, unfinished calls
     * are NOT cancelled by the server and late results remain reportable.
     */
    public boolean isToolSuspendCheckpoint() {
        return isCheckpointCreated() && "tool_suspend".equals(getPauseReason());
    }

    /** {@code message} event with {@code data.name=agent_loop_checkpoint_created}. */
    public boolean isCheckpointCreated() {
        return isNamedMessage("agent_loop_checkpoint_created");
    }

    /**
     * {@code message} event with {@code data.name=tool_call_status}: a tool call record status
     * change (including explicit suspension, {@code tool_call.status=waiting}).
     */
    public boolean isToolCallStatus() {
        return isNamedMessage("tool_call_status");
    }

    /**
     * {@code message} event with {@code data.name=agent_loop_waiting}: emitted when a resume
     * attempt reaches a checkpoint that is still waiting for external tool results; the server
     * closes the stream right after it.
     */
    public boolean isAgentLoopWaiting() {
        return isNamedMessage("agent_loop_waiting");
    }

    /**
     * {@code message} event with {@code data.name=run_snapshot}: the authoritative run state
     * delivered on attach (run_status + latest checkpoint). Used to distinguish a run that is
     * merely frozen at a resumable checkpoint from one that genuinely finished.
     */
    public boolean isRunSnapshot() {
        return isNamedMessage("run_snapshot");
    }

    /** {@code run_status} of a run_snapshot event (ready/running/network_freezing/...), or null. */
    public String getRunStatus() {
        return namedDataText("run_status");
    }

    /** The {@code checkpoint} object of a run_snapshot event, or null when the run has none. */
    public JsonNode getSnapshotCheckpoint() {
        if (!isRunSnapshot() || data == null) {
            return null;
        }
        JsonNode checkpoint = data.get("checkpoint");
        return checkpoint != null && checkpoint.isObject() ? checkpoint : null;
    }

    /** {@code checkpoint_status} of a checkpoint-created event (waiting/paused/ready/...). */
    public String getCheckpointStatus() {
        return namedDataText("checkpoint_status");
    }

    /** {@code pause_reason} of a checkpoint-created event (user/network/tool_suspend/...). */
    public String getPauseReason() {
        return namedDataText("pause_reason");
    }

    /** {@code checkpoint_id} carried by checkpoint-created / agent_loop_waiting events. */
    public String getCheckpointId() {
        return namedDataText("checkpoint_id");
    }

    /** The {@code tool_call} object of a tool_call_status event, or null. */
    public JsonNode getToolCall() {
        if (!isToolCallStatus()) {
            return null;
        }
        JsonNode toolCall = data.get("tool_call");
        return toolCall != null && toolCall.isObject() ? toolCall : null;
    }

    /** Typed {@code tool_call} payload of a tool_call_status event, or null. */
    public ToolCallStatus getToolCallStatus() {
        JsonNode toolCall = getToolCall();
        return toolCall == null ? null : ToolCallStatus.from(toolCall);
    }

    /** {@code waiting_call_ids} of an agent_loop_waiting event (empty when absent). */
    public java.util.List<String> getWaitingCallIds() {
        return namedDataTextList("waiting_call_ids");
    }

    /** {@code uncertain_call_ids} of an agent_loop_waiting event (empty when absent). */
    public java.util.List<String> getUncertainCallIds() {
        return namedDataTextList("uncertain_call_ids");
    }

    private java.util.List<String> namedDataTextList(String field) {
        if (data == null) {
            return java.util.List.of();
        }
        JsonNode value = data.get(field);
        if (value == null || !value.isArray()) {
            return java.util.List.of();
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (JsonNode item : value) {
            if (item.isTextual() && !item.asText().isBlank()) {
                ids.add(item.asText());
            }
        }
        return java.util.List.copyOf(ids);
    }

    private boolean isNamedMessage(String name) {
        if (data == null || !isMessage()) {
            return false;
        }
        JsonNode nameNode = data.get("name");
        return nameNode != null && name.equals(nameNode.asText());
    }

    private String namedDataText(String field) {
        if (data == null) {
            return null;
        }
        JsonNode value = data.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    @Override
    public String toString() {
        return "StreamEvent{event='" + event + "', data=" + data + '}';
    }
}
