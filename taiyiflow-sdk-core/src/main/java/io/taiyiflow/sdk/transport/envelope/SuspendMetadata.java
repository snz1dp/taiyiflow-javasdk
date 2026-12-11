package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Typed builder for the metadata keys inside {@code ToolSuspendPayload.result}.
 * Key names and limits mirror backend services/mcp_tool/suspend.py exactly:
 * correlation_id / result_token / approvers / approval / notify / deadline.
 *
 * <p>The platform strips result_token (keeps only sha256) and approvers before the
 * result enters records/events; the SDK must still never log the raw token.
 * Client-side hard limits enforced here (backend rejects with 400 otherwise):
 * correlation_id ≤ 128 chars, approvers ≤ 64, serialized result+response ≤ 1,000,000 bytes.
 */
public final class SuspendMetadata {

    public static final String CORRELATION_ID_KEY = "correlation_id";
    public static final String RESULT_TOKEN_KEY = "result_token";
    public static final String APPROVERS_KEY = "approvers";
    public static final String DEADLINE_KEY = "deadline";
    public static final String APPROVAL_KEY = "approval";
    public static final String NOTIFY_KEY = "notify";
    /** AT-A: attention request descriptor inside result (backend tool_results.py:867-873). */
    public static final String ATTENTION_KEY = "attention";

    public static final int MAX_CORRELATION_ID_LENGTH = 128;
    public static final int MAX_SUSPEND_APPROVERS = 64;
    public static final int MAX_SUSPEND_PAYLOAD_BYTES = 1_000_000;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final ObjectNode result;
    private String resultToken;

    private SuspendMetadata(ObjectNode base) {
        this.result = base;
        JsonNode token = base.get(RESULT_TOKEN_KEY);
        if (token != null && token.isTextual()) {
            this.resultToken = token.asText();
        }
    }

    /** Start from an empty result object. */
    public static SuspendMetadata create() {
        return new SuspendMetadata(NODES.objectNode());
    }

    /**
     * Start from an existing result dict (deep-copied). Non-metadata keys are passed
     * through untouched; a textual result_token already present is tracked for redaction.
     */
    public static SuspendMetadata from(JsonNode base) {
        if (base == null || base.isNull()) {
            return create();
        }
        if (!base.isObject()) {
            throw new IllegalArgumentException("Suspend metadata requires a JSON object result");
        }
        return new SuspendMetadata(base.deepCopy());
    }

