package io.taiyiflow.sdk.core.report;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.transport.rest.ToolCallRecordClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Platform-authoritative reconciliation of compensation entries against received tool call records.
 * It only classifies; it never replays a result whose platform state is unknown.
 */
public final class PlatformResultReconciler {
    private static final Logger log = LoggerFactory.getLogger(PlatformResultReconciler.class);

    public enum Verdict {
        /** Every call already has a terminal success/error record on the platform. */
        RECEIVED,
        /** Every call is received, pause-frozen or cancelled; the entry must be discarded, not replayed. */
        DISCARD_PAUSED,
        /** Missing records, non-terminal states or query failures: keep the entry for manual reconciliation. */
        UNKNOWN
    }

    private final ToolCallRecordClient records;
    private final io.taiyiflow.sdk.transport.rest.SuspendedToolCallClient suspendedCalls;

    public PlatformResultReconciler(ToolCallRecordClient records) {
        this(records, null);
    }

    /**
     * @param suspendedCalls optional run/call-keyed lookup used only as a fallback when the
     *        message-scoped record query finds nothing: after a cancelled agent loop the
     *        backend rebinds in-flight records' message_id to the surviving message, so the
     *        original message_id no longer locates the record. Never used to prove receipt
     *        for replay — only terminal/pause/cancel states resolve an entry.
     */
    public PlatformResultReconciler(ToolCallRecordClient records,
                                    io.taiyiflow.sdk.transport.rest.SuspendedToolCallClient suspendedCalls) {
        this.records = records;
        this.suspendedCalls = suspendedCalls;
    }

    public Verdict classify(String flowId, String sessionId, String runId,
                            Map<String, Set<String>> callIdsByMessage) {
        if (callIdsByMessage.isEmpty()) {
            return Verdict.UNKNOWN;
        }
        boolean anyPaused = false;
        for (Map.Entry<String, Set<String>> group : callIdsByMessage.entrySet()) {
            String messageId = group.getKey();
            if (messageId == null || messageId.isBlank() || group.getValue().isEmpty()) {
                return Verdict.UNKNOWN;
            }
            Map<String, ToolCallRecordClient.Record> byCallId;
            try {
                byCallId = records.byCallId(flowId, sessionId, messageId, runId, true);
            } catch (Exception exception) {
                log.debug("Tool call record query failed for message {}; keeping entry unresolved", messageId);
                return Verdict.UNKNOWN;
            }
            for (String callId : group.getValue()) {
                ToolCallRecordClient.Record record = byCallId.get(callId);
                if (record == null) {
                    record = findByRunCall(runId, callId);
                }
                if (record == null) {
                    return Verdict.UNKNOWN;
                }
                if (record.resultReceived()) {
                    continue;
                }
                if (record.frozenPaused() || record.cancelled()) {
                    // Both are deterministic terminal rejections on the callback path
                    // (tool_call_paused / tool_call_cancelled): discard, never replay.
                    anyPaused = true;
                    continue;
                }
                return Verdict.UNKNOWN;
            }
        }
        return anyPaused ? Verdict.DISCARD_PAUSED : Verdict.RECEIVED;
    }

    /** Classify one CLIENT_TOOL_RESULT payload. */
    public Verdict classifyClientPayload(JsonNode payload) {
        String flowId = payload.path("flow_id").asText(null);
        String sessionId = payload.path("session_id").asText(null);
        String runId = payload.path("run_id").asText(null);
        String messageId = payload.path("message_id").asText(null);
        String callId = payload.path("call_id").asText(null);
        if (flowId == null || sessionId == null || runId == null || messageId == null || callId == null) {
            return Verdict.UNKNOWN;
        }
        return classify(flowId, sessionId, runId, Map.of(messageId, Set.of(callId)));
    }

