package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

/**
 * PN-D (P-4 first slice, D3=A): todo dispatch and notification-policy read/write against
 * {@code /agents/client/principals} (backend api/v1/agent_principal_client.py).
 *
 * <p>The source principal of a todo is fixed by the backend to the caller's human default
 * principal ({@code resolve_human_principal}); the SDK never sends a source principal.
 * PN-D2 (external confirmation C-1 resolved 2026-12-10): notice sending is available via
 * {@link #createNotice(NoticeCreate)} against {@code POST /agents/client/principals/notices},
 * a thin wrapper over the backend {@code create_principal_notice} service — the sender is
 * likewise fixed server-side and can never be self-reported.
 *
 * <p><b>Credential boundary (C-2):</b> {@code /agents/client/principals/*} is NOT on the
 * tyac- REST whitelist (auth/utils.py PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES). Workers
 * holding a principal credential must not call this client — {@code DigitalWorker} rejects
 * such calls locally with guidance instead of issuing a request the backend would refuse.
 * Account credentials (apiKey/jwt/persistentToken) have full access.
 */
public class PrincipalClient {
    private static final String BASE = "/api/v1/agents/client/principals";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Backend dispatch_todo_task delivery policies (client_task_tools.py). */
    public static final String DELIVERY_QUEUE_UNTIL_ONLINE = "queue_until_online";
    public static final String DELIVERY_FAIL_IF_OFFLINE = "fail_if_offline";
    /** Backend MAX_TASK_TIMEOUT_SECONDS (client_task_tools.py:46). */
    public static final int MAX_EXPIRES_IN_SECONDS = 86400;
    /** Backend _ALLOWED_CHANNELS (agent_principal/service.py:72). */
    public static final Set<String> NOTICE_CHANNELS = Set.of("desktop_ws", "voice", "inbox");
    /** Backend _MAX_NOTICE_PER_HOUR (agent_principal/service.py:77). */
    public static final int MAX_NOTICE_PER_HOUR = 60;
    /** Backend create_principal_notice allowed intents (client/notifications.py). */
    public static final Set<String> NOTICE_INTENTS = Set.of("info", "reminder", "task_result", "ask", "report");
    /** Backend MAX_NOTICE_TTL_SECONDS (client/notifications.py:61). */
    public static final int MAX_NOTICE_TTL_SECONDS = 31536000;

    private final RestClient rest;

    public PrincipalClient(RestClient rest) {
        this.rest = rest;
    }

    /**
     * Request body of {@code POST /agents/client/principals/todos}, field-for-field against
     * backend ClientTodoCreate (agent_principal_client.py:143). Optional fields stay absent
     * (not null) so backend defaults apply.
     *
     * <p>Idempotency caveat: the backend regenerates correlation_id per request and it
     * participates in the canonical request hash, so a retry with the same idempotency_key
     * but a different prompt/flow/policy yields 409; an exact retry may still create a new
     * task (hash includes correlation_id). The key is forwarded verbatim — dedup semantics
     * are the platform's authority, the SDK makes no at-most-once promise.
     */
    public record TodoCreate(String targetPrincipalId, String prompt, String flowId, String requestMode,
                             Integer expiresInSeconds, String deliveryPolicy, String idempotencyKey) {

        public TodoCreate {
            if (targetPrincipalId == null || targetPrincipalId.isBlank()) {
                throw new IllegalArgumentException("targetPrincipalId is required");
            }
            if (prompt == null || prompt.isBlank()) {
                throw new IllegalArgumentException("prompt is required");
            }
            targetPrincipalId = targetPrincipalId.trim();
            prompt = prompt.trim();
            flowId = blankToNull(flowId);
            requestMode = blankToNull(requestMode);
            idempotencyKey = blankToNull(idempotencyKey);
            deliveryPolicy = blankToNull(deliveryPolicy);
            if (deliveryPolicy != null && !DELIVERY_QUEUE_UNTIL_ONLINE.equals(deliveryPolicy)
                    && !DELIVERY_FAIL_IF_OFFLINE.equals(deliveryPolicy)) {
                throw new IllegalArgumentException(
                        "deliveryPolicy must be queue_until_online or fail_if_offline");
            }
            if (expiresInSeconds != null && (expiresInSeconds < 1 || expiresInSeconds > MAX_EXPIRES_IN_SECONDS)) {
                throw new IllegalArgumentException(
                        "expiresInSeconds must be within 1.." + MAX_EXPIRES_IN_SECONDS);
            }
        }

        /** Minimal todo: backend defaults request_mode=agent, delivery_policy=queue_until_online. */
        public static TodoCreate of(String targetPrincipalId, String prompt) {
            return new TodoCreate(targetPrincipalId, prompt, null, null, null, null, null);
        }

        ObjectNode toJson() {
            ObjectNode payload = MAPPER.createObjectNode()
                    .put("target_principal_id", targetPrincipalId)
                    .put("prompt", prompt);
            if (flowId != null) payload.put("flow_id", flowId);
            if (requestMode != null) payload.put("request_mode", requestMode);
            if (expiresInSeconds != null) payload.put("expires_in_seconds", expiresInSeconds.intValue());
            if (deliveryPolicy != null) payload.put("delivery_policy", deliveryPolicy);
            if (idempotencyKey != null) payload.put("idempotency_key", idempotencyKey);
            return payload;
        }
    }

