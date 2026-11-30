package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Response of the suspended tool result backfill endpoints (user channel
 * {@code POST /run/sessions/{sid}/tool-results} and external channel
 * {@code POST /external/agent-loop/tool-results}). Mirrors backend
 * {@code SuspendedToolResultSubmitResponse} (api/v1/schemas.py) one-for-one.
 *
 * <p>{@code ready=true} means all waiting/uncertain calls of the run are settled and
 * the platform will drive the resume notification; {@code changed=false} marks an
 * idempotent replay of the same submission_id with identical content.
 */
public record SubmitResult(String checkpointId, String runId, String sessionId, String status,
                           boolean changed, boolean ready,
                           List<String> waitingCallIds, List<String> uncertainCallIds) {

    public SubmitResult {
        waitingCallIds = waitingCallIds == null ? List.of() : List.copyOf(waitingCallIds);
        uncertainCallIds = uncertainCallIds == null ? List.of() : List.copyOf(uncertainCallIds);
    }

    public static SubmitResult from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Submit response must be a JSON object");
        }
        return new SubmitResult(
                text(node, "checkpoint_id"), text(node, "run_id"), text(node, "session_id"),
                text(node, "status"),
                node.path("changed").asBoolean(false), node.path("ready").asBoolean(false),
                textList(node.get("waiting_call_ids")), textList(node.get("uncertain_call_ids")));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static List<String> textList(JsonNode array) {
        if (array == null || !array.isArray()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (JsonNode item : array) {
            if (item.isTextual()) {
                items.add(item.asText());
            }
        }
        return items;
    }
}