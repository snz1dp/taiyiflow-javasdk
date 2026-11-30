package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * One final-result backfill entry for a suspended tool call. Mirrors backend
 * {@code SuspendedToolResultItem} (api/v1/schemas.py): call_id and correlation_id
 * are mutually exclusive locators; when locating by call_id the run comes from the
 * item-level or request-level run_id. success may be omitted when error is provided
 * (the platform then treats the entry as failure); success=false requires error.
 *
 * <p>Only non-null fields are emitted; the backend model has no extra="forbid" but
 * the SDK never sends undeclared keys.
 */
public final class SubmitItem {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final String callId;
    private final String runId;
    private final String correlationId;
    private final Boolean success;
    private final JsonNode result;
    private final String error;

    private SubmitItem(String callId, String runId, String correlationId,
                       Boolean success, JsonNode result, String error) {
        boolean hasCall = callId != null && !callId.isBlank();
        boolean hasCorrelation = correlationId != null && !correlationId.isBlank();
        if (hasCall == hasCorrelation) {
            throw new IllegalArgumentException(
                    "Each tool result requires exactly one of callId or correlationId");
        }
        if (Boolean.FALSE.equals(success) && (error == null || error.isBlank())) {
            throw new IllegalArgumentException("error is required when success is false");
        }
        this.callId = hasCall ? callId.strip() : null;
        this.runId = runId == null || runId.isBlank() ? null : runId.strip();
        this.correlationId = hasCorrelation ? correlationId.strip() : null;
        this.success = success;
        this.result = result;
        this.error = error;
    }

    /** Locate by call_id; runId may be null when the request carries a request-level run_id. */
    public static SubmitItem byCallId(String callId, String runId, Boolean success,
                                      JsonNode result, String error) {
        return new SubmitItem(callId, runId, null, success, result, error);
    }

    /** Locate by the suspend correlation_id declared by the tool provider. */
    public static SubmitItem byCorrelationId(String correlationId, Boolean success,
                                             JsonNode result, String error) {
        return new SubmitItem(null, null, correlationId, success, result, error);
    }

    /** Successful backfill by call_id with a final result payload. */
    public static SubmitItem success(String callId, String runId, JsonNode result) {
        return byCallId(callId, runId, true, result, null);
    }

    /** Failed backfill by call_id; error text becomes the tool failure message. */
    public static SubmitItem failure(String callId, String runId, String error) {
        return byCallId(callId, runId, false, null, error);
    }

    public String getCallId() {
        return callId;
    }

    public String getRunId() {
        return runId;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public Boolean getSuccess() {
        return success;
    }

    public JsonNode getResult() {
        return result == null ? null : result.deepCopy();
    }

    public String getError() {
        return error;
    }

    /** Wire object with backend key names; null fields omitted. */
    public ObjectNode toNode() {
        ObjectNode node = NODES.objectNode();
        if (callId != null) {
            node.put("call_id", callId);
        }
        if (runId != null) {
            node.put("run_id", runId);
        }
        if (correlationId != null) {
            node.put("correlation_id", correlationId);
        }
        if (success != null) {
            node.put("success", success);
        }
        if (result != null) {
            node.set("result", result);
        }
        if (error != null) {
            node.put("error", error);
        }
        return node;
    }

    @Override
    public String toString() {
        // result may carry business payloads; keep the summary lean.
        return "SubmitItem{callId='" + callId + "', correlationId='" + correlationId
                + "', success=" + success + "}";
    }
}