    /**
     * Reachability policy of {@code PUT /agents/client/principals/{id}/notification-policy},
     * against backend ReachabilityUpdate + validate_reachability (agent_principal/service.py:598).
     * Locally validated with the same rules so invalid policies fail before any HTTP call.
     */
    public record NotificationPolicy(List<String> channels, String preferredChannel,
                                     String quietHours, Integer maxNoticePerHour) {

        public NotificationPolicy {
            if (channels == null || channels.isEmpty() || !NOTICE_CHANNELS.containsAll(channels)) {
                throw new IllegalArgumentException("channels must be a non-empty subset of desktop_ws/voice/inbox");
            }
            channels = List.copyOf(channels);
            preferredChannel = preferredChannel == null || preferredChannel.isBlank() ? "auto" : preferredChannel;
            if (!"auto".equals(preferredChannel) && !NOTICE_CHANNELS.contains(preferredChannel)) {
                throw new IllegalArgumentException("preferredChannel must be auto/desktop_ws/voice/inbox");
            }
            quietHours = blankToNull(quietHours);
            if (quietHours != null && !quietHours.matches("\\d{2}:\\d{2}-\\d{2}:\\d{2}")) {
                throw new IllegalArgumentException("quietHours must use the HH:MM-HH:MM format");
            }
            if (quietHours != null) {
                String[] parts = quietHours.split("-", 2);
                requireClock(parts[0]);
                requireClock(parts[1]);
            }
            maxNoticePerHour = maxNoticePerHour == null ? 20 : maxNoticePerHour;
            if (maxNoticePerHour < 1 || maxNoticePerHour > MAX_NOTICE_PER_HOUR) {
                throw new IllegalArgumentException("maxNoticePerHour must be within 1.." + MAX_NOTICE_PER_HOUR);
            }
        }

        ObjectNode toJson() {
            ObjectNode payload = MAPPER.createObjectNode();
            ArrayNode array = payload.putArray("channels");
            channels.forEach(array::add);
            payload.put("preferred_channel", preferredChannel);
            if (quietHours != null) payload.put("quiet_hours", quietHours);
            else payload.putNull("quiet_hours");
            payload.put("max_notice_per_hour", maxNoticePerHour.intValue());
            return payload;
        }

        private static void requireClock(String value) {
            int hour = Integer.parseInt(value.substring(0, 2));
            int minute = Integer.parseInt(value.substring(3, 5));
            if (hour > 23 || minute > 59) {
                throw new IllegalArgumentException("quietHours must use the HH:MM-HH:MM format");
            }
        }
    }

    /**
     * PN-D2 (C-1 resolved): request body of {@code POST /agents/client/principals/notices},
     * field-for-field against backend ClientNoticeCreate (agent_principal_client.py).
     * Optional fields stay absent so backend defaults apply (intent=info, channel=auto,
     * ttl_seconds=86400, deliver_when_offline=true). The sender principal is fixed by the
     * backend from the credential account — there is deliberately no sender field here.
     *
     * <p>Dedup semantics are the platform's authority: a repeated {@code dedupKey} for the
     * same target returns the existing notification (201, same notification_id); the SDK
     * forwards the key verbatim and makes no at-most-once promise of its own.
     */
    public record NoticeCreate(String targetPrincipalId, String text, String intent, String channel,
                               String title, Integer ttlSeconds, String dedupKey, String correlationId,
                               Boolean deliverWhenOffline) {

        public NoticeCreate {
            if (targetPrincipalId == null || targetPrincipalId.isBlank()) {
                throw new IllegalArgumentException("targetPrincipalId is required");
            }
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("text is required");
            }
            targetPrincipalId = targetPrincipalId.trim();
            text = text.trim();
            intent = blankToNull(intent);
            if (intent != null && !NOTICE_INTENTS.contains(intent)) {
                throw new IllegalArgumentException("intent must be one of " + NOTICE_INTENTS);
            }
            channel = blankToNull(channel);
            if (channel != null && !"auto".equals(channel) && !NOTICE_CHANNELS.contains(channel)) {
                throw new IllegalArgumentException("channel must be auto/desktop_ws/voice/inbox");
            }
            title = blankToNull(title);
            dedupKey = blankToNull(dedupKey);
            correlationId = blankToNull(correlationId);
            if (ttlSeconds != null && (ttlSeconds < 1 || ttlSeconds > MAX_NOTICE_TTL_SECONDS)) {
                throw new IllegalArgumentException("ttlSeconds must be within 1.." + MAX_NOTICE_TTL_SECONDS);
            }
        }

