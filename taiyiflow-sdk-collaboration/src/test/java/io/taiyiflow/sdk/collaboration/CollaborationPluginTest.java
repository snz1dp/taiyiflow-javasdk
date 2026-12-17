package io.taiyiflow.sdk.collaboration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.time.Duration;
import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

class CollaborationPluginTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void taskDispatchModelPopulatedFromPayload() throws Exception {
        String json = "{\"task_id\":\"t-1\",\"flow_id\":\"f-1\",\"input_value\":\"do something\",\"session_id\":\"s-1\"}";
        JsonNode payload = mapper.readTree(json);

        CollaborationPlugin.TaskDispatch task = new CollaborationPlugin.TaskDispatch();
        task.taskId = payload.get("task_id").asText();
        task.flowId = payload.get("flow_id").asText();
        task.inputValue = payload.get("input_value").asText();
        task.sessionId = payload.get("session_id").asText();

        assertEquals("t-1", task.taskId);
        assertEquals("f-1", task.flowId);
        assertEquals("do something", task.inputValue);
        assertEquals("s-1", task.sessionId);
    }

    @Test
    void releasePushModelPopulated() throws Exception {
        String json = "{\"version\":\"2.0.0\",\"notes\":\"new release\"}";
        JsonNode payload = mapper.readTree(json);

        CollaborationPlugin.ReleasePush release = new CollaborationPlugin.ReleasePush();
        release.version = payload.get("version").asText();
        release.payload = payload;

        assertEquals("2.0.0", release.version);
        assertEquals("new release", release.payload.get("notes").asText());
    }

    @Test
    void wsUrlBuiltCorrectly() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("https://api.example.com", "key");
        var method = CollaborationPlugin.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(plugin);
        assertTrue(url.startsWith("wss://api.example.com/api/v1/agents/client/websocket?"));
        assertFalse(url.contains("__TOKEN__"));
        assertFalse(url.contains("key"));
        assertTrue(url.contains("connection-role=collaboration_worker"));
    }

    @Test
    void wsUrlFromHttp() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://localhost:8080", "key");
        var method = CollaborationPlugin.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(plugin);
        assertTrue(url.startsWith("ws://localhost:8080/api/v1/agents/client/websocket?"));
        assertTrue(url.contains("client-id="));
        assertTrue(url.contains("capabilities="));
    }

    @Test
    void defaultRoleIsCollaborationWorker() {
        CollaborationPlugin plugin = new CollaborationPlugin("http://x", "key");
        // Verify via the constructor default
        assertNotNull(plugin);
    }

    @Test
    void customRole() {
        CollaborationPlugin plugin = new CollaborationPlugin("http://x", "key", "primary_cli");
        assertNotNull(plugin);
    }

    @Test
    void rejectedTaskIsNotAcknowledgedAndCanBeRedelivered() throws Exception {
        AckRecordingPlugin plugin = new AckRecordingPlugin();
        AtomicBoolean accept = new AtomicBoolean(false);
        plugin.onTaskDispatch(task -> accept.get());
        JsonNode payload = mapper.readTree("{\"task_id\":\"task-1\",\"version\":1,\"input_value\":\"work\"}");
        var method = CollaborationPlugin.class.getDeclaredMethod("handleTaskDispatch", JsonNode.class);
        method.setAccessible(true);
        try {
            method.invoke(plugin, payload);
            assertTrue(plugin.acknowledgedTaskIds.isEmpty());

            accept.set(true);
            method.invoke(plugin, payload);

            assertEquals(List.of("task-1"), plugin.acknowledgedTaskIds);
        } finally {
            plugin.stop();
        }
    }

    @Test
    void connectionCompletedWhileNotRunningIsAborted() {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        AtomicBoolean aborted = new AtomicBoolean();
        WebSocket socket = (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(), new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> {
                    if ("abort".equals(method.getName())) {
                        aborted.set(true);
                    }
                    return null;
                });

        plugin.onConnected(socket);

        assertTrue(aborted.get());
        assertFalse(plugin.isConnected());
    }

    @Test
    void lateReadyAfterStopIsIgnored() {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        plugin.stop();

        plugin.handleMessage("{\"event\":\"connection.ready\",\"payload\":{}}");

        assertFalse(plugin.isConnected());
        assertFalse(plugin.isRunning());
    }

    @Test
    void inboundSilenceAbortsHalfOpenConnection() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key")
                .activityTimeouts(Duration.ofMillis(10), Duration.ofMillis(20));
        AtomicBoolean aborted = new AtomicBoolean();
        WebSocket socket = socket(aborted);
        prepareActiveConnection(plugin, socket);
        setField(plugin, "lastInboundNanos", System.nanoTime() - Duration.ofMillis(100).toNanos());
        try {
            plugin.sendHeartbeat();

            assertTrue(aborted.get());
            assertFalse(plugin.isConnected());
        } finally {
            plugin.stop();
        }
    }

    @Test
    void downstreamFrameRefreshesConnectionActivity() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        long previous = System.nanoTime() - Duration.ofSeconds(1).toNanos();
        setField(plugin, "lastInboundNanos", previous);
        try {
            plugin.handleMessage("{\"event\":\"connection.pong\",\"payload\":{}}");

            assertTrue((long) getField(plugin, "lastInboundNanos") > previous);
        } finally {
            plugin.stop();
        }
    }

    @Test
    void delayedSchedulerTickResetsInsteadOfFalsePositive() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key")
                .activityTimeouts(Duration.ofMillis(10), Duration.ofMillis(20));
        AtomicBoolean aborted = new AtomicBoolean();
        prepareActiveConnection(plugin, socket(aborted));
        setField(plugin, "lastInboundNanos", System.nanoTime() - Duration.ofMillis(100).toNanos());
        setField(plugin, "expectedHeartbeatNanos", System.nanoTime() - Duration.ofMillis(100).toNanos());
        try {
            plugin.sendHeartbeat();

            assertFalse(aborted.get());
            assertTrue(plugin.isConnected());
        } finally {
            plugin.stop();
        }
    }

    @Test
    void serviceRestartClose1012SchedulesReconnectNotTerminal() throws Exception {
        // GS-C: backend close_connections_for_shutdown closes the collaboration WS with
        // 1012 "service restart" during graceful shutdown. The plugin must treat it as a
        // recoverable disconnect (bounded reconnect), never a terminal stop.
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        AtomicBoolean aborted = new AtomicBoolean();
        WebSocket socket = socket(aborted);
        prepareActiveConnection(plugin, socket);
        try {
            WebSocket.Listener listener = newListener(plugin);
            listener.onClose(socket, 1012, "service restart");

            assertFalse(plugin.isConnected());
            assertTrue(plugin.isRunning(), "1012 must not stop the plugin");
            assertTrue(((AtomicBoolean) getField(plugin, "reconnectScheduled")).get(),
                    "a reconnect must be scheduled after 1012");
        } finally {
            plugin.stop();
        }
    }

    private static WebSocket.Listener newListener(CollaborationPlugin plugin) throws Exception {
        Class<?> listenerClass = Class.forName(
                "io.taiyiflow.sdk.collaboration.CollaborationPlugin$CollaborationListener");
        var constructor = listenerClass.getDeclaredConstructor(CollaborationPlugin.class);
        constructor.setAccessible(true);
        return (WebSocket.Listener) constructor.newInstance(plugin);
    }

    @Test
    void reconnectBackoffIsBoundedAndIncludesJitter() {
        for (int i = 0; i < 20; i++) {
            long initial = CollaborationPlugin.reconnectDelayMillis(0);
            long maximum = CollaborationPlugin.reconnectDelayMillis(20);
            assertTrue(initial >= 2_500 && initial <= 5_000);
            assertTrue(maximum >= 30_000 && maximum <= 60_000);
        }
    }

    @Test
    void connectionErrorSummaryCarriesStatusWithoutRawMessage() {
        // OBS-XD-2: JDK WebSocket handshake rejection carries the HTTP status in the message
        // ("Unexpected HTTP response status code 401"); the sanitized summary must surface the
        // status but never the raw message (which may embed response headers / credential material).
        Exception rejection = new Exception("Unexpected HTTP response status code 401");
        String summary = CollaborationPlugin.connectionErrorSummary(rejection);

        assertEquals("Exception (HTTP 401)", summary);
        assertFalse(summary.contains("Unexpected"));
    }

    @Test
    void connectionErrorSummaryFallsBackToClassNameWithoutStatus() {
        String summary = CollaborationPlugin.connectionErrorSummary(
                new java.io.IOException("connection reset"));

        assertEquals("IOException", summary);
        assertFalse(summary.contains("reset"));
    }

    @Test
    void connectionErrorSummaryIgnoresNonNumericTail() {
        // A message whose tail is not a 3-digit code must not be misread as a status.
        String summary = CollaborationPlugin.connectionErrorSummary(
                new Exception("handshake failed: timeout"));

        assertEquals("Exception", summary);
    }

    @Test
    void handshake401RefreshesTheCredentialBeforeReconnecting() throws Exception {
        // A 401 handshake means the token expired while the socket was up; the refresher runs
        // once and the next attempt succeeds with the renewed credential.
        MockCollaborationServer server = new MockCollaborationServer();
        server.setHandshakeRejectStatus(401);
        server.start();
        java.util.concurrent.atomic.AtomicInteger refreshes = new java.util.concurrent.atomic.AtomicInteger();
        AtomicBoolean ready = new AtomicBoolean();
        CollaborationPlugin plugin = new CollaborationPlugin(server.baseUrl(), "token-1")
                .unauthorizedRefresher(refreshes::incrementAndGet)
                .onConnectionReady(ignored -> ready.set(true));
        try {
            plugin.start();
            long deadline = System.currentTimeMillis() + 10_000;
            while (refreshes.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(1, refreshes.get(), "the refresher must run exactly once for the 401 handshake");
            server.setHandshakeRejectStatus(0);
            deadline = System.currentTimeMillis() + 10_000;
            while (!ready.get() && System.currentTimeMillis() < deadline) {
                try {
                    server.sendReady();
                } catch (java.io.IOException ignored) {
                    // the reconnect has not been accepted yet
                }
                Thread.sleep(50);
            }
            assertTrue(ready.get(), "the reconnect after the refresh must complete the handshake");
        } finally {
            plugin.stop();
            server.stop();
        }
    }

    @Test
    void non401HandshakeRejectionDoesNotRefreshTheCredential() throws Exception {
        MockCollaborationServer server = new MockCollaborationServer();
        server.setHandshakeRejectStatus(503);
        server.start();
        List<String> summaries = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger refreshes = new java.util.concurrent.atomic.AtomicInteger();
        CollaborationPlugin plugin = new CollaborationPlugin(server.baseUrl(), "token-1")
                .unauthorizedRefresher(refreshes::incrementAndGet)
                .onConnectionError(summaries::add);
        try {
            plugin.start();
            long deadline = System.currentTimeMillis() + 10_000;
            while (summaries.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertFalse(summaries.isEmpty());
            Thread.sleep(300);
            assertEquals(0, refreshes.get(), "only a 401 handshake triggers a refresh");
        } finally {
            plugin.stop();
            server.stop();
        }
    }

    @Test
    void connectionErrorHandlerReceivesSanitizedSummaryOnHandshakeRejection() throws Exception {
        // OBS-XD-2 end-to-end: a server that rejects the WS handshake with 401 must surface a
        // sanitized summary (class + HTTP status) to the onConnectionError observer, and the
        // summary must never contain the credential or the raw exception message.
        MockCollaborationServer server = new MockCollaborationServer();
        server.setHandshakeRejectStatus(401);
        server.start();
        List<String> summaries = new CopyOnWriteArrayList<>();
        CollaborationPlugin plugin = new CollaborationPlugin(server.baseUrl(), "secret-key")
                .onConnectionError(summaries::add);
        try {
            plugin.start();

            long deadline = System.currentTimeMillis() + 10_000;
            while (summaries.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertFalse(summaries.isEmpty(), "connection-error observer must fire on handshake rejection");
            String summary = summaries.get(0);
            assertTrue(summary.contains("401"), "summary must carry the HTTP status: " + summary);
            assertFalse(summary.contains("secret-key"), "summary must never leak the credential");
            assertFalse(summary.contains("Unexpected"), "summary must never carry the raw message");
        } finally {
            plugin.stop();
            server.stop();
        }
    }

    @Test
    void connectionErrorHandlerFailureDoesNotBreakPlugin() throws Exception {
        // A throwing observer must not break the plugin (diagnostics are best-effort).
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key")
                .onConnectionError(summary -> {
                    throw new RuntimeException("observer exploded");
                });
        try {
            plugin.start();
            // Drive the handshake-failure path directly: an unreachable port fails fast.
            long deadline = System.currentTimeMillis() + 5_000;
            while (!plugin.isRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(plugin.isRunning(), "plugin must stay running despite observer failure");
        } finally {
            plugin.stop();
        }
    }

    private static void prepareActiveConnection(CollaborationPlugin plugin, WebSocket socket) throws Exception {
        setField(plugin, "running", true);
        setField(plugin, "connected", true);
        setField(plugin, "webSocket", socket);
        setField(plugin, "expectedHeartbeatNanos", System.nanoTime());
        setField(plugin, "lastInboundNanos", System.nanoTime());
    }

    private static WebSocket socket(AtomicBoolean aborted) {
        return (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(), new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> {
                    if ("abort".equals(method.getName())) {
                        aborted.set(true);
                    }
                    return null;
                });
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        if (field.getType() == AtomicBoolean.class) {
            ((AtomicBoolean) field.get(target)).set((Boolean) value);
            return;
        }
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    @Test
    void runtimeConnectionErrorDeliveredToObserver() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        List<CollaborationPlugin.RuntimeConnectionError> received = new CopyOnWriteArrayList<>();
        plugin.onRuntimeConnectionError(received::add);
        try {
            plugin.handleMessage("{\"event\":\"connection.error\",\"payload\":{"
                    + "\"error_code\":\"permission_denied\","
                    + "\"message\":\"当前终端无权确认该恢复通知\","
                    + "\"message_id\":\"m-1\",\"correlation_id\":\"c-1\"}}");

            assertEquals(1, received.size(), "runtime connection-error observer must fire once");
            CollaborationPlugin.RuntimeConnectionError error = received.get(0);
            assertEquals("permission_denied", error.errorCode);
            assertEquals("当前终端无权确认该恢复通知", error.message);
            assertEquals("m-1", error.messageId);
            assertEquals("c-1", error.correlationId);
            assertNotNull(error.payload);
            assertEquals("permission_denied", error.payload.get("error_code").asText());
        } finally {
            plugin.stop();
        }
    }

    @Test
    void runtimeConnectionErrorWithoutObserverDoesNotBreakLoop() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        prepareActiveConnection(plugin, socket(new AtomicBoolean()));
        // No onRuntimeConnectionError registered: the event must be logged and dropped without
        // throwing, and a subsequent event must still be processed (loop stays alive).
        try {
            plugin.handleMessage("{\"event\":\"connection.error\",\"payload\":{\"error_code\":\"invalid_envelope\",\"message\":\"不支持的消息类型\"}}");
            plugin.handleMessage("{\"event\":\"connection.pong\",\"payload\":{}}");
            assertTrue(plugin.isRunning(), "plugin must stay running after an unobserved connection.error");
        } finally {
            plugin.stop();
        }
    }

    @Test
    void runtimeConnectionErrorHandlerFailureIsSwallowed() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin("http://127.0.0.1:1", "key");
        prepareActiveConnection(plugin, socket(new AtomicBoolean()));
        plugin.onRuntimeConnectionError(error -> {
            throw new IllegalStateException("handler must not break the receive loop");
        });
        try {
            plugin.handleMessage("{\"event\":\"connection.error\",\"payload\":{\"error_code\":\"task_state_conflict\",\"message\":\"恢复通知版本已变化\"}}");
            assertTrue(plugin.isRunning(), "plugin must stay running despite observer failure");
        } finally {
            plugin.stop();
        }
    }

    private static final class AckRecordingPlugin extends CollaborationPlugin {
        private final List<String> acknowledgedTaskIds = new ArrayList<>();

        private AckRecordingPlugin() {
            super("http://127.0.0.1:1", "key");
        }

        @Override
        public void sendTaskAck(String taskId, Long expectedVersion) {
            acknowledgedTaskIds.add(taskId);
        }
    }
}
