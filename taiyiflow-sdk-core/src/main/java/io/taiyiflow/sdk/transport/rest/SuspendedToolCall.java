package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.transport.envelope.ToolCallStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * Suspended tool call view shared by {@code GET /run/tool-calls/waiting} and
 * {@code GET /run/tool-calls/{run}/{call}}. Mirrors backend
 * {@code SuspendedToolCallResponse} (api/v1/schemas.py) / serializer
 * {@code serialize_suspended_tool_call} (services/agent_loop/tool_results.py).
 *
 * <p>{@code result}/{@code response} are the provider-declared suspension summary with
 * secrets already stripped by the platform (result_token never appears here);
 * {@code approval} carries the any/all/quorum rule and {@code tally} mirrors
 * ApprovalTally.as_dict (present for every listed call; any-mode threshold is 1).
 *
 * <p>{@code sessionTitle}/{@code requesterUserId}/{@code requesterName}/{@code requesterKind}
 * are nullable display fields added by backend 839f34b7ed (D-SUSPEND-FIELDS, D3=A):
 * the requester name follows the server fallback chain display_name → username → userid,
 * and {@code requesterKind} is the account default principal kind ({@code desktop} for
 * human accounts, {@code agentbot} for service accounts). It stays a plain String —
 * principal kind strings evolve with the backend (virtual_person → agentbot rename),
 * so clients must not close it into an enum.
 */
public record SuspendedToolCall(String runId, String callId, String sessionId, String sessionTitle,
                                String flowId, String toolName,
                                String requesterUserId, String requesterName, String requesterKind,
                                String status, String correlationId,
                                JsonNode result, String response,
                                String suspendedAt, String deadline,
                                List<String> approverUserIds, JsonNode approval, boolean notifyEnabled,
                                ToolCallStatus.ApprovalTally tally) {

    public SuspendedToolCall {
        approverUserIds = approverUserIds == null ? List.of() : List.copyOf(approverUserIds);
    }

    /** The call explicitly declared SUSPEND and awaits an external final result. */
    public boolean isWaiting() {
        return "waiting".equals(status);
    }

    /** Countersign mode from the normalized approval rule; defaults to any. */
    public String approvalMode() {
        if (approval != null) {
            JsonNode mode = approval.get("mode");
            if (mode != null && mode.isTextual()) {
                return mode.asText();
            }
        }
        return "any";
    }

    public static SuspendedToolCall from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Suspended tool call must be a JSON object");
        }
        ToolCallStatus.ApprovalTally tally = null;
        JsonNode tallyNode = node.get("tally");
        if (tallyNode != null && tallyNode.isObject()) {
            com.fasterxml.jackson.databind.node.ObjectNode carrier =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            carrier.set("approval_tally", tallyNode);
            tally = ToolCallStatus.from(carrier).getApprovalTally();
        }
        JsonNode approval = node.get("approval");
        return new SuspendedToolCall(
                text(node, "run_id"), text(node, "call_id"), text(node, "session_id"),
                text(node, "session_title"), text(node, "flow_id"), text(node, "tool_name"),
                text(node, "requester_user_id"), text(node, "requester_name"),
                text(node, "requester_kind"), text(node, "status"),
                text(node, "correlation_id"), node.get("result"), text(node, "response"),
                text(node, "suspended_at"), text(node, "deadline"),
                textList(node.get("approver_user_ids")),
                approval != null && approval.isObject() ? approval.deepCopy() : null,
                node.path("notify").asBoolean(true), tally);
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
            if (item.isTextual() || item.isNumber()) {
                items.add(item.asText());
            }
        }
        return items;
    }
}