    /**
     * Whether the platform already accepted a suspend declaration for this payload
     * (record status waiting/uncertain, or a terminal state proving later resolution).
     * A waiting record is NOT a final result: the declaration itself was received and
     * must not be re-posted; the final result arrives through the external channel.
     */
    public boolean suspendAccepted(JsonNode payload) {
        String flowId = payload.path("flow_id").asText(null);
        String sessionId = payload.path("session_id").asText(null);
        String runId = payload.path("run_id").asText(null);
        String messageId = payload.path("message_id").asText(null);
        String callId = payload.path("call_id").asText(null);
        if (flowId == null || sessionId == null || runId == null || messageId == null || callId == null) {
            return false;
        }
        Map<String, ToolCallRecordClient.Record> byCallId;
        try {
            byCallId = records.byCallId(flowId, sessionId, messageId, runId, true);
        } catch (Exception exception) {
            log.debug("Tool call record query failed for message {}; keeping suspend entry unresolved", messageId);
            return false;
        }
        ToolCallRecordClient.Record record = byCallId.get(callId);
        if (record == null) {
            record = findByRunCall(runId, callId);
        }
        return record != null && record.suspendAccepted();
    }

    /**
     * Run/call-keyed fallback for records whose message_id was rebound by the backend's
     * dangling-anchor settlement after a cancelled loop. Only states that prove a
     * deterministic outcome (received / pause-frozen / cancelled / suspend-accepted)
     * are surfaced; anything else stays unknown so nothing is ever replayed blindly.
     */
    private ToolCallRecordClient.Record findByRunCall(String runId, String callId) {
        if (suspendedCalls == null || runId == null || callId == null) {
            return null;
        }
        try {
            io.taiyiflow.sdk.transport.rest.SuspendedToolCall call = suspendedCalls.get(runId, callId);
            String status = call.status();
            boolean deterministic = "success".equals(status) || "error".equals(status)
                    || "client_paused".equals(status) || "cancelled".equals(status)
                    || "waiting".equals(status) || "uncertain".equals(status);
            if (!deterministic) {
                return null;
            }
            return new ToolCallRecordClient.Record(null, call.callId(), null, null, null,
                    null, call.toolName(), null, call.flowId(), call.sessionId(),
                    null, call.runId(), true, null, status, null, null, null, null, null, null);
        } catch (Exception exception) {
            log.debug("Run/call record fallback failed for {}/{}; keeping entry unresolved", runId, callId);
            return null;
        }
    }

    /** Classify a CHECKPOINT_TOOL_RESULTS payload (array of canonical tool results). */
    public Verdict classifyCheckpointPayload(JsonNode results, String flowId, String sessionId, String runId) {
        return classify(flowId, sessionId, runId, groupByMessage(results));
    }

    /** Group only the given call ids of a checkpoint payload by their message_id. */
    public Verdict classifyCheckpointCalls(JsonNode results, String flowId, String sessionId, String runId,
                                           Set<String> callIds) {
        Map<String, Set<String>> grouped = new LinkedHashMap<>();
        for (JsonNode result : results) {
            String callId = result.path("call_id").asText(null);
            if (callId == null || !callIds.contains(callId)) {
                continue;
            }
            String messageId = result.path("message_id").asText(null);
            if (messageId == null) {
                return Verdict.UNKNOWN;
            }
            grouped.computeIfAbsent(messageId, key -> new LinkedHashSet<>()).add(callId);
        }
        if (grouped.values().stream().mapToInt(Set::size).sum() != callIds.size()) {
            return Verdict.UNKNOWN;
        }
        return classify(flowId, sessionId, runId, grouped);
    }

    private static Map<String, Set<String>> groupByMessage(JsonNode results) {
        Map<String, Set<String>> grouped = new LinkedHashMap<>();
        for (JsonNode result : results) {
            String messageId = result.path("message_id").asText(null);
            String callId = result.path("call_id").asText(null);
            if (messageId == null || callId == null) {
                return Map.of();
            }
            grouped.computeIfAbsent(messageId, key -> new LinkedHashSet<>()).add(callId);
        }
        return grouped;
    }
}