package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * Backfill request for suspended tool calls. Mirrors backend
 * {@code SuspendedToolResultSubmitRequest} (api/v1/schemas.py):
 * submission_id (1..64 chars, idempotency key — same id with identical content is a
 * no-op, same id with different content is rejected), optional request-level
 * run_id / correlation_id, and at least one tool_results entry.
 *
 * <p>The SDK never generates a random submission_id on retry: callers pass an explicit
 * id and reuse it when retrying the same submission.
 */
public final class SubmitRequest {

    public static final int MAX_SUBMISSION_ID_LENGTH = 64;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final String submissionId;
    private final String runId;
    private final String correlationId;
    private final List<SubmitItem> items;

    public SubmitRequest(String submissionId, String runId, String correlationId,
                         List<SubmitItem> items) {
        if (submissionId == null || submissionId.isBlank()) {
            throw new IllegalArgumentException("submissionId is required");
        }
        String trimmed = submissionId.strip();
        if (trimmed.length() > MAX_SUBMISSION_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "submissionId exceeds " + MAX_SUBMISSION_ID_LENGTH + " characters");
        }
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("toolResults must not be empty");
        }
        this.submissionId = trimmed;
        this.runId = runId == null || runId.isBlank() ? null : runId.strip();
        this.correlationId = correlationId == null || correlationId.isBlank() ? null : correlationId.strip();
        this.items = List.copyOf(items);
    }

    public SubmitRequest(String submissionId, List<SubmitItem> items) {
        this(submissionId, null, null, items);
    }

    public String getSubmissionId() {
        return submissionId;
    }

    public String getRunId() {
        return runId;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public List<SubmitItem> getItems() {
        return items;
    }

    /** Wire object with backend key names; null optional fields omitted. */
    public ObjectNode toNode() {
        ObjectNode node = NODES.objectNode();
        node.put("submission_id", submissionId);
        if (runId != null) {
            node.put("run_id", runId);
        }
        if (correlationId != null) {
            node.put("correlation_id", correlationId);
        }
        ArrayNode results = node.putArray("tool_results");
        items.forEach(item -> results.add(item.toNode()));
        return node;
    }

    @Override
    public String toString() {
        return "SubmitRequest{submissionId='" + submissionId + "', runId='" + runId
                + "', items=" + items.size() + "}";
    }
}