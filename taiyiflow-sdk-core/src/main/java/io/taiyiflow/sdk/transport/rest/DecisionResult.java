package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.transport.envelope.ToolCallStatus;

/**
 * Response of {@code POST /run/tool-calls/{run}/{call}/decisions}. Mirrors backend
 * {@code SuspendedToolCallDecisionResponse} (api/v1/schemas.py): decision echoes the
 * cast vote, outcome is pending/approved/rejected, tally mirrors ApprovalTally.as_dict,
 * changed marks whether this vote finalized the call, ready marks run resumability.
 *
 * <p>Re-voting with the same decision is idempotent (changed=false, submission absent);
 * changing a vote yields 409 {@code approval_already_voted}.
 */
public record DecisionResult(String decision, String outcome, ToolCallStatus.ApprovalTally tally,
                             boolean changed, boolean ready) {

    public static DecisionResult from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Decision response must be a JSON object");
        }
        ToolCallStatus.ApprovalTally tally = null;
        JsonNode tallyNode = node.get("tally");
        if (tallyNode != null && tallyNode.isObject()) {
            // Reuse the stream-event tally parser: both mirror ApprovalTally.as_dict.
            com.fasterxml.jackson.databind.node.ObjectNode carrier =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            carrier.set("approval_tally", tallyNode);
            tally = ToolCallStatus.from(carrier).getApprovalTally();
        }
        return new DecisionResult(
                text(node, "decision"), text(node, "outcome"), tally,
                node.path("changed").asBoolean(false), node.path("ready").asBoolean(false));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}