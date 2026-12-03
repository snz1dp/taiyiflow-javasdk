package io.taiyiflow.sdk.transport.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.CloseCodes;
import io.taiyiflow.sdk.transport.envelope.StreamEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * WebSocket streaming client for agent runs.
 * Connects to /api/v1/run/{flowId}/websocket and handles bidirectional communication.
 */
public class StreamClient {

    private static final Logger log = LoggerFactory.getLogger(StreamClient.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final long FIRST_MESSAGE_TIMEOUT_MS = 10_000;

    private final String baseUrl;
    private final Supplier<String> accessToken;
    private final String flowId;
    private final Map<String, String> credentialHeaders;
    private final HttpClient httpClient;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private WebSocket webSocket;

    public StreamClient(String baseUrl, String apiKey, String flowId) {
        this(baseUrl, apiKey, flowId, Map.of());
    }

    public StreamClient(String baseUrl, String apiKey, String flowId, Map<String, String> credentialHeaders) {
        this(baseUrl, () -> apiKey, flowId, credentialHeaders);
    }

    public StreamClient(String baseUrl, Supplier<String> accessToken, String flowId,
                        Map<String, String> credentialHeaders) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.accessToken = accessToken;
        this.flowId = flowId;
        this.credentialHeaders = Map.copyOf(credentialHeaders);
        // Backend (uvicorn) only speaks HTTP/1.1; the JDK default h2c upgrade is
        // rejected with "Invalid HTTP request received." (400).
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * Start a streaming run.
     *
     * @param request the initial chat request
     * @param onEvent callback for each stream event
     * @param onClose callback when the stream closes
     * @param onError callback on error
     * @return a handle to control the stream
     */
    public StreamHandle stream(
            ChatRequest request,
            Consumer<StreamEvent> onEvent,
            Consumer<String> onClose,
            Consumer<Throwable> onError) {
        return stream(request, onEvent, onClose, onError, null);
    }

    public StreamHandle stream(
            ChatRequest request,
            Consumer<StreamEvent> onEvent,
            Consumer<String> onClose,
            Consumer<Throwable> onError,
            Runnable onConnectionFailure) {

        String wsUrl = buildWebSocketUrl();
        log.debug("Connecting WebSocket for flow: {}", flowId);

        CountDownLatch readyLatch = new CountDownLatch(1);
        StreamHandle handle = new StreamHandle();

        WebSocket.Builder webSocketBuilder = httpClient.newWebSocketBuilder();
        applyHandshakeHeaders(webSocketBuilder);
        CompletableFuture<WebSocket> wsFuture = webSocketBuilder
                .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                    private final StringBuilder textBuffer = new StringBuilder();

                    @Override
                    public void onOpen(WebSocket webSocket) {
                        log.debug("WebSocket opened for session: {}", request.getSessionId());
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        textBuffer.append(data);
                        if (last) {
                            String message = textBuffer.toString();
                            textBuffer.setLength(0);
                            handleMessage(message, onEvent, onError);
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                        log.warn("Received unexpected binary frame");
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        log.debug("WebSocket closed: code={}, reason={}", statusCode, reason);
                        String closeReason = CloseCodes.describe(statusCode);
                        if (reason != null && !reason.isEmpty()) {
                            closeReason = closeReason + ": " + reason;
                        }
                        onClose.accept(closeReason);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        log.error("WebSocket error", error);
                        onError.accept(error);
                    }
                });

        wsFuture.thenAccept(ws -> {
            if (handle.cancelled.get()) {
                ws.abort();
                readyLatch.countDown();
                return;
            }
            this.webSocket = ws;
            handle.webSocket = ws;
            if (handle.cancelled.get()) {
                ws.abort();
                readyLatch.countDown();
                return;
            }
            try {
                String json = mapper.writeValueAsString(request);
                ws.sendText(json, true);
                log.debug("Sent initial request for session: {}", request.getSessionId());
                readyLatch.countDown();
            } catch (Exception e) {
                onError.accept(e);
                readyLatch.countDown();
            }
        }).exceptionally(ex -> {
            if (onConnectionFailure != null) {
                onConnectionFailure.run();
            } else {
                onError.accept(ex);
            }
            readyLatch.countDown();
            return null;
        });

        return handle;
    }

    private void handleMessage(String json, Consumer<StreamEvent> onEvent, Consumer<Throwable> onError) {
        try {
            StreamEvent event = mapper.readValue(json, StreamEvent.class);
            onEvent.accept(event);
        } catch (Exception e) {
            log.warn("Failed to parse stream event: {}", json, e);
            onError.accept(new StreamParseException("Failed to parse event: " + json, e));
        }
    }

    /**
     * Apply handshake headers: credential headers first, then Authorization Bearer.
     * 网关（ssoauth）对 WS 握手只认 Authorization: Bearer 头，不消费令牌 query；
     * 后端身份解析同样只读 headers。令牌每次连接动态取最新值，重连不缓存过期凭证。
     * 显式 credentialHeaders 中的 Authorization 优先（与协同 WS 一致）。
     */
    void applyHandshakeHeaders(WebSocket.Builder builder) {
        credentialHeaders.forEach(builder::header);
        String token = accessToken.get();
        if (token != null && !token.isBlank()
                && credentialHeaders.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("Authorization"))) {
            builder.header("Authorization", "Bearer " + token);
        }
    }

    private String buildWebSocketUrl() {
        String base = baseUrl;
        if (base.startsWith("https://")) {
            base = "wss://" + base.substring(8);
        } else if (base.startsWith("http://")) {
            base = "ws://" + base.substring(7);
        } else if (!base.startsWith("ws://") && !base.startsWith("wss://")) {
            base = "wss://" + base;
        }
        // 认证走 Authorization: Bearer 头（见 stream()），URL 不再携带令牌 query，
        // 避免令牌进入访问日志/代理日志/URL 留存。
        return base + "/api/v1/run/" + flowId + "/websocket";
    }

    /**
     * Handle for controlling an active stream.
     */
    public static class StreamHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile WebSocket webSocket;

        /**
         * Cancel/interrupt the stream.
         */
        public void cancel() {
            cancelled.set(true);
            if (webSocket != null) {
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "cancelled");
            }
        }

        /**
         * Abort the stream immediately.
         */
        public void abort() {
            cancelled.set(true);
            if (webSocket != null) {
                webSocket.abort();
            }
        }
    }

    public static class StreamParseException extends RuntimeException {
        public StreamParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
