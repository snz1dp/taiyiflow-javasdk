package io.taiyiflow.sdk.collaboration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Collaboration plugin for passive task reception.
 * Connects to WS /api/v1/agents/client/websocket and receives task dispatches.
 * Default disabled - enable explicitly via TaiyiAgent.builder().enableCollaboration().
 */
public class CollaborationPlugin {

    public static final String ROLE_COLLABORATION_WORKER = "collaboration_worker";
    public static final String ROLE_PRIMARY_CLI = "primary_cli";

    /** Human desktop terminal principal (persistentToken form); backend rejects assistant/agentbot self-reports. */
    public static final String CLIENT_TYPE_TEXT = "text";
    /** Service-account agent principal; default for apiKey/jwt gateway backend authentication (D4). */
    public static final String CLIENT_TYPE_AGENTBOT = "agentbot";
    /** Assistant principal; default when a tyac- principal credential is present (backend adjudicates by credential). */
    public static final String CLIENT_TYPE_ASSISTANT = "assistant";

    private static final Logger log = LoggerFactory.getLogger(CollaborationPlugin.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final long HEARTBEAT_INTERVAL_MS = 30_000;
    private static final long RECONNECT_DELAY_MS = 5_000;
    private static final long MAX_RECONNECT_DELAY_MS = 60_000;
    private static final long INBOUND_SILENCE_TIMEOUT_MS = 90_000;
    private static final int DEFAULT_NOTIFICATION_PAGE_LIMIT = 50;
    // Pages chained for one notification.recent replay burst, so a replay cannot monopolize the
    // listener thread. Oldest-first: beyond the cap the newest unread deliveries are not replayed.
    private static final int MAX_NOTIFICATION_PAGES = 20;
    private static final Duration REST_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    // PN-C: task.todo.v1 is gated by the backend TASK_KIND_CAPABILITIES map (dispatch and
    // queued redelivery both filter on it); coordination.v1 has no backend consumer yet and
    // is declared for forward compatibility with Electron. Unconditional for every client
    // type: todo targeting is adjudicated by principal kind, not by declared capabilities.
    private static final String WORKER_CAPABILITIES =
            "notification.v1,task.remote_task.v1,task.dialogue_subtask.v1,task.todo.v1,"
                    + "coordination.v1,agent_loop.resume.v1";

    private final String baseUrl;
    private final Supplier<String> accessToken;
    private final String role;
    private final String clientId;
    private final String deviceId;
    private final String instanceId;
    private final Map<String, String> credentialHeaders;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService taskExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
    private final Map<String, Long> dispatchedTaskVersions = new ConcurrentHashMap<>();
    private final Set<String> observedCliTunnelEvents = ConcurrentHashMap.newKeySet();
    // N-4 (D2=B): notification.read_sync is observed but not acted on (Java workers do not
    // implement multi-terminal read-sync consumption). Deduplicated "first info, then debug"
    // logging mirrors the CLI-tunnel event family so the drop is never silent.
    private final Set<String> observedReadSyncEvents = ConcurrentHashMap.newKeySet();

    private volatile WebSocket webSocket;
    // JDK WebSocket forbids overlapping sendText calls; serialize all outbound frames so a
    // taskExecutor report and a listener-thread pong can't race into IllegalStateException.
    private final Object sendLock = new Object();
    private volatile Consumer<TaskDispatch> taskHandler;
    private volatile Predicate<TaskDispatch> taskDispatchHandler;
    private volatile Consumer<TaskCancel> taskCancelHandler;
    private volatile Consumer<ScheduleCancel> scheduleCancelHandler;
    private volatile Consumer<JsonNode> taskSnapshotHandler;
    private volatile Consumer<ReleasePush> releaseHandler;
    private volatile Consumer<JsonNode> connectionReadyHandler;
    private volatile Consumer<String> kickedHandler;
    // OBS-XD-2: connection-error observer (handshake/connect failures). Consumers use the
    // sanitized summary for startup diagnostics; the raw Throwable is never exposed.
    private volatile Consumer<String> connectionErrorHandler;
    // OBS-2: runtime connection-error observer. Distinct from OBS-XD-2 (which covers local
    // handshake/connect failures): this fires on the server-pushed connection.error envelope
    // received over an established collaboration socket, carrying the platform's error_code
    // and human-readable message. Consumers use it for runtime diagnostics; registration is
    // optional and the raw payload is never exposed beyond the sanitized RuntimeConnectionError.
    private volatile Consumer<RuntimeConnectionError> runtimeConnectionErrorHandler;
    private volatile Consumer<JsonNode> notificationHandler;
    private final Set<String> seenNotificationDeliveries = Collections.newSetFromMap(
            Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 1000;
                }
            }));
    // SC-B2-SDK: schedule 取消补投按 cancel_request_id 端侧幂等（后端 Q4 定案：允许重复投递，
    // 端侧兜底丢弃）。有界 LRU 镜像 seenNotificationDeliveries，防止长期在线 worker 无界增长。
    private final Set<String> seenScheduleCancelRequests = Collections.newSetFromMap(
            Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 1000;
                }
            }));
    private volatile Consumer<ResumeRequest> resumeRequestedHandler;
    private volatile Consumer<JsonNode> checkpointStateHandler;
    private volatile Consumer<JsonNode> originAvailableHandler;
    private final Set<String> ackedResumeNotifications = Collections.newSetFromMap(
            Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 1000;
                }
            }));
    private final Map<String, Integer> checkpointVersions = new ConcurrentHashMap<>();
    private volatile int recentNotificationsLimit = DEFAULT_NOTIFICATION_PAGE_LIMIT;
    // Cursor of the latest notification.fetch_recent page request; a response echoing it cannot advance.
    private volatile String recentNotificationsCursor;
    private volatile int recentNotificationPages;
    private volatile String sessionId = "";
    // PN-B: handshake client-type self-report. Default "text" keeps the standalone-plugin
    // behavior unchanged; DigitalWorker overrides per auth form (D4).
    private volatile String clientType = CLIENT_TYPE_TEXT;
    // N-3: handshake device-name self-report (host name, truncated to 64 by the backend).
    // Optional; DigitalWorker defaults it to the host name. Consumed by the backend for
    // device online records and schedule list target_device_name.
    private volatile String deviceName;
    // PN-B: principal_id from connection.ready; null until the platform confirms the principal.
    private volatile String principalId;
    private volatile long lastInboundNanos = System.nanoTime();
    private volatile long expectedHeartbeatNanos;
    private volatile int reconnectAttempts;
    private volatile long heartbeatIntervalMillis = HEARTBEAT_INTERVAL_MS;
    private volatile long inboundSilenceTimeoutMillis = INBOUND_SILENCE_TIMEOUT_MS;

    public CollaborationPlugin(String baseUrl, String apiKey) {
        this(baseUrl, apiKey, ROLE_COLLABORATION_WORKER);
    }

    public CollaborationPlugin(String baseUrl, String apiKey, String role) {
        this(baseUrl, apiKey, role, UUID.randomUUID().toString(), null,
                ROLE_PRIMARY_CLI.equals(role) ? UUID.randomUUID().toString() : null, Map.of());
    }

    public CollaborationPlugin(String baseUrl, String apiKey, String role,
                               String clientId, String deviceId, String instanceId) {
        this(baseUrl, apiKey, role, clientId, deviceId, instanceId, Map.of());
    }

    public CollaborationPlugin(String baseUrl, String apiKey, String role,
                               String clientId, String deviceId, String instanceId,
                               Map<String, String> credentialHeaders) {
        this(baseUrl, () -> apiKey, role, clientId, deviceId, instanceId, credentialHeaders);
    }

    public CollaborationPlugin(String baseUrl, Supplier<String> accessToken, String role,
                               String clientId, String deviceId, String instanceId,
                               Map<String, String> credentialHeaders) {
        if (!ROLE_COLLABORATION_WORKER.equals(role) && !ROLE_PRIMARY_CLI.equals(role)) {
            throw new IllegalArgumentException("Unsupported collaboration role: " + role);
        }
        if (isBlank(clientId) && isBlank(deviceId)) {
            throw new IllegalArgumentException("clientId or deviceId is required");
        }
        if (ROLE_PRIMARY_CLI.equals(role) && isBlank(instanceId)) {
            throw new IllegalArgumentException("instanceId is required for primary_cli");
        }
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.accessToken = accessToken;
        this.role = role;
        this.clientId = clientId;
        this.deviceId = deviceId;
        this.instanceId = instanceId;
        this.credentialHeaders = Map.copyOf(credentialHeaders);
        // Backend (uvicorn) only speaks HTTP/1.1; the JDK default h2c upgrade is
        // rejected with "Invalid HTTP request received." (400).
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * Set handler for incoming task dispatches.
     */
    public CollaborationPlugin onTask(Consumer<TaskDispatch> handler) {
        this.taskHandler = handler;
        this.taskDispatchHandler = null;
        return this;
    }

    public CollaborationPlugin onTaskDispatch(Predicate<TaskDispatch> handler) {
        this.taskDispatchHandler = handler;
        this.taskHandler = null;
        return this;
    }

    public CollaborationPlugin onTaskCancel(Consumer<TaskCancel> handler) {
        this.taskCancelHandler = handler;
        return this;
    }

    /** SC-C: schedule 取消事件（schedule_task.cancel）注册入口，镜像 onTaskCancel。 */
    public CollaborationPlugin onScheduleCancel(Consumer<ScheduleCancel> handler) {
        this.scheduleCancelHandler = handler;
        return this;
    }

    public CollaborationPlugin onTaskSnapshot(Consumer<JsonNode> handler) {
        this.taskSnapshotHandler = handler;
        return this;
    }

    /**
     * Set handler for release push notifications.
     */
    public CollaborationPlugin onRelease(Consumer<ReleasePush> handler) {
        this.releaseHandler = handler;
        return this;
    }

    public CollaborationPlugin onConnectionReady(Consumer<JsonNode> handler) {
        this.connectionReadyHandler = handler;
        return this;
    }

    public CollaborationPlugin onKicked(Consumer<String> handler) {
        this.kickedHandler = handler;
        return this;
    }

    /**
     * OBS-XD-2: observer for collaboration WS connection errors (handshake failures such as
     * HTTP 401/403, connect resets). The handler receives a sanitized summary that never
     * contains credential material; consumers use it for startup diagnostics. Registration
     * is optional — without a handler the plugin behavior is unchanged.
     */
    public CollaborationPlugin onConnectionError(Consumer<String> handler) {
        this.connectionErrorHandler = handler;
        return this;
    }

    /**
     * OBS-2: observer for the server-pushed {@code connection.error} envelope received over an
     * established collaboration socket. Distinct from {@link #onConnectionError} (OBS-XD-2),
     * which covers local handshake/connect failures: this fires when the platform reports a
     * runtime error (invalid envelope, permission denied, task state conflict) carrying an
     * {@code error_code} and human-readable {@code message}. The handler receives a sanitized
     * {@link RuntimeConnectionError}; registration is optional and the raw payload is never
     * exposed. Handler failures are swallowed so diagnostics never break the receive loop.
     */
    public CollaborationPlugin onRuntimeConnectionError(Consumer<RuntimeConnectionError> handler) {
        this.runtimeConnectionErrorHandler = handler;
        return this;
    }

    /**
     * Set handler for notification.v1 deliveries. Each delivery is acknowledged automatically;
     * the handler sees the full platform delivery payload once per delivery_id.
     */
    public CollaborationPlugin onNotification(Consumer<JsonNode> handler) {
        this.notificationHandler = handler;
        return this;
    }

    /**
     * Set handler for agent_loop.resume.v1 resume requests. The handler owns the actual resume
     * and must acknowledge via {@link #sendResumeNotificationAck} once the resume stream is ready;
     * without a handler the plugin answers ignored_unsupported.
     */
    public CollaborationPlugin onResumeRequested(Consumer<ResumeRequest> handler) {
        this.resumeRequestedHandler = handler;
        return this;
    }

    /** Optional observer for agent_loop.checkpoint_state pushes (cross-instance takeover timing). */
    public CollaborationPlugin onCheckpointState(Consumer<JsonNode> handler) {
        this.checkpointStateHandler = handler;
        return this;
    }

    /** Optional observer for agent_loop.origin_available pushes (cross-instance takeover timing). */
    public CollaborationPlugin onOriginAvailable(Consumer<JsonNode> handler) {
        this.originAvailableHandler = handler;
        return this;
    }

    /**
     * Handshake client-type self-report (PN-B, decision D4). Must be configured before start.
     * The backend adjudicates the actual principal: tyac- credentials override the self-report;
     * service accounts (apiKey/jwt via gateway) resolve to agentbot even without a self-report;
     * human accounts (persistentToken) must stay "text" — self-reporting assistant/agentbot
     * without a credential is rejected by the backend (credential_required).
     */
    public CollaborationPlugin clientType(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("clientType must not be blank");
        }
        if (running.get()) {
            throw new IllegalStateException("clientType must be configured before start");
        }
        this.clientType = value;
        return this;
    }

    /**
     * N-3: handshake device-name self-report (host name). Must be configured before start.
     * The backend truncates to 64 characters and stores it in the device online record;
     * the schedule list exposes it as target_device_name. Optional — when unset the
     * handshake simply omits device-name.
     */
    public CollaborationPlugin deviceName(String value) {
        if (value != null && value.isBlank()) {
            throw new IllegalArgumentException("deviceName must not be blank when provided");
        }
        if (running.get()) {
            throw new IllegalStateException("deviceName must be configured before start");
        }
        this.deviceName = value;
        return this;
    }

    /** Principal confirmed by connection.ready; null before the first ready frame. */
    public String principalId() {
        return principalId;
    }

    public CollaborationPlugin activityTimeouts(Duration heartbeatInterval, Duration inboundSilenceTimeout) {
        if (heartbeatInterval == null || inboundSilenceTimeout == null
                || heartbeatInterval.isZero() || heartbeatInterval.isNegative()
                || inboundSilenceTimeout.isZero() || inboundSilenceTimeout.isNegative()
                || inboundSilenceTimeout.compareTo(heartbeatInterval) <= 0) {
            throw new IllegalArgumentException("Inbound silence timeout must be greater than heartbeat interval");
        }
        if (running.get()) {
            throw new IllegalStateException("Activity timeouts must be configured before start");
        }
        this.heartbeatIntervalMillis = heartbeatInterval.toMillis();
        this.inboundSilenceTimeoutMillis = inboundSilenceTimeout.toMillis();
        return this;
    }

    public void start() {
        if (!stopped.get() && running.compareAndSet(false, true)) {
            log.info("Starting collaboration plugin with role: {}", role);
            lastInboundNanos = System.nanoTime();
            expectedHeartbeatNanos = lastInboundNanos + TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis);
            connect();
            scheduler.scheduleAtFixedRate(this::sendHeartbeat,
                    heartbeatIntervalMillis, heartbeatIntervalMillis, TimeUnit.MILLISECONDS);
        }
    }

    public void stop() {
        stopped.set(true);
        if (running.compareAndSet(true, false)) {
            log.info("Stopping collaboration plugin");
            connected.set(false);
            WebSocket current = webSocket;
            webSocket = null;
            if (current != null) {
                current.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            }
            scheduler.shutdownNow();
            taskExecutor.shutdown();
        }
    }

    public boolean isConnected() {
        return connected.get();
    }

    public boolean isRunning() {
        return running.get();
    }

    public void sendSessionUpdate(String sessionId) {
        this.sessionId = sessionId == null ? "" : sessionId;
        if (connected.get()) {
            sendEnvelope("session.update", mapper.createObjectNode().put("session_id", this.sessionId));
        }
    }

    /**
     * Request the terminal's unread, unacknowledged notifications over WS; the platform replies
     * notification.recent (oldest first, one page) and re-delivers the page. Pages are chained by
     * the plugin through next_cursor until the newest delivery has been replayed. Backends without
     * unacked_only support ignore the field and filter by unread_only only.
     */
    public void fetchRecentNotifications(int limit, String cursor) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be within 1..100");
        }
        recentNotificationPages = 0;
        requestNotificationPage(limit, cursor);
    }

    private void requestNotificationPage(int limit, String cursor) {
        ObjectNode payload = mapper.createObjectNode().put("limit", limit).put("unread_only", true)
                .put("unacked_only", true);
        if (cursor != null && !cursor.isBlank()) {
            payload.put("cursor", cursor);
        }
        recentNotificationsLimit = limit;
        recentNotificationsCursor = cursor;
        sendEnvelope("notification.fetch_recent", payload);
    }

    /** Mark one delivery read on the platform (notification.read requires delivery_id). */
    public void markNotificationRead(String deliveryId) {
        if (deliveryId == null || deliveryId.isBlank()) {
            throw new IllegalArgumentException("deliveryId is required");
        }
        sendEnvelope("notification.read", mapper.createObjectNode().put("delivery_id", deliveryId));
    }

    /**
     * Posts a JSON body to a platform REST path with the caller's credentials and throws when the
     * platform did not accept the call. DigitalWorker wires its refresh-aware REST client, so a
     * 401 on a user session token re-exchanges it through the persistent token before the call
     * is retried; this module carries no credential-refresh logic of its own.
     */
    @FunctionalInterface
    public interface RestPoster {
        JsonNode post(String path, JsonNode body) throws Exception;
    }

    private volatile RestPoster restPoster;

    /** Re-exchanges the credential after a 401 handshake; failures are logged and the reconnect loop continues. */
    @FunctionalInterface
    public interface UnauthorizedRefresher {
        void refresh() throws Exception;
    }

    private volatile UnauthorizedRefresher unauthorizedRefresher;

    /** Supplies the REST route for resume-notification acks; without it the plugin posts with the current access token only. */
    public CollaborationPlugin restPoster(RestPoster poster) {
        this.restPoster = java.util.Objects.requireNonNull(poster, "poster");
        return this;
    }

    /**
     * A 401 handshake means the access token expired while the socket was up. Without a refresher an
     * idle worker never re-exchanges (no REST call triggers it) and keeps reconnecting with the stale token.
     */
    public CollaborationPlugin unauthorizedRefresher(UnauthorizedRefresher refresher) {
        this.unauthorizedRefresher = java.util.Objects.requireNonNull(refresher, "refresher");
        return this;
    }

    /**
     * Acknowledge a resume notification: REST first (the same call as Electron, independent of the
     * collaboration socket), falling back to the WS agent_loop.resume_notification_ack frame when
     * REST is unavailable. Only the fallback frame carries a result (accepted / already_running /
     * ignored_stale / ignored_expired / ignored_unsupported); the backend ignores it either way.
     *
     * @return true when the platform accepted the REST call or the frame reached a live socket.
     *     Redelivery of this notification_id is suppressed only then; otherwise the platform's
     *     next attempt must reach the handler again.
     */
    public boolean sendResumeNotificationAck(String notificationId, String checkpointId,
                                             int checkpointVersion, String result) {
        if (notificationId == null || notificationId.isBlank()
                || checkpointId == null || checkpointId.isBlank()) {
            throw new IllegalArgumentException("notificationId and checkpointId are required");
        }
        boolean settled = postResumeNotificationAck(notificationId, checkpointId, checkpointVersion);
        if (!settled) {
            ObjectNode payload = mapper.createObjectNode()
                    .put("notification_id", notificationId)
                    .put("checkpoint_id", checkpointId)
                    .put("checkpoint_version", checkpointVersion);
            if (result != null && !result.isBlank()) {
                payload.put("result", result);
            }
            settled = sendEnvelope("agent_loop.resume_notification_ack", payload);
        }
        if (settled) {
            ackedResumeNotifications.add(notificationId);
        }
        return settled;
    }

    private boolean postResumeNotificationAck(String notificationId, String checkpointId,
                                              int checkpointVersion) {
        try {
            ObjectNode body = mapper.createObjectNode()
                    .put("notification_id", notificationId)
                    .put("checkpoint_version", checkpointVersion);
            if (!isBlank(clientId)) {
                body.put("client_id", clientId);
            }
            if (!isBlank(deviceId)) {
                body.put("device_id", deviceId);
            }
            RestPoster poster = restPoster;
            if (poster != null) {
                poster.post("/api/v1/run/checkpoints/" + encode(checkpointId) + "/resume-notification-ack", body);
                return true;
            }
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/run/checkpoints/" + encode(checkpointId)
                            + "/resume-notification-ack"))
                    .timeout(REST_REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            credentialHeaders.forEach(request::header);
            String token = accessToken.get();
            if (token != null && !token.isBlank()
                    && credentialHeaders.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("Authorization"))) {
                request.header("Authorization", "Bearer " + token);
            }
            int status = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
            if (status < 200 || status >= 300) {
                log.debug("Resume notification ack REST returned {} for checkpoint {}; falling back to WS",
                        status, checkpointId);
                return false;
            }
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception exception) {
            log.debug("Resume notification ack REST failed for checkpoint {}; falling back to WS",
                    checkpointId, exception);
            return false;
        }
    }

    private void connect() {
        reconnectScheduled.set(false);
        if (!running.get()) {
            return;
        }
        log.debug("Connecting collaboration WS for client {}", clientId);
        WebSocket.Builder builder = httpClient.newWebSocketBuilder();
        applyHandshakeHeaders(builder);
        builder.buildAsync(URI.create(buildWebSocketUrl()), new CollaborationListener())
                .thenAccept(this::onConnected)
                .exceptionally(ex -> {
                    log.error("Collaboration WS connection failed", ex);
                    notifyConnectionError(ex);
                    refreshRejectedHandshake(ex);
                    scheduleReconnect();
                    return null;
                });
    }

    private void refreshRejectedHandshake(Throwable error) {
        UnauthorizedRefresher refresher = unauthorizedRefresher;
        if (refresher == null || !Integer.valueOf(401).equals(httpStatusIn(error))) {
            return;
        }
        try {
            refresher.refresh();
        } catch (Exception exception) {
            log.warn("Collaboration credential refresh failed: {}", exception.getClass().getSimpleName());
        }
    }

    void onConnected(WebSocket ws) {
        if (!running.get()) {
            ws.abort();
            return;
        }
        WebSocket previous = this.webSocket;
        if (previous != null && previous != ws) {
            ws.abort();
            return;
        }
        this.webSocket = ws;
        lastInboundNanos = System.nanoTime();
        if (!running.get()) {
            if (this.webSocket == ws) {
                this.webSocket = null;
            }
            ws.abort();
            return;
        }
        log.info("Collaboration WS opened; waiting for connection.ready");
    }

    private void scheduleReconnect() {
        connected.set(false);
        if (running.get() && reconnectScheduled.compareAndSet(false, true)) {
            long delay = reconnectDelayMillis(reconnectAttempts++);
            try {
                scheduler.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                reconnectScheduled.set(false);
            }
        }
    }

    /**
     * OBS-XD-2: notify the optional connection-error observer with a sanitized summary.
     * The raw Throwable is never handed to consumers — JDK WebSocket handshake failures
     * (CheckFailedException) may embed response headers in their message, so only the
     * exception class name and an optional HTTP status code are surfaced. Handler failures
     * are swallowed: diagnostics must never break the reconnect loop.
     */
    private void notifyConnectionError(Throwable error) {
        Consumer<String> handler = connectionErrorHandler;
        if (handler == null || error == null) {
            return;
        }
        try {
            handler.accept(connectionErrorSummary(error));
        } catch (RuntimeException ignored) {
            log.debug("Collaboration connection-error handler failed", ignored);
        }
    }

    /**
     * Sanitized connection-error summary: exception class name plus an HTTP status code when
     * the failure chain carries one (JDK WebSocket 401/403 handshake rejections). Never
     * contains credential material — the raw exception message is intentionally not used.
     */
    static String connectionErrorSummary(Throwable error) {
        StringBuilder summary = new StringBuilder(error.getClass().getSimpleName());
        Integer status = httpStatusIn(error);
        if (status != null) {
            summary.append(" (HTTP ").append(status).append(')');
        }
        return summary.toString();
    }

    /**
     * Walk the cause chain looking for a JDK WebSocket handshake rejection whose message
     * carries an HTTP status (CheckFailedException: "Unexpected HTTP response status code 401").
     * ExecutionException/CompletionException wrappers are unwrapped first. Returns null when no
     * status is found; the message itself is never surfaced.
     */
    private static Integer httpStatusIn(Throwable error) {
        Throwable current = unwrap(error);
        int depth = 0;
        while (current != null && depth < 10) {
            String message = current.getMessage();
            if (message != null) {
                // JDK CheckFailedException: "Unexpected HTTP response status code 401".
                // Extract the trailing 3-digit status; never surface the raw message.
                java.util.regex.Matcher matcher =
                        HTTP_STATUS_PATTERN.matcher(message);
                if (matcher.find()) {
                    return Integer.parseInt(matcher.group(1));
                }
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private static final java.util.regex.Pattern HTTP_STATUS_PATTERN =
            java.util.regex.Pattern.compile("(?:status code|response code|HTTP/)\\s*(\\d{3})");

    /** Unwrap CompletionException/ExecutionException wrappers so the real cause is visible. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null && depth < 5) {
            current = current.getCause();
            depth++;
        }
        return current;
    }

    static long reconnectDelayMillis(int attempt) {
        long ceiling = Math.min(MAX_RECONNECT_DELAY_MS,
                RECONNECT_DELAY_MS * (1L << Math.min(Math.max(attempt, 0), 4)));
        long minimum = ceiling / 2;
        return minimum + java.util.concurrent.ThreadLocalRandom.current().nextLong(ceiling - minimum + 1);
    }

    void sendHeartbeat() {
        long now = System.nanoTime();
        long heartbeatNanos = TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis);
        if (now - expectedHeartbeatNanos > heartbeatNanos * 2) {
            lastInboundNanos = now;
            expectedHeartbeatNanos = now + heartbeatNanos;
            return;
        }
        expectedHeartbeatNanos = now + heartbeatNanos;
        if (!connected.get()) {
            return;
        }
        if (now - lastInboundNanos > TimeUnit.MILLISECONDS.toNanos(inboundSilenceTimeoutMillis)) {
            log.warn("Collaboration WS inbound silence exceeded {} ms", inboundSilenceTimeoutMillis);
            connected.set(false);
            WebSocket current = webSocket;
            webSocket = null;
            if (current != null) {
                current.abort();
            }
            scheduleReconnect();
            return;
        }
        sendEnvelope("connection.ping", mapper.createObjectNode());
    }

    private void fetchRecentTasks() {
        fetchRecentTasks(0);
    }

    /**
     * SC-C/D3: tasks.recent 改偏移量分页——请求带 offset（缺省 0），响应带 tasks/offset/limit/total。
     * 旧游标字段 next_cursor 后端已不再返回，翻页直到 offset+limit >= total 或 tasks 为空。
     */
    private void fetchRecentTasks(int offset) {
        ObjectNode payload = mapper.createObjectNode().put("limit", 20).put("offset", Math.max(offset, 0));
        sendEnvelope("tasks.fetch_recent", payload);
    }

    /**
     * SC-B2-SDK: schedule 离线取消补投拉取——请求 schedule_runs.fetch_recent（offset/limit，
     * 后端 Q4 定案：默认 20、上限 100，按 cancel_requested_at + run_record_id 从新到旧排序）。
     * 响应 schedule_runs.recent 带 runs/offset/limit/total，翻页口径与 tasks.recent 一致。
     */
    private void fetchRecentScheduleRuns(int offset) {
        ObjectNode payload = mapper.createObjectNode().put("limit", 20).put("offset", Math.max(offset, 0));
        sendEnvelope("schedule_runs.fetch_recent", payload);
    }

    public void sendTaskAck(String taskId) {
        sendTaskAck(taskId, null);
    }

    public void sendTaskAck(String taskId, Long expectedVersion) {
        ObjectNode payload = mapper.createObjectNode().put("task_id", taskId);
        putVersion(payload, expectedVersion);
        sendEnvelope("task.ack", payload);
    }

    public void sendTaskResult(String taskId, Object result) {
        sendTaskResult(taskId, result, null);
    }

    public void sendTaskResult(String taskId, Object result, Long expectedVersion) {
        ObjectNode payload = mapper.createObjectNode().put("task_id", taskId);
        payload.set("result", mapper.valueToTree(result));
        putVersion(payload, expectedVersion);
        sendEnvelope("task.result", payload);
    }

    public void sendTaskError(String taskId, String error) {
        sendTaskError(taskId, error, null);
    }

    public void sendTaskError(String taskId, String error, Long expectedVersion) {
        ObjectNode payload = mapper.createObjectNode()
                .put("task_id", taskId)
                .put("error", error);
        putVersion(payload, expectedVersion);
        sendEnvelope("task.error", payload);
    }

    public void sendTaskStatus(String taskId, String status) {
        sendTaskStatus(taskId, status, null);
    }

    public void sendTaskStatus(String taskId, String status, Long expectedVersion) {
        sendTaskStatus(taskId, status, expectedVersion, null);
    }

    public void sendTaskStatus(String taskId, String status, Long expectedVersion, JsonNode statusPayload) {
        if (webSocket == null) {
            // D-AI4-CANCEL：终态确认必须可送达；WS 未建立时抛异常让调用方进入
            // REPORT_UNKNOWN 补偿路径，而不是静默丢弃（send 对 null socket 会静默返回）。
            // 以 socket 存在性为准（与 send 的实际投递条件一致），不依赖 connected 握手标志。
            throw new IllegalStateException("Collaboration WS not connected; task.status undeliverable");
        }
        ObjectNode payload = mapper.createObjectNode()
                .put("task_id", taskId)
                .put("status", status);
        putVersion(payload, expectedVersion);
        if (statusPayload != null) {
            payload.set("status_payload", statusPayload);
        }
        sendEnvelope("task.status", payload);
    }

    public void sendScheduleAck(String scheduleId, String runRecordId) {
        sendScheduleEnvelope("task.ack", scheduleId, runRecordId, null, null, null, null, null);
    }

    public void sendScheduleStatus(String scheduleId, String runRecordId, String status) {
        sendScheduleStatus(scheduleId, runRecordId, status, null);
    }

    public void sendScheduleStatus(String scheduleId, String runRecordId, String status, Long durationMs) {
        sendScheduleEnvelope("task.status", scheduleId, runRecordId, status, null, null, durationMs, null);
    }

    /** SC-C/D6: cancelled 终态回报带 cancel_request_id（后端 _record_schedule_task_feedback 白名单消费）。 */
    public void sendScheduleStatus(String scheduleId, String runRecordId, String status, Long durationMs,
                                   String cancelRequestId) {
        sendScheduleEnvelope("task.status", scheduleId, runRecordId, status, null, null, durationMs, cancelRequestId);
    }

    public void sendScheduleResult(String scheduleId, String runRecordId, Object result) {
        sendScheduleEnvelope("task.result", scheduleId, runRecordId, null, result, null, null, null);
    }

    public void sendScheduleError(String scheduleId, String runRecordId, String error) {
        sendScheduleEnvelope("task.error", scheduleId, runRecordId, null, null, error, null, null);
    }

    private void sendScheduleEnvelope(String event, String scheduleId, String runRecordId,
                                      String status, Object result, String error, Long durationMs,
                                      String cancelRequestId) {
        ObjectNode payload = mapper.createObjectNode()
                .put("schedule_id", scheduleId)
                .put("run_record_id", runRecordId)
                .put("task_type", "schedule");
        // SC-E 修复：后端 validate_client_event 要求 task.status 事件必须包含 task_id 字段，
        // schedule 任务没有独立 task_id，使用 run_record_id 作为占位值满足验证要求。
        payload.put("task_id", runRecordId);
        if (status != null) {
            payload.put("status", status);
        }
        if (result != null) {
            payload.set("result", mapper.valueToTree(result));
        }
        if (error != null) {
            payload.put("error", error);
        }
        if (durationMs != null && durationMs > 0) {
            payload.put("duration_ms", durationMs);
        }
        // O-4 反证口径：cancel_request_id 为可选字段，缺省时封套与旧版完全一致（旧后端静默忽略）。
        if (cancelRequestId != null && !cancelRequestId.isBlank()) {
            payload.put("cancel_request_id", cancelRequestId);
        }
        sendEnvelope(event, payload);
    }

    boolean sendEnvelope(String event, JsonNode payload) {
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("type", ROLE_PRIMARY_CLI.equals(role) ? "primary_cli" : "collaboration");
        envelope.put("event", event);
        envelope.set("payload", payload);
        return send(envelope);
    }

    /** @return false when no socket is attached or the frame could not be handed to it. */
    boolean send(JsonNode envelope) {
        WebSocket current = webSocket;
        if (current == null) {
            return false;
        }
        try {
            String text = mapper.writeValueAsString(envelope);
            synchronized (sendLock) {
                current.sendText(text, true).join();
            }
            return true;
        } catch (Exception e) {
            log.error("Failed to send collaboration message", e);
            return false;
        }
    }

    /**
     * Apply handshake headers: credential headers first, then Authorization Bearer.
     * R5 缺陷修复：生产网关（长沙慧码至一AI服务融合网关）对 WS 握手只认 Authorization: Bearer 头，
     * 不识别令牌 query（未带头时 302 重定向到登录页，SDK 侧表现为 403）。
     * 与 REST 通道一致携带 Bearer 头；每次连接动态取最新 token，重连不缓存过期凭证。
     * 令牌 query 已移除：后端身份解析只读 headers，query 无兼容价值且徒增泄漏面。
     * 显式 credentialHeaders 中的 Authorization 优先（与对话 WS 一致）。
     */
    void applyHandshakeHeaders(WebSocket.Builder builder) {
        credentialHeaders.forEach(builder::header);
        String token = accessToken.get();
        if (token != null && !token.isBlank()
                && credentialHeaders.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("Authorization"))) {
            builder.header("Authorization", "Bearer " + token);
        }
    }

    String buildWebSocketUrl() {
        String base = baseUrl;
        if (base.startsWith("https://")) {
            base = "wss://" + base.substring(8);
        } else if (base.startsWith("http://")) {
            base = "ws://" + base.substring(7);
        } else if (!base.startsWith("ws://") && !base.startsWith("wss://")) {
            base = "wss://" + base;
        }
        // 认证走 Authorization: Bearer 头（见 connect()），URL 不再携带令牌 query。
        // 后端身份解析只读 headers，直连后端场景同样依赖 credentialHeaders，query 无兼容价值。
        Map<String, String> query = new LinkedHashMap<>();
        if (!isBlank(clientId)) {
            query.put("client-id", clientId);
        }
        if (!isBlank(deviceId)) {
            query.put("device-id", deviceId);
        }
        query.put("connection-role", role);
        query.put("device-type", "java");
        query.put("client-type", clientType);
        if (!isBlank(instanceId)) {
            query.put("instance-id", instanceId);
        }
        // N-3: device-name self-report (host name); backend truncates to 64 chars.
        if (!isBlank(deviceName)) {
            query.put("device-name", deviceName);
        }
        if (ROLE_COLLABORATION_WORKER.equals(role)) {
            query.put("capabilities", WORKER_CAPABILITIES);
        }
        StringBuilder url = new StringBuilder(base)
                .append("/api/v1/agents/client/websocket?");
        query.forEach((key, value) -> {
            if (url.charAt(url.length() - 1) != '?') {
                url.append('&');
            }
            url.append(encode(key)).append('=').append(encode(value));
        });
        return url.toString();
    }

    private class CollaborationListener implements WebSocket.Listener {
        private final StringBuilder textBuffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            if (!running.get()) {
                webSocket.abort();
                return;
            }
            WebSocket current = CollaborationPlugin.this.webSocket;
            if (current != null && current != webSocket) {
                webSocket.abort();
                return;
            }
            CollaborationPlugin.this.webSocket = webSocket;
            lastInboundNanos = System.nanoTime();
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (!running.get() || webSocket != CollaborationPlugin.this.webSocket) {
                return null;
            }
            textBuffer.append(data);
            if (last) {
                String message = textBuffer.toString();
                textBuffer.setLength(0);
                handleMessage(message);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            log.info("Collaboration WS closed: {} {}", statusCode, reason);
            if (webSocket == CollaborationPlugin.this.webSocket) {
                CollaborationPlugin.this.webSocket = null;
                scheduleReconnect();
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.error("Collaboration WS error", error);
            if (webSocket == CollaborationPlugin.this.webSocket) {
                CollaborationPlugin.this.webSocket = null;
                notifyConnectionError(error);
                scheduleReconnect();
            }
        }
    }

    void handleMessage(String json) {
        lastInboundNanos = System.nanoTime();
        try {
            JsonNode envelope = mapper.readTree(json);
            String event = envelope.path("event").asText("");
            JsonNode payload = envelope.path("payload");
            switch (event) {
                case "connection.ready" -> handleConnectionReady(payload);
                case "task.dispatch" -> handleTaskDispatch(payload);
                case "task.cancel" -> handleTaskCancel(payload);
                case "schedule_task.cancel" -> handleScheduleTaskCancel(payload);
                case "primary_task.dispatch" -> handlePrimaryTaskDispatch(payload);
                case "schedule_task.dispatch" -> handleScheduleTaskDispatch(payload);
                case "tasks.recent" -> handleRecentTasks(payload);
                case "schedule_runs.recent" -> handleRecentScheduleRuns(payload);
                case "connection.kicked" -> {
                    String reason = payload.path("reason").asText("Kicked by platform");
                    log.warn("Kicked from collaboration connection: {}", reason);
                    stop();
                    if (kickedHandler != null) {
                        kickedHandler.accept(reason);
                    }
                }
                // OBS-2: server-pushed runtime connection error (invalid envelope / permission
                // denied / task state conflict). Surface error_code + message instead of dropping
                // the payload in the default branch; observe-and-log, never breaks the loop.
                case "connection.error" -> handleRuntimeConnectionError(payload);
                case "release.push" -> handleReleasePush(payload);
                case "notification.deliver" -> handleNotificationDeliver(payload);
                case "notification.recent" -> handleNotificationRecent(payload);
                // N-4 (D2=B): read_sync is a multi-terminal read-sync broadcast. Java workers
                // declare notification.v1 but do not consume it (no snooze/read-sync UX need);
                // observe-and-log instead of silently dropping. First occurrence INFO, rest DEBUG.
                case "notification.read_sync" -> {
                    if (observedReadSyncEvents.add("read_sync")) {
                        log.info("Ignoring notification.read_sync for role={}, clientId={}, deviceId={}; " +
                                "Java workers do not implement multi-terminal read-sync consumption", role, clientId, deviceId);
                    } else {
                        log.debug("Ignoring notification.read_sync (role={}, clientId={}, deviceId={})", role, clientId, deviceId);
                    }
                }
                case "agent_loop.resume_requested" -> handleResumeRequested(payload);
                case "agent_loop.checkpoint_state" -> handleCheckpointState(payload);
                case "agent_loop.origin_available" -> {
                    Consumer<JsonNode> handler = originAvailableHandler;
                    if (handler != null) {
                        handler.accept(payload);
                    }
                }
                // CLI-tunnel event family (primary_cli agent loop persistence/broadcast) is
                // intentionally not implemented by Java workers; see docs/collaboration.md.
                case "agent_loop.persistence_activate", "agent_loop.persistence_active", "agent_loop.event" -> {
                    if (observedCliTunnelEvents.add(event)) {
                        log.info("Ignoring unsupported CLI-tunnel event {} for role={}, clientId={}, deviceId={}; " +
                                "Java workers do not implement agent-loop persistence/broadcast", event, role, clientId, deviceId);
                    } else {
                        log.debug("Ignoring CLI-tunnel agent_loop event: {}", event);
                    }
                }
                case "connection.ping" -> sendEnvelope("connection.pong", mapper.createObjectNode());
                case "connection.pong" -> log.trace("Received pong");
                default -> log.debug("Unhandled collaboration event: {}", event);
            }
        } catch (Exception e) {
            log.error("Failed to handle collaboration message", e);
        }
    }

    private void handleConnectionReady(JsonNode payload) {
        if (stopped.get()) {
            return;
        }
        connected.set(true);
        reconnectAttempts = 0;
        lastInboundNanos = System.nanoTime();
        // PN-B: the platform confirms the resolved principal in connection.ready
        // (client/service.py:644-657). Absent field keeps the previous value (older backends).
        String readyPrincipalId = payload.path("principal_id").asText(null);
        if (readyPrincipalId != null && !readyPrincipalId.isBlank()) {
            principalId = readyPrincipalId;
        }
        log.info("Collaboration connection ready for client {}", payload.path("client_id").asText(clientId));
        if (!sessionId.isBlank()) {
            sendSessionUpdate(sessionId);
        }
        if (ROLE_COLLABORATION_WORKER.equals(role)) {
            fetchRecentTasks();
            // SC-B2-SDK: 重连后并列拉取 schedule 取消补投（后端 Q4 定案：worker 主动 fetch，
            // 只补投取消字段已持久化且未终态的记录；端侧按 cancel_request_id 幂等）。
            fetchRecentScheduleRuns(0);
        }
        Consumer<JsonNode> handler = connectionReadyHandler;
        if (handler != null) {
            // The ready handler may flush reports and run recovery REST rounds; keep that blocking
            // work off the WS listener thread so inbound frames keep flowing.
            taskExecutor.submit(() -> {
                try {
                    handler.accept(payload);
                } catch (RuntimeException exception) {
                    log.error("Connection ready handler failed", exception);
                }
            });
        }
    }

    private void handleTaskDispatch(JsonNode payload) {
        if (taskHandler == null && taskDispatchHandler == null) {
            log.warn("No task handler registered, ignoring task dispatch");
            return;
        }
        if (payload.path("task_id").asText("").isBlank()
                && !payload.path("schedule_id").asText("").isBlank()
                && !payload.path("run_record_id").asText("").isBlank()) {
            handleScheduleTaskDispatch(payload);
            return;
        }
        String taskId = payload.path("task_id").asText("");
        if (taskId.isBlank()) {
            return;
        }
        long version = payload.path("version").asLong(0);
        Long previous = dispatchedTaskVersions.putIfAbsent(taskId, version);
        if (previous != null && (version == 0 || previous >= version)) {
            log.debug("Ignoring duplicate task dispatch: {}", taskId);
            return;
        }
        if (previous != null) {
            dispatchedTaskVersions.put(taskId, version);
        }

        TaskDispatch task = taskFromPayload(payload, "task");
        Long expectedVersion = "user".equals(payload.path("source_principal_type").asText("user"))
                ? null : version;
        if (submitTask(task)) {
            sendTaskAck(taskId, expectedVersion);
        } else if (previous == null) {
            dispatchedTaskVersions.remove(taskId, version);
        } else {
            dispatchedTaskVersions.put(taskId, previous);
        }
    }

    private void handleTaskCancel(JsonNode payload) {
        Consumer<TaskCancel> handler = taskCancelHandler;
        if (handler == null) {
            log.warn("No task cancel handler registered, ignoring task cancel");
            return;
        }
        TaskCancel cancel = new TaskCancel();
        cancel.taskId = text(payload, "task_id");
        cancel.taskKind = text(payload, "task_kind");
        cancel.version = payload.path("version").asLong(0);
        cancel.sourcePrincipalType = text(payload, "source_principal_type");
        cancel.correlationId = text(payload, "correlation_id");
        cancel.cancelRequestId = text(payload, "cancel_request_id");
        cancel.cancelRequestedAt = text(payload, "cancel_requested_at");
        cancel.payload = payload;
        handler.accept(cancel);
    }

    /** SC-C: schedule_task.cancel 事件——以 run_record_id 为取消锚点（D1），转发 scheduleCancelHandler。 */
    private void handleScheduleTaskCancel(JsonNode payload) {
        Consumer<ScheduleCancel> handler = scheduleCancelHandler;
        if (handler == null) {
            log.warn("No schedule cancel handler registered, ignoring schedule_task.cancel");
            return;
        }
        String runRecordId = text(payload, "run_record_id");
        if (runRecordId.isBlank()) {
            log.warn("Ignoring schedule_task.cancel without run_record_id");
            return;
        }
        ScheduleCancel cancel = new ScheduleCancel();
        cancel.scheduleId = text(payload, "schedule_id");
        cancel.runRecordId = runRecordId;
        cancel.cancelRequestId = text(payload, "cancel_request_id");
        cancel.cancelRequestedAt = text(payload, "cancel_requested_at");
        cancel.payload = payload;
        handler.accept(cancel);
    }

    private void handlePrimaryTaskDispatch(JsonNode payload) {
        TaskDispatch task = taskFromPayload(payload, "primary");
        task.instanceId = text(payload, "instance_id");
        submitTask(task);
    }

    private void handleScheduleTaskDispatch(JsonNode payload) {
        if (taskHandler == null && taskDispatchHandler == null) {
            log.warn("No task handler registered, ignoring schedule dispatch");
            return;
        }
        String scheduleId = text(payload, "schedule_id");
        String runRecordId = text(payload, "run_record_id");
        if (scheduleId.isBlank() || runRecordId.isBlank()) {
            log.warn("Ignoring schedule dispatch without schedule_id or run_record_id");
            return;
        }
        String dedupeKey = "schedule:" + runRecordId;
        if (dispatchedTaskVersions.putIfAbsent(dedupeKey, 0L) != null) {
            return;
        }
        TaskDispatch task = taskFromPayload(payload, "schedule");
        if (submitTask(task)) {
            sendScheduleAck(scheduleId, runRecordId);
        } else {
            dispatchedTaskVersions.remove(dedupeKey, 0L);
        }
    }

    private void handleRecentTasks(JsonNode payload) {
        JsonNode tasks = payload.path("tasks");
        if (!tasks.isArray()) {
            return;
        }
        for (JsonNode task : tasks) {
            if (taskSnapshotHandler != null) {
                taskSnapshotHandler.accept(task);
            }
            String status = task.path("status").asText("");
            if ("pending".equals(status) && !task.hasNonNull("cancel_requested_at")) {
                handleTaskDispatch(task);
            }
        }
        // SC-C/D3: 偏移量分页——响应带 offset/limit/total，翻页直到取满 total 或无更多数据。
        // 已知限制（后端 D2/D3 定案）：翻页期间记录变终态会漏一条，下次重连从 offset=0 补上。
        int limit = payload.path("limit").asInt(20);
        int offset = payload.path("offset").asInt(0);
        int total = payload.path("total").asInt(-1);
        if (tasks.size() == 0) {
            return;
        }
        int nextOffset = offset + tasks.size();
        if (total >= 0 ? nextOffset < total : tasks.size() == limit) {
            fetchRecentTasks(nextOffset);
        }
    }

    /**
     * SC-B2-SDK: schedule_runs.recent 消费——离线期间持久化的取消请求补投。
     * 契约（后端确认文档 §六 C-1b）：runs 每项与 schedule_task.cancel payload 字段一致
     * （schedule_id/run_record_id/cancel_request_id/cancel_requested_at），复用同一处理分支。
     * Q3=A 只补投取消：无 cancel_request_id 的记录跳过（后端查询已过滤，SDK 双保险）。
     * Q4 幂等：按 cancel_request_id 端侧丢弃重复补投；翻页漏项由下次重连 offset=0 拉取补上。
     */
    private void handleRecentScheduleRuns(JsonNode payload) {
        JsonNode runs = payload.path("runs");
        if (!runs.isArray()) {
            return;
        }
        Consumer<ScheduleCancel> handler = scheduleCancelHandler;
        if (handler == null) {
            log.warn("No schedule cancel handler registered, ignoring schedule_runs.recent "
                    + "(cancellations persisted server-side, will be re-fetched on next reconnect)");
            return;
        }
        for (JsonNode run : runs) {
            String runRecordId = text(run, "run_record_id");
            String cancelRequestId = text(run, "cancel_request_id");
            if (runRecordId.isBlank()) {
                log.warn("Ignoring schedule_runs.recent item without run_record_id");
                continue;
            }
            if (cancelRequestId.isBlank()) {
                // Q3=A：补投通道只服务取消语义；无取消字段的记录不属于本期范围。
                continue;
            }
            if (!seenScheduleCancelRequests.add(cancelRequestId)) {
                log.debug("Duplicate schedule cancel re-delivery ignored: cancel_request_id={}", cancelRequestId);
                continue;
            }
            ScheduleCancel cancel = new ScheduleCancel();
            cancel.scheduleId = text(run, "schedule_id");
            cancel.runRecordId = runRecordId;
            cancel.cancelRequestId = cancelRequestId;
            cancel.cancelRequestedAt = text(run, "cancel_requested_at");
            cancel.payload = run;
            try {
                handler.accept(cancel);
            } catch (RuntimeException exception) {
                log.error("Schedule cancel handler failed for run {}", runRecordId, exception);
            }
        }
        // 偏移量翻页——与 tasks.recent 同口径：offset += len(runs) 直到取满 total 或空页。
        // 已知限制（后端 Q4 定案）：翻页期间记录变终态会漏一条，下次重连从 offset=0 补上。
        int limit = payload.path("limit").asInt(20);
        int offset = payload.path("offset").asInt(0);
        int total = payload.path("total").asInt(-1);
        if (runs.size() == 0) {
            return;
        }
        int nextOffset = offset + runs.size();
        if (total >= 0 ? nextOffset < total : runs.size() == limit) {
            fetchRecentScheduleRuns(nextOffset);
        }
    }

    public static TaskDispatch taskFromPayload(JsonNode payload, String taskType) {
        JsonNode command = payload.path("command_payload").isObject() ? payload.path("command_payload")
                : payload.path("command").isObject() ? payload.path("command") : payload;
        TaskDispatch task = new TaskDispatch();
        task.taskId = text(payload, "task_id");
        if (task.taskId.isBlank()) task.taskId = text(payload, "id");
        task.taskKind = text(payload, "task_kind");
        task.taskType = taskType;
        task.version = payload.path("version").asLong(0);
        task.flowId = firstText(command, payload, "flow_id");
        task.inputValue = firstText(command, payload, "input_value");
        if (task.inputValue.isBlank()) {
            task.inputValue = firstText(command, payload, "prompt");
        }
        task.sessionId = firstText(command, payload, "session_id");
        task.childSessionId = firstText(command, payload, "child_session_id");
        task.childRunId = firstText(command, payload, "child_run_id");
        if ("dialogue_subtask".equals(task.taskKind) && !task.childSessionId.isBlank()) {
            task.sessionId = task.childSessionId;
        }
        task.sourceSessionId = text(payload, "source_session_id");
        task.sourceRunId = text(payload, "source_run_id");
        task.sourceMessageId = text(payload, "source_message_id");
        task.scheduleId = text(payload, "schedule_id");
        task.runRecordId = text(payload, "run_record_id");
        task.requestMode = firstText(command, payload, "request_mode");
        // Attachments (backend dispatch_todo_task command_payload.files): upload-relative paths in
        // the same shape as the chat request's files; absent, empty or all-blank stays null.
        JsonNode filesNode = command.path("files");
        if (filesNode.isArray()) {
            List<String> files = new ArrayList<>();
            for (JsonNode file : filesNode) {
                if (file.isTextual() && !file.asText().isBlank()) {
                    files.add(file.asText());
                }
            }
            task.files = files.isEmpty() ? null : files;
        }
        // PN-C: observation-only todo fields (backend dispatch_todo_task command_payload).
        // Never used for execution decisions; notify_on_terminal is consumed server-side.
        String targetPrincipalId = firstText(command, payload, "target_principal_id");
        task.targetPrincipalId = targetPrincipalId.isBlank() ? null : targetPrincipalId;
        // Caller identity (backend _build_dispatch_payload top level). source_principal_id
        // is a principal id only for source_principal_type=agent; the user form carries a
        // raw userid (create_task normalization) and must never be used as a principal id.
        String sourcePrincipalType = text(payload, "source_principal_type");
        task.sourcePrincipalType = sourcePrincipalType.isBlank() ? null : sourcePrincipalType;
        String sourcePrincipalId = text(payload, "source_principal_id");
        task.sourcePrincipalId = sourcePrincipalId.isBlank() ? null : sourcePrincipalId;
        JsonNode notifyNode = command.path("notify_on_terminal");
        if (!notifyNode.isMissingNode() && !notifyNode.isNull()) {
            task.notifyOnTerminal = notifyNode.isBoolean() ? notifyNode.asBoolean()
                    : Boolean.parseBoolean(notifyNode.asText(""));
        }
        task.payload = payload;
        return task;
    }

    private boolean submitTask(TaskDispatch task) {
        Predicate<TaskDispatch> dispatchHandler = taskDispatchHandler;
        if (dispatchHandler != null) {
            try {
                boolean accepted = dispatchHandler.test(task);
                if (!accepted) {
                    log.warn("Worker rejected {} dispatch {}", task.taskType, task.taskId);
                }
                return accepted;
            } catch (RuntimeException e) {
                log.warn("Failed to submit {} dispatch {}", task.taskType, task.taskId, e);
                return false;
            }
        }
        Consumer<TaskDispatch> handler = taskHandler;
        if (handler == null) {
            log.warn("No task handler registered, ignoring {} dispatch", task.taskType);
            return false;
        }
        try {
            taskExecutor.submit(() -> handler.accept(task));
            return true;
        } catch (RuntimeException e) {
            log.warn("Failed to submit {} dispatch {}", task.taskType, task.taskId, e);
            return false;
        }
    }

    private void handleReleasePush(JsonNode payload) {
        Consumer<ReleasePush> handler = releaseHandler;
        if (handler == null) {
            return;
        }
        ReleasePush release = new ReleasePush();
        release.version = text(payload, "version");
        release.payload = payload;
        handler.accept(release);
    }

    /**
     * OBS-2: handle the server-pushed {@code connection.error} envelope. Extracts the platform's
     * {@code error_code} and human-readable {@code message}, logs at WARN so the reason is no
     * longer swallowed by the default branch, and forwards a sanitized {@link RuntimeConnectionError}
     * to the optional observer. Handler failures are swallowed: diagnostics must never break the
     * receive loop. The raw payload is never exposed beyond the sanitized record.
     */
    private void handleRuntimeConnectionError(JsonNode payload) {
        String errorCode = text(payload, "error_code");
        String message = text(payload, "message");
        log.warn("Collaboration connection error from platform: error_code={}, message={}",
                errorCode.isBlank() ? "(none)" : errorCode, message.isBlank() ? "(none)" : message);
        Consumer<RuntimeConnectionError> handler = runtimeConnectionErrorHandler;
        if (handler == null) {
            return;
        }
        try {
            RuntimeConnectionError error = new RuntimeConnectionError();
            error.errorCode = errorCode;
            error.message = message;
            error.messageId = text(payload, "message_id");
            error.correlationId = text(payload, "correlation_id");
            error.payload = payload;
            handler.accept(error);
        } catch (RuntimeException ignored) {
            log.debug("Collaboration runtime connection-error handler failed", ignored);
        }
    }

    private void handleNotificationDeliver(JsonNode payload) {
        String deliveryId = text(payload, "delivery_id");
        if (deliveryId.isBlank()) {
            log.warn("Ignoring notification delivery without delivery_id");
            return;
        }
        dispatchNotification(payload, deliveryId);
        // Ack every delivery: the platform keeps re-delivering until acknowledged, and ack is idempotent.
        sendEnvelope("notification.ack", mapper.createObjectNode().put("delivery_id", deliveryId));
    }

    private void handleNotificationRecent(JsonNode payload) {
        for (JsonNode item : payload.path("notifications")) {
            String deliveryId = text(item, "delivery_id");
            if (deliveryId.isBlank()) {
                continue;
            }
            dispatchNotification(item, deliveryId);
            if (!item.path("delivery").hasNonNull("ack_at")) {
                sendEnvelope("notification.ack", mapper.createObjectNode().put("delivery_id", deliveryId));
            }
        }
        // Pages are oldest-first: stop following only when the page is the last one or the cursor
        // does not advance, otherwise the newest deliveries are never replayed.
        String nextCursor = payload.path("next_cursor").asText("");
        if (nextCursor.isBlank() || nextCursor.equals(recentNotificationsCursor)) {
            return;
        }
        if (++recentNotificationPages < MAX_NOTIFICATION_PAGES) {
            requestNotificationPage(recentNotificationsLimit, nextCursor);
        } else {
            log.warn("Notification replay stopped after {} pages; the newest unread deliveries were not replayed",
                    MAX_NOTIFICATION_PAGES);
        }
    }

    private void dispatchNotification(JsonNode payload, String deliveryId) {
        Consumer<JsonNode> handler = notificationHandler;
        if (handler == null || !seenNotificationDeliveries.add(deliveryId)) {
            return;
        }
        try {
            handler.accept(payload);
        } catch (RuntimeException exception) {
            log.error("Notification handler failed for delivery {}", deliveryId, exception);
        }
    }

    private void handleResumeRequested(JsonNode payload) {
        String notificationId = text(payload, "notification_id");
        String checkpointId = text(payload, "checkpoint_id");
        JsonNode versionNode = payload.path("checkpoint_version");
        int checkpointVersion = versionNode.isIntegralNumber() ? versionNode.asInt() : 0;
        if (notificationId.isBlank() || checkpointId.isBlank() || checkpointVersion <= 0) {
            log.warn("Ignoring resume request with missing required fields for checkpoint {}", checkpointId);
            return;
        }
        // GS: the platform redelivers the SAME notification_id (checkpoint_id:version) with
        // exponential backoff until an ack arrives. Dedup must therefore key on the terminal
        // ack, not on receipt: a handler that failed transiently (e.g. 503 server_draining)
        // never acked, and swallowing its redelivery would strand the checkpoint forever.
        // In-flight duplicates are still suppressed by the worker's per-session resume gate
        // (already_running) and the session-level resume lease.
        if (ackedResumeNotifications.contains(notificationId)) {
            return;
        }
        String expiresAt = text(payload, "expires_at");
        if (!expiresAt.isBlank() && isExpired(expiresAt)) {
            acknowledgeResumeAsync(notificationId, checkpointId, checkpointVersion, "ignored_expired");
            return;
        }
        Integer knownVersion = checkpointVersions.get(checkpointId);
        if (knownVersion != null && checkpointVersion < knownVersion) {
            acknowledgeResumeAsync(notificationId, checkpointId, checkpointVersion, "ignored_stale");
            return;
        }
        checkpointVersions.put(checkpointId, checkpointVersion);
        Consumer<ResumeRequest> handler = resumeRequestedHandler;
        if (handler == null) {
            acknowledgeResumeAsync(notificationId, checkpointId, checkpointVersion, "ignored_unsupported");
            return;
        }
        ResumeRequest request = new ResumeRequest();
        request.notificationId = notificationId;
        request.checkpointId = checkpointId;
        request.checkpointVersion = checkpointVersion;
        request.sessionId = text(payload, "session_id");
        request.runId = text(payload, "run_id");
        request.flowId = text(payload, "flow_id");
        request.resumeStage = text(payload, "resume_stage");
        request.reason = text(payload, "reason");
        request.expiresAt = expiresAt.isBlank() ? null : expiresAt;
        request.payload = payload;
        try {
            handler.accept(request);
        } catch (RuntimeException exception) {
            // No terminal ack was sent; the platform's redelivery must reach the handler again.
            log.error("Resume request handler failed for checkpoint {}", checkpointId, exception);
        }
    }

    /** The REST ack blocks; keep it off the WS listener thread so inbound frames keep flowing. */
    private void acknowledgeResumeAsync(String notificationId, String checkpointId,
                                        int checkpointVersion, String result) {
        try {
            taskExecutor.execute(() -> sendResumeNotificationAck(
                    notificationId, checkpointId, checkpointVersion, result));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Plugin already stopped; the platform redelivers after the next connection.
        }
    }

    private void handleCheckpointState(JsonNode payload) {
        String checkpointId = text(payload, "checkpoint_id");
        JsonNode versionNode = payload.path("checkpoint_version");
        if (!checkpointId.isBlank() && versionNode.isIntegralNumber() && versionNode.asInt() > 0) {
            checkpointVersions.merge(checkpointId, versionNode.asInt(), Math::max);
        }
        Consumer<JsonNode> handler = checkpointStateHandler;
        if (handler != null) {
            handler.accept(payload);
        }
    }

    private static boolean isExpired(String expiresAt) {
        try {
            return !java.time.OffsetDateTime.parse(expiresAt).toInstant().isAfter(java.time.Instant.now());
        } catch (java.time.format.DateTimeParseException exception) {
            return false;
        }
    }

    private static void putVersion(ObjectNode payload, Long expectedVersion) {
        if (expectedVersion != null) {
            payload.put("expected_version", expectedVersion);
        }
    }

    private static String firstText(JsonNode primary, JsonNode fallback, String field) {
        String value = text(primary, field);
        return value.isBlank() ? text(fallback, field) : value;
    }

    private static String text(JsonNode node, String field) {
        return node != null && node.isObject() ? node.path(field).asText("") : "";
    }

    private static String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Represents an incoming task dispatch.
     */
    public static class TaskDispatch {
        public String taskId;
        public String taskKind;
        public String taskType;
        public long version;
        public String flowId;
        public String inputValue;
        public String sessionId;
        public String childSessionId;
        public String childRunId;
        public String sourceSessionId;
        public String sourceRunId;
        public String sourceMessageId;
        public String scheduleId;
        public String runRecordId;
        public String requestMode;
        /** Attachment paths from the dispatch command (null when the dispatch carries none). */
        public List<String> files;
        public String instanceId;
        /** PN-C: todo target principal (observation only; null when absent). */
        public String targetPrincipalId;
        /** PN-C: server-consumed terminal-notice flag (observation only; null when absent). */
        public Boolean notifyOnTerminal;
        /**
         * Caller principal type from the dispatch payload top level (backend
         * ClientCollaborationSourcePrincipalType: user/agent/system; null when absent).
         * Only the agent form carries a real principal id in {@link #sourcePrincipalId}.
         */
        public String sourcePrincipalType;
        /**
         * Caller identity from the dispatch payload top level (null when absent).
         * source_principal_type=agent → the dispatching principal's id;
         * source_principal_type=user → a raw userid (backend create_task normalization),
         * NOT a principal id — never forward it as actor_principal_id.
         */
        public String sourcePrincipalId;
        public JsonNode payload;
    }

    public static class TaskCancel {
        public String taskId;
        public String taskKind;
        public long version;
        public String sourcePrincipalType;
        public String correlationId;
        public String cancelRequestId;
        public String cancelRequestedAt;
        public JsonNode payload;
    }

    /** SC-C: schedule_task.cancel 事件载荷——以 run_record_id 为取消锚点（D1），镜像 TaskCancel。 */
    public static class ScheduleCancel {
        public String scheduleId;
        public String runRecordId;
        public String cancelRequestId;
        public String cancelRequestedAt;
        public JsonNode payload;
    }

    /**
     * Represents a release push notification.
     */
    public static class ReleasePush {
        public String version;
        public JsonNode payload;
    }

    /** agent_loop.resume_requested payload; notification_id/checkpoint_id/checkpoint_version are required. */
    public static class ResumeRequest {
        public String notificationId;
        public String checkpointId;
        public int checkpointVersion;
        public String sessionId;
        public String runId;
        public String flowId;
        public String resumeStage;
        public String reason;
        public String expiresAt;
        public JsonNode payload;
    }

    /**
     * OBS-2: connection.error envelope payload pushed by the platform over an established
     * collaboration socket. {@code errorCode} is one of {@code invalid_envelope} /
     * {@code permission_denied} / {@code task_state_conflict}; {@code message} is the
     * human-readable reason. {@code messageId}/{@code correlationId} are optional correlation
     * identifiers and may be empty.
     */
    public static class RuntimeConnectionError {
        public String errorCode;
        public String message;
        public String messageId;
        public String correlationId;
        public JsonNode payload;
    }
}