    /** External systems use this key to submit the final result; ≤ 128 chars. */
    public SuspendMetadata correlationId(String correlationId) {
        if (correlationId == null) {
            result.remove(CORRELATION_ID_KEY);
            return this;
        }
        String trimmed = correlationId.strip();
        if (trimmed.length() > MAX_CORRELATION_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "correlation_id exceeds " + MAX_CORRELATION_ID_LENGTH + " characters");
        }
        result.put(CORRELATION_ID_KEY, trimmed);
        return this;
    }

    /**
     * Provider-supplied callback secret for the external result endpoint. Sent in the
     * request body only; the platform stores its sha256. Never logged or rendered.
     */
    public SuspendMetadata resultToken(String token) {
        if (token == null) {
            result.remove(RESULT_TOKEN_KEY);
            this.resultToken = null;
            return this;
        }
        String trimmed = token.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("result_token must not be blank");
        }
        result.put(RESULT_TOKEN_KEY, trimmed);
        this.resultToken = trimmed;
        return this;
    }

    /** Declared approvers (user ids); strings or integers, deduplicated, ≤ 64 entries. */
    public SuspendMetadata approvers(List<?> approvers) {
        if (approvers == null) {
            result.remove(APPROVERS_KEY);
            return this;
        }
        Set<String> unique = new LinkedHashSet<>();
        for (Object item : approvers) {
            if (!(item instanceof String) && !(item instanceof Integer) && !(item instanceof Long)) {
                throw new IllegalArgumentException("approvers entries must be strings or integers");
            }
            String text = String.valueOf(item).strip();
            if (!text.isEmpty()) {
                unique.add(text);
            }
        }
        if (unique.size() > MAX_SUSPEND_APPROVERS) {
            throw new IllegalArgumentException(
                    "approvers count " + unique.size() + " exceeds limit " + MAX_SUSPEND_APPROVERS);
        }
        ArrayNode array = result.putArray(APPROVERS_KEY);
        unique.forEach(array::add);
        return this;
    }

    public SuspendMetadata approvers(String... approvers) {
        return approvers(List.of(approvers));
    }

    /** Countersign rule; omit for the backend default (any, reject_min=1). */
    public SuspendMetadata approval(ApprovalRule rule) {
        if (rule == null) {
            result.remove(APPROVAL_KEY);
            return this;
        }
        ObjectNode node = result.putObject(APPROVAL_KEY);
        node.put("mode", rule.getMode());
        if (rule.getMin() != null) {
            node.put("min", rule.getMin());
        } else {
            node.putNull("min");
        }
        node.put("reject_min", rule.getRejectMin() == null ? 1 : rule.getRejectMin());
        return this;
    }

    /** Only Boolean.FALSE silences platform notifications; anything else notifies. */
    public SuspendMetadata notify(boolean notify) {
        result.put(NOTIFY_KEY, notify);
        return this;
    }

    /**
     * Deadline inside result (used by remote MCP / builtin producers). For client tools
     * prefer {@link ToolSuspendPayload#setDeadline(OffsetDateTime)}, which takes precedence.
     */
    public SuspendMetadata deadline(OffsetDateTime deadline) {
        if (deadline == null) {
            result.remove(DEADLINE_KEY);
            return this;
        }
        result.put(DEADLINE_KEY, deadline.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        return this;
    }

    /**
     * AT-A (decision AT-D3/D5): typed attention request descriptor for request_user_action.
     * Mirrors Electron buildRequestUserActionSuspend: {@code attention={kind, url?}} inside
     * result; the backend attaches it to the approval notification payload. kind is required
     * (e.g. "login"); url is optional and kept in full (the user needs to open the exact page,
     * query may carry the login redirect target). Null kind removes the key.
     */
    public SuspendMetadata attention(String kind, String url) {
        if (kind == null) {
            result.remove(ATTENTION_KEY);
            return this;
        }
        String trimmedKind = kind.strip();
        if (trimmedKind.isEmpty()) {
            throw new IllegalArgumentException("attention kind must not be blank");
        }
        ObjectNode attention = result.putObject(ATTENTION_KEY);
        attention.put("kind", trimmedKind);
        if (url != null && !url.isBlank()) {
            attention.put("url", url.strip());
        }
        return this;
    }

    /** Arbitrary business summary fields; metadata keys are reserved for the typed setters. */
    public SuspendMetadata put(String key, JsonNode value) {
        if (isMetadataKey(key)) {
            throw new IllegalArgumentException("Use the typed setter for metadata key: " + key);
        }
        result.set(key, value);
        return this;
    }

    public SuspendMetadata put(String key, String value) {
        return put(key, value == null ? NODES.nullNode() : NODES.textNode(value));
    }

    private static boolean isMetadataKey(String key) {
        return CORRELATION_ID_KEY.equals(key) || RESULT_TOKEN_KEY.equals(key)
                || APPROVERS_KEY.equals(key) || APPROVAL_KEY.equals(key)
                || NOTIFY_KEY.equals(key) || DEADLINE_KEY.equals(key)
                || ATTENTION_KEY.equals(key);
    }

    /** The result object to place into {@link ToolSuspendPayload#setResult(JsonNode)}. */
    public ObjectNode build() {
        return result.deepCopy();
    }

    /** Convenience: wrap the built result into a suspend payload with a human response. */
    public ToolSuspendPayload toPayload(String response, OffsetDateTime deadline) {
        return new ToolSuspendPayload(build(), response, deadline);
    }

    public String getResultToken() {
        return resultToken;
    }

    /** Redacted: never render result_token (or the whole result) into logs/exceptions. */
    @Override
    public String toString() {
        List<String> keys = new ArrayList<>();
        result.fieldNames().forEachRemaining(keys::add);
        return "SuspendMetadata{keys=" + keys
                + ", resultToken=" + (resultToken == null ? "null" : "<redacted>") + "}";
    }
}