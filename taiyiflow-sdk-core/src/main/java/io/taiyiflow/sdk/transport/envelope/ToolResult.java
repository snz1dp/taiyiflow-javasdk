package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Result of a tool call execution.
 *
 * <p>A non-null {@link #getSuspend() suspend} declares the call suspended (accepted,
 * awaiting an external final result). Mirrors backend {@code MCPClientCallResult}:
 * when suspend is present, success/result/error_message are ignored by the platform,
 * and the SDK omits them from the wire payload.
 */
public class ToolResult {

    @JsonProperty("tool_call_id")
    private String toolCallId;

    @JsonProperty("success")
    private boolean success;

    @JsonProperty("result")
    private JsonNode result;

    @JsonProperty("error")
    private String error;

    @JsonProperty("suspend")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private ToolSuspendPayload suspend;

    public ToolResult() {
    }

    public static ToolResult success(String toolCallId, JsonNode result) {
        ToolResult r = new ToolResult();
        r.toolCallId = toolCallId;
        r.success = true;
        r.result = result;
        return r;
    }

    public static ToolResult error(String toolCallId, String error) {
        ToolResult r = new ToolResult();
        r.toolCallId = toolCallId;
        r.success = false;
        r.error = error;
        return r;
    }

    /**
     * Declare the call suspended: the tool has been accepted and waits for an external
     * final result (approval, human input, third-party callback). The platform freezes
     * the agent loop at a tool_suspend checkpoint; success/result/error are not sent.
     */
    public static ToolResult suspend(String toolCallId, ToolSuspendPayload suspend) {
        if (suspend == null) {
            throw new IllegalArgumentException("suspend payload must not be null");
        }
        ToolResult r = new ToolResult();
        r.toolCallId = toolCallId;
        r.suspend = suspend;
        return r;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public void setToolCallId(String toolCallId) {
        this.toolCallId = toolCallId;
    }

    public boolean isSuccess() {
        return success;
    }

    public void setSuccess(boolean success) {
        this.success = success;
    }

    public JsonNode getResult() {
        return result;
    }

    public void setResult(JsonNode result) {
        this.result = result;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public ToolSuspendPayload getSuspend() {
        return suspend;
    }

    public void setSuspend(ToolSuspendPayload suspend) {
        this.suspend = suspend;
    }

    @JsonIgnore
    public boolean isSuspended() {
        return suspend != null;
    }

    @Override
    public String toString() {
        // Suspend result may embed result_token; render the redacted payload form only.
        return "ToolResult{toolCallId='" + toolCallId + "', success=" + success +
               ", result=" + (suspend != null ? "<suspended>" : result) +
               ", error='" + error + "', suspend=" + suspend + "}";
    }
}
