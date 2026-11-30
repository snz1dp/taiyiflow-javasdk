package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * User/approver channel for suspended tool calls (Bearer auth via the shared RestClient):
 * <ul>
 *   <li>GET /api/v1/run/tool-calls/waiting — calls the current user may handle</li>
 *   <li>GET /api/v1/run/tool-calls/{run}/{call} — detail (403 tool_call_forbidden when无权)</li>
 *   <li>POST /api/v1/run/sessions/{sid}/tool-results — direct final result submission
 *       (any-mode approvals only; all/quorum require votes)</li>
 *   <li>POST /api/v1/run/tool-calls/{run}/{call}/decisions — countersign vote</li>
 * </ul>
 *
 * <p>Idempotency: submission_id is caller-supplied and must be reused across retries
 * of the same logical submission; the SDK never generates random ids for retries.
 * Errors surface as {@link SuspendedToolCallException} with the backend code.
 */
public class SuspendedToolCallClient {

    /** Backend query bounds: limit 1..200 (default 50), offset >= 0. */
    public static final int MAX_LIMIT = 200;
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_COMMENT_LENGTH = 2000;

    private final RestClient restClient;

    public SuspendedToolCallClient(RestClient restClient) {
        this.restClient = restClient;
    }

    public List<SuspendedToolCall> listWaiting() throws Exception {
        return listWaiting(DEFAULT_LIMIT, 0);
    }

    public List<SuspendedToolCall> listWaiting(int limit, int offset) throws Exception {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be non-negative");
        }
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("limit", limit);
        query.put("offset", offset);
        JsonNode response = get(RestClient.appendQuery("/api/v1/run/tool-calls/waiting", query));
        if (!response.isArray()) {
            throw new IllegalStateException("Waiting tool call response must be an array");
        }
        List<SuspendedToolCall> calls = new java.util.ArrayList<>();
        for (JsonNode item : response) {
            calls.add(SuspendedToolCall.from(item));
        }
        return List.copyOf(calls);
    }

    public SuspendedToolCall get(String runId, String callId) throws Exception {
        return SuspendedToolCall.from(get(callPath(runId, callId)));
    }

    /**
     * Submit final results for suspended calls of one session. All items must belong
     * to the same run (backend run_id_mismatch otherwise). Non-any-mode calls are
     * rejected with 409 approval_vote_required — use {@link #castDecision} instead.
     */
    public SubmitResult submitResults(String sessionId, SubmitRequest request) throws Exception {
        requireText(sessionId, "sessionId");
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        JsonNode response = post("/api/v1/run/sessions/" + RestClient.pathSegment(sessionId) + "/tool-results",
                request.toNode());
        return SubmitResult.from(response);
    }

    /**
     * Cast an approval vote. decision must be approve/reject; reject requires a
     * non-blank comment (≤2000 chars, backend approval_reject_comment_required);
     * result is only used as the final payload when an any-mode approval passes.
     */
    public DecisionResult castDecision(String runId, String callId, String decision,
                                       String comment, JsonNode result) throws Exception {
        String normalized = decision == null ? "" : decision.strip().toLowerCase(Locale.ROOT);
        if (!"approve".equals(normalized) && !"reject".equals(normalized)) {
            throw new IllegalArgumentException("decision must be approve or reject");
        }
        String trimmedComment = comment == null || comment.isBlank() ? null : comment.strip();
        if ("reject".equals(normalized) && trimmedComment == null) {
            throw new IllegalArgumentException("comment is required when rejecting");
        }
        if (trimmedComment != null && trimmedComment.length() > MAX_COMMENT_LENGTH) {
            throw new IllegalArgumentException("comment must be at most " + MAX_COMMENT_LENGTH + " characters");
        }
        ObjectNode body = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        body.put("decision", normalized);
        if (trimmedComment != null) {
            body.put("comment", trimmedComment);
        }
        if (result != null) {
            body.set("result", result);
        }
        return DecisionResult.from(post(callPath(runId, callId) + "/decisions", body));
    }

    private JsonNode get(String path) throws Exception {
        try {
            return restClient.get(path);
        } catch (RestClient.RestException rest) {
            throw SuspendedToolCallException.from(rest);
        }
    }

    private JsonNode post(String path, JsonNode body) throws Exception {
        try {
            return restClient.post(path, body);
        } catch (RestClient.RestException rest) {
            throw SuspendedToolCallException.from(rest);
        }
    }

    private static String callPath(String runId, String callId) {
        return "/api/v1/run/tool-calls/" + RestClient.pathSegment(requireText(runId, "runId"))
                + "/" + RestClient.pathSegment(requireText(callId, "callId"));
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}