        /** Minimal notice: backend defaults intent=info, channel=auto, ttl=86400, offline queueing on. */
        public static NoticeCreate of(String targetPrincipalId, String text) {
            return new NoticeCreate(targetPrincipalId, text, null, null, null, null, null, null, null);
        }

        ObjectNode toJson() {
            ObjectNode payload = MAPPER.createObjectNode()
                    .put("target_principal_id", targetPrincipalId)
                    .put("text", text);
            if (intent != null) payload.put("intent", intent);
            if (channel != null) payload.put("channel", channel);
            if (title != null) payload.put("title", title);
            if (ttlSeconds != null) payload.put("ttl_seconds", ttlSeconds.intValue());
            if (dedupKey != null) payload.put("dedup_key", dedupKey);
            if (correlationId != null) payload.put("correlation_id", correlationId);
            if (deliverWhenOffline != null) payload.put("deliver_when_offline", deliverWhenOffline.booleanValue());
            return payload;
        }
    }

    /**
     * Dispatch a todo to an assistant/agentbot principal. 201 with ClientCollaborationTaskRead
     * ({@code id} is the collaboration taskId). Error semantics (backend detail passed through
     * via {@link RestClient.RestException#getDetail()}, never invented):
     * 409 = idempotency conflict (same key, different canonical payload);
     * 403 = terminal rejection, nothing is left pending for approval: assistant owned by
     *       another account, contact-list denied, cross-account target that needs
     *       target-side human approval, task kind rejected, or principal disabled.
     *       Backend 40b1ad32e1 applies allow_from/deny_from admission here; its suspended
     *       approval is reachable only from the tool face (send_todo, assistant source),
     *       never from this account-credential REST face;
     * 400 = invalid target, never-connected principal, offline target under fail_if_offline,
     *       or invalid flow.
     */
    public JsonNode createTodo(TodoCreate request) throws Exception {
        return rest.post(BASE + "/todos", request.toJson());
    }

    /**
     * PN-D2 (C-1 resolved): send a notice to a principal. 201 with ClientNoticeRead
     * ({@code notification_id}, {@code sender_principal_id}, per-channel {@code deliveries}).
     * Cross-account admission/approval, quiet hours, target rate limits and dedup idempotency
     * are adjudicated by the backend notice service — the SDK adds no local policy on top.
     * Error semantics (backend detail passed through, never invented):
     * 403 = terminal rejection (cross-account target that needs target-side human approval,
     *       contact-list denied, or principal disabled); no approval is pending;
     * 400 = empty text, unsupported intent/channel, ttl out of range, rate limited;
     * 404 = target principal missing.
     */
    public JsonNode createNotice(NoticeCreate request) throws Exception {
        return rest.post(BASE + "/notices", request.toJson());
    }

    /** {@code {principal_id, reachability}}; 404 when the principal is missing or not owned by the caller. */
    public JsonNode getNotificationPolicy(String principalId) throws Exception {
        return rest.get(policyPath(principalId));
    }

    /** Returns the full AgentPrincipalRead of the updated principal; 400 on invalid reachability. */
    public JsonNode updateNotificationPolicy(String principalId, NotificationPolicy policy) throws Exception {
        return rest.put(policyPath(principalId), policy.toJson());
    }

    private static String policyPath(String principalId) {
        if (principalId == null || principalId.isBlank()) {
            throw new IllegalArgumentException("principalId is required");
        }
        return BASE + "/" + RestClient.pathSegment(principalId.trim()) + "/notification-policy";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}