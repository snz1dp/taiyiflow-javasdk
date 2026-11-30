package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Client tool suspend declaration: the tool has been accepted and is waiting for an
 * external final result. Mirrors backend {@code ToolSuspendPayload}
 * (api/v1/schemas.py, {@code extra="forbid"}): only result/response/deadline are allowed,
 * and null fields are omitted from the wire payload.
 *
 * <p>{@code result} may carry suspend metadata keys (correlation_id, result_token,
 * approvers, approval, notify, deadline); use {@link SuspendMetadata} to build it.
 * A {@code result_token} inside result is a provider-supplied callback secret: the
 * platform keeps only its sha256, and SDK toString/log output must never expose it.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ToolSuspendPayload {

    @JsonProperty("result")
    private JsonNode result;

    @JsonProperty("response")
    private String response;

    /** Serialized as ISO-8601 with offset; the backend coerces naive values to UTC. */
    @JsonProperty("deadline")
    private String deadline;

    public ToolSuspendPayload() {
    }

    public ToolSuspendPayload(JsonNode result, String response, OffsetDateTime deadline) {
        this.result = result;
        this.response = response;
        setDeadline(deadline);
    }

    public JsonNode getResult() {
        return result;
    }

    public void setResult(JsonNode result) {
        this.result = result;
    }

    public String getResponse() {
        return response;
    }

    public void setResponse(String response) {
        this.response = response;
    }

    public String getDeadline() {
        return deadline;
    }

    public void setDeadline(String deadline) {
        this.deadline = deadline;
    }

    public void setDeadline(OffsetDateTime deadline) {
        this.deadline = deadline == null ? null : deadline.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    /** Redacted: result may embed result_token; never render it into logs or exceptions. */
    @Override
    public String toString() {
        return "ToolSuspendPayload{result=" + (result == null ? "null" : "<redacted>")
                + ", response=" + (response == null ? "null" : "'" + response + "'")
                + ", deadline=" + (deadline == null ? "null" : "'" + deadline + "'") + "}";
    }
}