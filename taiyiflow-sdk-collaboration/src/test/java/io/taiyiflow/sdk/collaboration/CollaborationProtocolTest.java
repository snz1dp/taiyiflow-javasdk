package io.taiyiflow.sdk.collaboration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CollaborationProtocolTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void workerWaitsForReadyThenSyncsSessionAndFetchesTwentyTasks() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.sendSessionUpdate("session-1");
        assertTrue(plugin.sent.isEmpty());

        plugin.handleMessage("""
                {"type":"collaboration","event":"connection.ready","payload":{"client_id":"client-1"}}
                """);

        assertTrue(plugin.isConnected());
        // SC-B2-SDK: ready 后并列拉取 tasks.recent 与 schedule_runs.recent 两条补投通道。
        assertEquals(3, plugin.sent.size());
        JsonNode sessionUpdate = plugin.sent.remove();
        assertEquals("collaboration", sessionUpdate.get("type").asText());
        assertEquals("session.update", sessionUpdate.get("event").asText());
        assertEquals("session-1", sessionUpdate.get("payload").get("session_id").asText());
        JsonNode fetch = plugin.sent.remove();
        assertEquals("tasks.fetch_recent", fetch.get("event").asText());
        assertEquals(20, fetch.get("payload").get("limit").asInt());
        JsonNode scheduleFetch = plugin.sent.remove();
        assertEquals("schedule_runs.fetch_recent", scheduleFetch.get("event").asText());
        assertEquals(20, scheduleFetch.get("payload").get("limit").asInt());
        assertEquals(0, scheduleFetch.get("payload").get("offset").asInt());
    }

    @Test
    void primaryCliUsesInstanceHandshakeAndDoesNotFetchWorkerTasks() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_PRIMARY_CLI);
        String url = plugin.buildWebSocketUrl();
        assertTrue(url.contains("connection-role=primary_cli"));
        assertTrue(url.contains("instance-id=instance-1"));
        assertTrue(url.contains("client-id=client-1"));
        assertTrue(url.contains("device-id=device-1"));

        plugin.sendSessionUpdate("primary-session");
        plugin.handleMessage("""
                {"type":"primary_cli","event":"connection.ready","payload":{"client_instance_id":"instance-1"}}
                """);

        assertTrue(plugin.isConnected());
        assertEquals(1, plugin.sent.size());
        JsonNode update = plugin.sent.remove();
        assertEquals("primary_cli", update.get("type").asText());
        assertEquals("session.update", update.get("event").asText());
    }

    @Test
    void primaryCliRequiresInstanceId() {
        assertThrows(IllegalArgumentException.class, () -> new CollaborationPlugin(
                "http://localhost", "key", CollaborationPlugin.ROLE_PRIMARY_CLI,
                "client-1", null, null));
    }

    @Test
    void scheduleDispatchAcknowledgesAndReportsWithScheduleTaskType() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        CountDownLatch handled = new CountDownLatch(1);
        AtomicReference<CollaborationPlugin.TaskDispatch> received = new AtomicReference<>();
        plugin.onTask(task -> {
            received.set(task);
            handled.countDown();
        });

        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_task.dispatch","payload":{"schedule_id":"schedule-1","run_record_id":"run-record-1","prompt":"daily report","request_mode":"agent","flow_id":"flow-1","session_id":"session-1"}}
                """);

        assertTrue(handled.await(3, TimeUnit.SECONDS));
        CollaborationPlugin.TaskDispatch task = received.get();
        assertEquals("schedule", task.taskType);
        assertEquals("schedule-1", task.scheduleId);
        assertEquals("run-record-1", task.runRecordId);
        assertEquals("daily report", task.inputValue);
        assertEquals("agent", task.requestMode);

        JsonNode ack = plugin.sent.remove();
        assertSchedulePayload(ack, "task.ack");
        plugin.sendScheduleResult("schedule-1", "run-record-1", Map.of("summary", "done"));
        JsonNode result = plugin.sent.remove();
        assertSchedulePayload(result, "task.result");
        assertEquals("done", result.get("payload").get("result").get("summary").asText());
    }

    @Test
    void scheduleStatusAndErrorUseTaskEventNames() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.sendScheduleStatus("schedule-1", "run-record-1", "running");
        JsonNode status = plugin.sent.remove();
        assertSchedulePayload(status, "task.status");
        assertEquals("running", status.get("payload").get("status").asText());

        plugin.sendScheduleError("schedule-1", "run-record-1", "boom");
        JsonNode error = plugin.sent.remove();
        assertSchedulePayload(error, "task.error");
        assertEquals("boom", error.get("payload").get("error").asText());
    }

    @Test
    void taskDispatchReadsCommandAndDeduplicatesByVersion() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        CountDownLatch handled = new CountDownLatch(1);
        AtomicReference<CollaborationPlugin.TaskDispatch> received = new AtomicReference<>();
        plugin.onTask(task -> {
            received.set(task);
            handled.countDown();
        });
        String message = """
                {"type":"collaboration","event":"task.dispatch","payload":{"task_id":"task-1","task_kind":"remote_task","version":7,"source_principal_type":"agent","command":{"flow_id":"flow-1","input_value":"run","session_id":"session-1"}}}
                """;

        plugin.handleMessage(message);
        assertTrue(handled.await(3, TimeUnit.SECONDS));
        plugin.handleMessage(message);

        assertEquals(1, plugin.sent.size());
        JsonNode ack = plugin.sent.remove();
        assertEquals("task.ack", ack.get("event").asText());
        assertEquals(7, ack.get("payload").get("expected_version").asLong());
        assertEquals("flow-1", received.get().flowId);
        assertEquals("run", received.get().inputValue);
        assertEquals("session-1", received.get().sessionId);
    }

    @Test
    void taskCancelReadsBackendPayloadWithoutDispatchOrAckSideEffects() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicReference<CollaborationPlugin.TaskCancel> received = new AtomicReference<>();
        plugin.onTask(task -> {
            throw new AssertionError("Cancellation must not dispatch work");
        });
        plugin.onTaskCancel(received::set);

        plugin.handleMessage("""
                {"type":"collaboration","event":"task.cancel","payload":{"task_id":"task-1","task_kind":"remote_task","version":8,"source_principal_type":"agent","correlation_id":"correlation-1","cancel_request_id":"cancel-1","cancel_requested_at":"2026-01-01T00:00:00+00:00"}}
                """);

        assertTrue(plugin.sent.isEmpty());
        CollaborationPlugin.TaskCancel cancel = received.get();
        assertEquals("task-1", cancel.taskId);
        assertEquals("remote_task", cancel.taskKind);
        assertEquals(8, cancel.version);
        assertEquals("agent", cancel.sourcePrincipalType);
        assertEquals("correlation-1", cancel.correlationId);
        assertEquals("cancel-1", cancel.cancelRequestId);
        assertEquals("2026-01-01T00:00:00+00:00", cancel.cancelRequestedAt);
        assertEquals("task-1", cancel.payload.get("task_id").asText());
    }

    // ---- SC-C: schedule_task.cancel 在线取消事件（后端 913f4d615e 实时下发通道）----

    @Test
    void scheduleTaskCancelForwardsPayloadWithRunRecordAnchor() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicReference<CollaborationPlugin.ScheduleCancel> received = new AtomicReference<>();
        plugin.onScheduleCancel(received::set);

        // 后端 _build_schedule_cancel_payload 契约：schedule_id/run_record_id/cancel_request_id/cancel_requested_at。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_task.cancel","payload":{"schedule_id":"schedule-1","run_record_id":"run-1","cancel_request_id":"cancel-1","cancel_requested_at":"2026-12-08T10:00:00+00:00"}}
                """);

        CollaborationPlugin.ScheduleCancel cancel = received.get();
        assertNotNull(cancel);
        assertEquals("schedule-1", cancel.scheduleId);
        assertEquals("run-1", cancel.runRecordId);
        assertEquals("cancel-1", cancel.cancelRequestId);
        assertEquals("2026-12-08T10:00:00+00:00", cancel.cancelRequestedAt);
        assertEquals("run-1", cancel.payload.get("run_record_id").asText());
        // 在线取消不产生任何回发（无 ack、无续拉）。
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleTaskCancelWithoutRunRecordIdIsIgnored() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<CollaborationPlugin.ScheduleCancel> received = new CopyOnWriteArrayList<>();
        plugin.onScheduleCancel(received::add);

        // D1 锚点：run_record_id 缺失即丢弃，不得以 schedule_id 猜测取消目标。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_task.cancel","payload":{"schedule_id":"schedule-1","cancel_request_id":"cancel-1"}}
                """);

        assertTrue(received.isEmpty());
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void recentTasksReplayOnlyPendingWorkThroughTaskHandler() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        CountDownLatch handled = new CountDownLatch(1);
        AtomicReference<CollaborationPlugin.TaskDispatch> received = new AtomicReference<>();
        plugin.onTask(task -> {
            received.set(task);
            handled.countDown();
        });

        plugin.handleMessage("""
                {"type":"collaboration","event":"tasks.recent","payload":{"tasks":[{"task_id":"task-1","status":"pending","command":{"input_value":"recover"}},{"task_id":"task-2","status":"success","command":{"input_value":"skip"}}]}}
                """);

        assertTrue(handled.await(3, TimeUnit.SECONDS));
        assertEquals("task-1", received.get().taskId);
        assertEquals("recover", received.get().inputValue);
        assertEquals(1, plugin.sent.size());
        assertEquals("task.ack", plugin.sent.peek().get("event").asText());
    }

    @Test
    void recentTasksDoNotReplayDispatchedWorkAndFollowOffsetPagination() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicReference<JsonNode> snapshot = new AtomicReference<>();
        plugin.onTaskSnapshot(snapshot::set);
        plugin.onTask(task -> {
            throw new AssertionError("Dispatched work must not be replayed");
        });

        // SC-C/D3: tasks.recent 改偏移量分页——响应带 offset/limit/total，SDK 按 offset 续拉。
        plugin.handleMessage("""
                {"type":"collaboration","event":"tasks.recent","payload":{"tasks":[{"task_id":"task-1","status":"dispatched","command":{"input_value":"unknown"}}],"offset":0,"limit":20,"total":21}}
                """);

        assertEquals("task-1", snapshot.get().get("task_id").asText());
        assertEquals(1, plugin.sent.size());
        JsonNode fetch = plugin.sent.remove();
        assertEquals("tasks.fetch_recent", fetch.get("event").asText());
        assertEquals(1, fetch.get("payload").get("offset").asInt());
        assertEquals(20, fetch.get("payload").get("limit").asInt());
        assertFalse(fetch.get("payload").has("cursor"));
    }

    @Test
    void recentTasksStopPagingWhenOffsetReachesTotal() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.onTaskSnapshot(snapshot -> { });
        plugin.onTask(task -> { });

        // 最后一页：offset+size >= total，不再续拉。
        plugin.handleMessage("""
                {"type":"collaboration","event":"tasks.recent","payload":{"tasks":[{"task_id":"task-21","status":"dispatched","command":{"input_value":"last"}}],"offset":20,"limit":20,"total":21}}
                """);

        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void recentTasksWithoutTotalFallBackToLimitHeuristic() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.onTaskSnapshot(snapshot -> { });
        plugin.onTask(task -> { });

        // 旧后端（无 total 字段）：满页按 limit 启发式续拉，非满页停止。
        plugin.handleMessage("""
                {"type":"collaboration","event":"tasks.recent","payload":{"tasks":[{"task_id":"task-1","status":"dispatched","command":{"input_value":"a"}}],"offset":0,"limit":1}}
                """);
        assertEquals(1, plugin.sent.size());
        JsonNode fetch = plugin.sent.remove();
        assertEquals(1, fetch.get("payload").get("offset").asInt());

        plugin.handleMessage("""
                {"type":"collaboration","event":"tasks.recent","payload":{"tasks":[{"task_id":"task-2","status":"dispatched","command":{"input_value":"b"}}],"offset":1,"limit":20}}
                """);
        assertTrue(plugin.sent.isEmpty());
    }

    // ---- SC-B2-SDK: schedule_runs.recent 离线取消补投消费 ----

    @Test
    void scheduleRunsRecentForwardsCancellationsAndFollowsOffsetPagination() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<CollaborationPlugin.ScheduleCancel> received = new CopyOnWriteArrayList<>();
        plugin.onScheduleCancel(received::add);

        // 第一页：offset=0, limit=2, total=3 → 续拉 offset=2。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-1","run_record_id":"run-1","status":"running","cancel_request_id":"cancel-1","cancel_requested_at":"2026-12-08T10:00:00+00:00"},
                {"schedule_id":"schedule-2","run_record_id":"run-2","status":"running","cancel_request_id":"cancel-2","cancel_requested_at":"2026-12-08T10:01:00+00:00"}],
                "offset":0,"limit":2,"total":3}}
                """);

        assertEquals(2, received.size());
        assertEquals("schedule-1", received.get(0).scheduleId);
        assertEquals("run-1", received.get(0).runRecordId);
        assertEquals("cancel-1", received.get(0).cancelRequestId);
        assertEquals("2026-12-08T10:00:00+00:00", received.get(0).cancelRequestedAt);
        assertEquals("run-2", received.get(1).runRecordId);

        assertEquals(1, plugin.sent.size());
        JsonNode fetch = plugin.sent.remove();
        assertEquals("schedule_runs.fetch_recent", fetch.get("event").asText());
        assertEquals(2, fetch.get("payload").get("offset").asInt());
        assertEquals(20, fetch.get("payload").get("limit").asInt());

        // 第二页：offset=2, 1 条记录, offset+size >= total → 停止。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-3","run_record_id":"run-3","status":"running","cancel_request_id":"cancel-3","cancel_requested_at":"2026-12-08T10:02:00+00:00"}],
                "offset":2,"limit":2,"total":3}}
                """);

        assertEquals(3, received.size());
        assertEquals("run-3", received.get(2).runRecordId);
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleRunsRecentStopsOnEmptyPage() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.onScheduleCancel(cancel -> { });

        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[],"offset":0,"limit":20,"total":0}}
                """);

        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleRunsRecentSkipsItemsWithoutCancelRequestId() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<CollaborationPlugin.ScheduleCancel> received = new CopyOnWriteArrayList<>();
        plugin.onScheduleCancel(received::add);

        // Q3=A：只补投取消；无 cancel_request_id 的记录跳过（后端查询已过滤，SDK 双保险）。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-1","run_record_id":"run-1","status":"running"},
                {"schedule_id":"schedule-2","run_record_id":"run-2","status":"running","cancel_request_id":"cancel-2"}],
                "offset":0,"limit":20,"total":2}}
                """);

        assertEquals(1, received.size());
        assertEquals("run-2", received.get(0).runRecordId);
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleRunsRecentDeduplicatesByCancelRequestId() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<CollaborationPlugin.ScheduleCancel> received = new CopyOnWriteArrayList<>();
        plugin.onScheduleCancel(received::add);

        String message = """
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-1","run_record_id":"run-1","status":"running","cancel_request_id":"cancel-dup"}],
                "offset":0,"limit":20,"total":1}}
                """;
        plugin.handleMessage(message);
        // Q4 幂等：同 cancel_request_id 重复补投不再进 handler。
        plugin.handleMessage(message);

        assertEquals(1, received.size());
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleRunsRecentWithoutHandlerLogsWarningAndDoesNotThrow() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        // 未注册 handler：告警不抛异常，不续拉。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-1","run_record_id":"run-1","status":"running","cancel_request_id":"cancel-1"}],
                "offset":0,"limit":20,"total":1}}
                """);

        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleRunsRecentWithoutTotalFallsBackToLimitHeuristic() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.onScheduleCancel(cancel -> { });

        // 旧后端（无 total 字段）：满页按 limit 启发式续拉，非满页停止。
        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-1","run_record_id":"run-1","status":"running","cancel_request_id":"cancel-1"}],
                "offset":0,"limit":1}}
                """);
        assertEquals(1, plugin.sent.size());
        JsonNode fetch = plugin.sent.remove();
        assertEquals("schedule_runs.fetch_recent", fetch.get("event").asText());
        assertEquals(1, fetch.get("payload").get("offset").asInt());

        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-2","run_record_id":"run-2","status":"running","cancel_request_id":"cancel-2"}],
                "offset":1,"limit":20}}
                """);
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void scheduleRunsRecentIgnoresItemsWithoutRunRecordId() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<CollaborationPlugin.ScheduleCancel> received = new CopyOnWriteArrayList<>();
        plugin.onScheduleCancel(received::add);

        plugin.handleMessage("""
                {"type":"collaboration","event":"schedule_runs.recent","payload":{"runs":[
                {"schedule_id":"schedule-1","status":"running","cancel_request_id":"cancel-no-run"},
                {"schedule_id":"schedule-2","run_record_id":"run-2","status":"running","cancel_request_id":"cancel-ok"}],
                "offset":0,"limit":20,"total":2}}
                """);

        assertEquals(1, received.size());
        assertEquals("run-2", received.get(0).runRecordId);
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void primaryTaskDispatchUsesSameTaskHandlerWithoutWorkerAck() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_PRIMARY_CLI);
        CountDownLatch handled = new CountDownLatch(1);
        AtomicReference<CollaborationPlugin.TaskDispatch> received = new AtomicReference<>();
        plugin.onTask(task -> {
            received.set(task);
            handled.countDown();
        });

        plugin.handleMessage("""
                {"type":"primary_cli","event":"primary_task.dispatch","payload":{"prompt":"inspect","instance_id":"instance-1","session_id":"session-1"}}
                """);

        assertTrue(handled.await(3, TimeUnit.SECONDS));
        assertTrue(plugin.sent.isEmpty());
        assertEquals("primary", received.get().taskType);
        assertEquals("inspect", received.get().inputValue);
        assertEquals("instance-1", received.get().instanceId);
    }

    @Test
    void reconnectHandshakeReadsLatestAccessTokenViaBearerHeader() {
        AtomicReference<String> token = new AtomicReference<>("access-1");
        CollaborationPlugin plugin = new CollaborationPlugin(
                "http://localhost", token::get, CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                "client-1", "device-1", null, Map.of());

        // URL 不携带令牌 query；认证走 Authorization: Bearer 头，每次连接取最新 token。
        assertFalse(plugin.buildWebSocketUrl().contains("__TOKEN__"));
        assertFalse(plugin.buildWebSocketUrl().contains("access-1"));

        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        plugin.applyHandshakeHeaders(recordingWsBuilder(headers));
        assertEquals("Bearer access-1", headers.get("Authorization"));

        token.set("access-2");
        assertFalse(plugin.buildWebSocketUrl().contains("access-2"));
        headers.clear();
        plugin.applyHandshakeHeaders(recordingWsBuilder(headers));
        assertEquals("Bearer access-2", headers.get("Authorization"));
    }

    @Test
    void explicitCredentialAuthorizationWinsOverBearerToken() {
        CollaborationPlugin plugin = new CollaborationPlugin(
                "http://localhost", () -> "access-token", CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                "client-1", "device-1", null, Map.of("Authorization", "Bearer external-jwt"));
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        plugin.applyHandshakeHeaders(recordingWsBuilder(headers));
        assertEquals("Bearer external-jwt", headers.get("Authorization"));
    }

    /** Records header() calls so handshake auth can be asserted without a live connection. */
    private static java.net.http.WebSocket.Builder recordingWsBuilder(java.util.Map<String, String> headers) {
        return (java.net.http.WebSocket.Builder) java.lang.reflect.Proxy.newProxyInstance(
                CollaborationProtocolTest.class.getClassLoader(),
                new Class<?>[]{java.net.http.WebSocket.Builder.class},
                (proxy, method, args) -> {
                    if ("header".equals(method.getName())) {
                        headers.put((String) args[0], (String) args[1]);
                        return proxy;
                    }
                    if ("toString".equals(method.getName())) {
                        return "RecordingBuilder";
                    }
                    return proxy;
                });
    }

    @Test
    void readyAndKickedNotifyRuntimeHandlers() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicReference<String> kickedReason = new AtomicReference<>();
        AtomicReference<JsonNode> ready = new AtomicReference<>();
        plugin.onConnectionReady(ready::set).onKicked(kickedReason::set);

        plugin.handleMessage("""
                {"type":"collaboration","event":"connection.ready","payload":{"client_id":"client-1"}}
                """);
        plugin.handleMessage("""
                {"type":"collaboration","event":"connection.kicked","payload":{"reason":"another instance"}}
                """);

        awaitUntil(() -> ready.get() != null);
        assertEquals("client-1", ready.get().required("client_id").asText());
        assertEquals("another instance", kickedReason.get());
    }

    @Test
    void kickedConnectionStopsWithoutReconnect() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.start();
        plugin.handleMessage("""
                {"type":"collaboration","event":"connection.kicked","payload":{}}
                """);
        assertFalse(plugin.isRunning());
        assertFalse(plugin.isConnected());
    }

    @Test
    void handshakeClientTypeDefaultsToTextAndAcceptsOverride() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        assertTrue(plugin.buildWebSocketUrl().contains("client-type=text"));

        plugin.clientType(CollaborationPlugin.CLIENT_TYPE_ASSISTANT);
        assertTrue(plugin.buildWebSocketUrl().contains("client-type=assistant"));
        plugin.clientType(CollaborationPlugin.CLIENT_TYPE_AGENTBOT);
        assertTrue(plugin.buildWebSocketUrl().contains("client-type=agentbot"));

        assertThrows(IllegalArgumentException.class, () -> plugin.clientType(" "));
        assertThrows(IllegalArgumentException.class, () -> plugin.clientType(null));
    }

    @Test
    void clientTypeMustBeConfiguredBeforeStart() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.start();
        try {
            assertThrows(IllegalStateException.class,
                    () -> plugin.clientType(CollaborationPlugin.CLIENT_TYPE_ASSISTANT));
        } finally {
            plugin.stop();
        }
    }

    @Test
    void connectionReadyExposesPrincipalId() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        org.junit.jupiter.api.Assertions.assertNull(plugin.principalId());

        plugin.handleMessage("""
                {"type":"collaboration","event":"connection.ready","payload":{"client_id":"client-1","principal_id":"principal-1"}}
                """);
        assertEquals("principal-1", plugin.principalId());

        // Older backends without principal_id keep the last confirmed value.
        plugin.handleMessage("""
                {"type":"collaboration","event":"connection.ready","payload":{"client_id":"client-1"}}
                """);
        assertEquals("principal-1", plugin.principalId());
    }

    @Test
    void principalCredentialHeaderRidesHandshakeWithoutTouchingAuthorization() {
        CollaborationPlugin plugin = new CollaborationPlugin(
                "http://localhost", () -> "gateway-token", CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                "client-1", "device-1", null,
                Map.of("X-Taiyi-Principal-Credential", "tyac-secret"));
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        plugin.applyHandshakeHeaders(recordingWsBuilder(headers));
        assertEquals("Bearer gateway-token", headers.get("Authorization"));
        assertEquals("tyac-secret", headers.get("X-Taiyi-Principal-Credential"));
        // Credential never travels in the URL.
        assertFalse(plugin.buildWebSocketUrl().contains("tyac-secret"));
    }

    @Test
    void workerHandshakeDeclaresNotificationCapability() {
        RecordingPlugin worker = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        assertTrue(worker.buildWebSocketUrl().contains("notification.v1"));
        assertTrue(worker.buildWebSocketUrl().contains("agent_loop.resume.v1"));
        RecordingPlugin primary = new RecordingPlugin(CollaborationPlugin.ROLE_PRIMARY_CLI);
        assertFalse(primary.buildWebSocketUrl().contains("capabilities="));
    }

    @Test
    void workerCapabilitiesMatchBackendProtocolStrings() {
        // 与后端 services/client/protocol.py CLIENT_CAPABILITY_* 逐一对照（开发约定）。
        RecordingPlugin worker = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        String url = worker.buildWebSocketUrl();
        assertTrue(url.contains("notification.v1"));
        assertTrue(url.contains("task.remote_task.v1"));
        assertTrue(url.contains("task.dialogue_subtask.v1"));
        // PN-C：todo 门禁能力（TASK_KIND_CAPABILITIES）与 Electron 前向兼容能力。
        assertTrue(url.contains("task.todo.v1"));
        assertTrue(url.contains("coordination.v1"));
        assertTrue(url.contains("agent_loop.resume.v1"));
    }

    @Test
    void deviceNameRidesHandshakeWhenConfigured() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        // Default: no device-name in URL.
        assertFalse(plugin.buildWebSocketUrl().contains("device-name="));

        plugin.deviceName("my-worker-host");
        String url = plugin.buildWebSocketUrl();
        assertTrue(url.contains("device-name=my-worker-host"));

        // Blank rejected; null clears.
        assertThrows(IllegalArgumentException.class, () -> plugin.deviceName(" "));
        plugin.deviceName(null);
        assertFalse(plugin.buildWebSocketUrl().contains("device-name="));
    }

    @Test
    void deviceNameMustBeConfiguredBeforeStart() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.start();
        try {
            assertThrows(IllegalStateException.class, () -> plugin.deviceName("host-1"));
        } finally {
            plugin.stop();
        }
    }

    @Test
    void readSyncIsObservedNotSilentlyDropped() {
        // N-4 (D2=B): notification.read_sync must hit the explicit case, not default.
        // We verify by checking the plugin does not throw and does not dispatch a task.
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.read_sync","payload":{"notification_id":"n-1"}}
                """);
        // No task dispatched, no exception — the event was observed and logged.
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void todoDispatchParsesCommandShapeAndObservationFields() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        CountDownLatch handled = new CountDownLatch(1);
        AtomicReference<CollaborationPlugin.TaskDispatch> received = new AtomicReference<>();
        plugin.onTask(task -> {
            received.set(task);
            handled.countDown();
        });
        // 后端 dispatch_todo_task command_payload 同构（下发键为 command）。
        plugin.handleMessage("""
                {"type":"collaboration","event":"task.dispatch","payload":{"task_id":"todo-1","task_kind":"todo","version":3,"source_principal_type":"user","command":{"schema_version":1,"prompt":"整理周报","request_mode":"plan","flow_id":"flow-1","target_principal_id":"principal-target","notify_on_terminal":true}}}
                """);

        assertTrue(handled.await(3, TimeUnit.SECONDS));
        CollaborationPlugin.TaskDispatch task = received.get();
        assertEquals("todo", task.taskKind);
        assertEquals("整理周报", task.inputValue);
        assertEquals("plan", task.requestMode);
        assertEquals("flow-1", task.flowId);
        assertEquals("principal-target", task.targetPrincipalId);
        assertEquals(Boolean.TRUE, task.notifyOnTerminal);
        // 原始 payload 保留不变（观察字段不参与执行决策）。
        assertEquals("todo-1", task.payload.path("task_id").asText());
        // ack 照常发送（taskId 幂等/版本语义与 remote_task 一致）。
        JsonNode ack = plugin.sent.remove();
        assertEquals("task.ack", ack.get("event").asText());
        assertEquals("todo-1", ack.get("payload").get("task_id").asText());
    }

    @Test
    void taskFromPayloadLeavesTodoObservationFieldsNullWhenAbsent() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JsonNode payload = mapper.readTree("""
                {"task_id":"task-1","task_kind":"remote_task","command":{"flow_id":"flow-1","input_value":"run"}}
                """);
        CollaborationPlugin.TaskDispatch task = CollaborationPlugin.taskFromPayload(payload, "task");
        org.junit.jupiter.api.Assertions.assertNull(task.targetPrincipalId);
        org.junit.jupiter.api.Assertions.assertNull(task.notifyOnTerminal);
        // notify_on_terminal=false 与缺失可区分。
        JsonNode falsePayload = mapper.readTree("""
                {"task_id":"todo-2","task_kind":"todo","command":{"prompt":"p","notify_on_terminal":false}}
                """);
        assertEquals(Boolean.FALSE,
                CollaborationPlugin.taskFromPayload(falsePayload, "task").notifyOnTerminal);
    }

    @Test
    void taskFromPayloadParsesTodoAttachments() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JsonNode payload = mapper.readTree("""
                {"task_id":"todo-4","task_kind":"todo","command":{"prompt":"p","flow_id":"flow-1","files":["flow-1/session-1/report.docx"," ","",7]}}
                """);
        CollaborationPlugin.TaskDispatch task = CollaborationPlugin.taskFromPayload(payload, "task");
        // 后端 dispatch_todo_task 归一化后的附件路径；非字符串与空白项忽略。
        assertEquals(java.util.List.of("flow-1/session-1/report.docx"), task.files);
        JsonNode emptyPayload = mapper.readTree("""
                {"task_id":"todo-5","task_kind":"todo","command":{"prompt":"p","files":[]}}
                """);
        org.junit.jupiter.api.Assertions.assertNull(
                CollaborationPlugin.taskFromPayload(emptyPayload, "task").files);
    }

    @Test
    void taskFromPayloadParsesCallerIdentityFromTopLevel() throws Exception {
        // 后端 _build_dispatch_payload：source_principal_type/source_principal_id 在顶层，
        // 不在 command 内；agent 形态 source_principal_id 是主体 id。
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JsonNode payload = mapper.readTree("""
                {"task_id":"todo-3","task_kind":"todo","source_principal_type":"agent","source_principal_id":"principal-caller","command":{"prompt":"p","flow_id":"flow-1"}}
                """);
        CollaborationPlugin.TaskDispatch task = CollaborationPlugin.taskFromPayload(payload, "task");
        assertEquals("agent", task.sourcePrincipalType);
        assertEquals("principal-caller", task.sourcePrincipalId);
        // command 内同名键不得覆盖顶层（顶层是派发权威）。
        JsonNode nested = mapper.readTree("""
                {"task_id":"todo-4","task_kind":"todo","source_principal_type":"agent","source_principal_id":"principal-top","command":{"prompt":"p","source_principal_id":"principal-nested"}}
                """);
        assertEquals("principal-top",
                CollaborationPlugin.taskFromPayload(nested, "task").sourcePrincipalId);
    }

    @Test
    void taskFromPayloadCallerIdentityNullWhenAbsentAndUserFormPreserved() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        // 缺失 → null（不误造默认值）。
        JsonNode absent = mapper.readTree("""
                {"task_id":"task-2","task_kind":"remote_task","command":{"input_value":"run"}}
                """);
        CollaborationPlugin.TaskDispatch task = CollaborationPlugin.taskFromPayload(absent, "task");
        org.junit.jupiter.api.Assertions.assertNull(task.sourcePrincipalType);
        org.junit.jupiter.api.Assertions.assertNull(task.sourcePrincipalId);
        // user 形态：source_principal_id 是裸 userid（后端 create_task 归一化），原样保留，
        // 由消费方负责不得当作主体 id 使用。
        JsonNode userForm = mapper.readTree("""
                {"task_id":"task-3","task_kind":"remote_task","source_principal_type":"user","source_principal_id":"100000","command":{"input_value":"run"}}
                """);
        CollaborationPlugin.TaskDispatch userTask = CollaborationPlugin.taskFromPayload(userForm, "task");
        assertEquals("user", userTask.sourcePrincipalType);
        assertEquals("100000", userTask.sourcePrincipalId);
    }

    @Test
    void resumeRequestDeliversTypedFieldsAndDeduplicatesByNotificationId() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        java.util.List<CollaborationPlugin.ResumeRequest> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        plugin.onResumeRequested(received::add);
        String message = """
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"checkpoint-1:4","checkpoint_id":"checkpoint-1","checkpoint_version":4,"session_id":"session-1","run_id":"run-1","flow_id":"flow-1","resume_stage":"tool_results","reason":"tool_results_ready","expires_at":"2099-01-01T00:00:00+00:00"}}
                """;

        plugin.handleMessage(message);
        // GS: the platform redelivers the SAME notification_id until an ack arrives; an
        // unacknowledged notification must reach the handler again (no receipt-based dedup).
        plugin.handleMessage(message);

        assertEquals(2, received.size());
        CollaborationPlugin.ResumeRequest request = received.get(0);
        assertEquals("checkpoint-1:4", request.notificationId);
        assertEquals("checkpoint-1", request.checkpointId);
        assertEquals(4, request.checkpointVersion);
        assertEquals("session-1", request.sessionId);
        assertEquals("run-1", request.runId);
        assertEquals("flow-1", request.flowId);
        assertEquals("tool_results_ready", request.reason);
        assertTrue(plugin.sent.isEmpty());

        plugin.sendResumeNotificationAck(request.notificationId, request.checkpointId,
                request.checkpointVersion, "accepted");
        JsonNode ack = plugin.sent.remove();
        assertEquals("agent_loop.resume_notification_ack", ack.get("event").asText());
        assertEquals("checkpoint-1:4", ack.get("payload").get("notification_id").asText());
        assertEquals("checkpoint-1", ack.get("payload").get("checkpoint_id").asText());
        assertEquals(4, ack.get("payload").get("checkpoint_version").asInt());
        assertEquals("accepted", ack.get("payload").get("result").asText());

        // After the terminal ack, further redeliveries of the same notification are suppressed.
        plugin.handleMessage(message);
        assertEquals(2, received.size());
    }

    @Test
    void resumeRequestWithoutHandlerAnswersIgnoredUnsupported() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-1","checkpoint_id":"checkpoint-1","checkpoint_version":2}}
                """);

        JsonNode ack = awaitFrame(plugin);
        assertEquals("agent_loop.resume_notification_ack", ack.get("event").asText());
        assertEquals("ignored_unsupported", ack.get("payload").get("result").asText());
    }

    @Test
    void resumeHandlerFailureDoesNotSwallowPlatformRedelivery() {
        // GS regression (r2d): the first delivery fails transiently (503 server_draining)
        // without any ack; the platform redelivers the SAME notification_id. The redelivery
        // must reach the handler again — receipt-based dedup stranded the checkpoint forever.
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicInteger attempts = new AtomicInteger();
        java.util.List<CollaborationPlugin.ResumeRequest> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        plugin.onResumeRequested(request -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("REST error 503");
            }
            received.add(request);
        });
        String message = """
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"checkpoint-9:2","checkpoint_id":"checkpoint-9","checkpoint_version":2,"session_id":"session-9","run_id":"run-9","flow_id":"flow-9"}}
                """;

        plugin.handleMessage(message);
        assertTrue(received.isEmpty());
        assertTrue(plugin.sent.isEmpty());

        plugin.handleMessage(message);
        assertEquals(1, received.size());
        assertEquals("checkpoint-9:2", received.get(0).notificationId);

        plugin.sendResumeNotificationAck("checkpoint-9:2", "checkpoint-9", 2, "accepted");
        assertEquals("accepted", plugin.sent.remove().get("payload").get("result").asText());
        plugin.handleMessage(message);
        assertEquals(1, received.size());
    }

    @Test
    void resumeRequestGuardsExpiredStaleAndInvalidPayloads() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        java.util.List<CollaborationPlugin.ResumeRequest> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        plugin.onResumeRequested(received::add);

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-expired","checkpoint_id":"checkpoint-1","checkpoint_version":2,"expires_at":"2000-01-01T00:00:00+00:00"}}
                """);
        assertEquals("ignored_expired", awaitFrame(plugin).get("payload").get("result").asText());

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.checkpoint_state","payload":{"checkpoint_id":"checkpoint-2","checkpoint_version":9,"status":"ready"}}
                """);
        assertTrue(plugin.sent.isEmpty());
        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-stale","checkpoint_id":"checkpoint-2","checkpoint_version":8}}
                """);
        assertEquals("ignored_stale", awaitFrame(plugin).get("payload").get("result").asText());

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-invalid","checkpoint_id":"checkpoint-3"}}
                """);
        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-invalid-2","checkpoint_id":"checkpoint-3","checkpoint_version":0}}
                """);
        assertTrue(plugin.sent.isEmpty());
        assertTrue(received.isEmpty());
    }

    @Test
    void checkpointStateTracksVersionAndCliTunnelEventsAreExcluded() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicReference<JsonNode> state = new AtomicReference<>();
        AtomicReference<JsonNode> origin = new AtomicReference<>();
        plugin.onCheckpointState(state::set).onOriginAvailable(origin::set);
        java.util.List<CollaborationPlugin.ResumeRequest> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        plugin.onResumeRequested(received::add);

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.checkpoint_state","payload":{"checkpoint_id":"checkpoint-1","checkpoint_version":5}}
                """);
        assertEquals(5, state.get().path("checkpoint_version").asInt());
        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.origin_available","payload":{"checkpoint_id":"checkpoint-1"}}
                """);
        assertEquals("checkpoint-1", origin.get().path("checkpoint_id").asText());

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.persistence_activate","payload":{}}
                """);
        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.persistence_active","payload":{}}
                """);
        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.event","payload":{}}
                """);
        assertTrue(plugin.sent.isEmpty());

        plugin.handleMessage("""
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-1","checkpoint_id":"checkpoint-1","checkpoint_version":5}}
                """);
        assertEquals(1, received.size());
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void notificationDeliveryIsAcknowledgedAndHandlerSeesEachDeliveryOnce() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        java.util.List<JsonNode> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        plugin.onNotification(received::add);
        String message = """
                {"type":"collaboration","event":"notification.deliver","payload":{"notification_id":"n-1","delivery_id":"d-1","intent":"notice","title":"审批提醒","delivery":{"status":"pending","ack_at":null,"read_at":null}}}
                """;

        plugin.handleMessage(message);
        plugin.handleMessage(message);

        assertEquals(1, received.size());
        assertEquals("n-1", received.get(0).path("notification_id").asText());
        assertEquals("审批提醒", received.get(0).path("title").asText());
        assertEquals(2, plugin.sent.size());
        for (JsonNode ack : plugin.sent) {
            assertEquals("notification.ack", ack.get("event").asText());
            assertEquals("d-1", ack.get("payload").get("delivery_id").asText());
        }

        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.deliver","payload":{"notification_id":"n-2"}}
                """);
        assertEquals(2, plugin.sent.size());
        assertEquals(1, received.size());
    }

    @Test
    void notificationRecentAcksOnlyUnacknowledgedItemsAndDeduplicatesRedelivery() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        java.util.List<JsonNode> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        plugin.onNotification(received::add);

        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.recent","payload":{"notifications":[{"notification_id":"n-1","delivery_id":"d-1","delivery":{"ack_at":null}},{"notification_id":"n-2","delivery_id":"d-2","delivery":{"ack_at":"2026-11-21T10:00:00+00:00"}}],"next_cursor":"d-2"}}
                """);

        assertEquals(2, received.size());
        // The page carries a cursor: one delivery ack, then the follow-up page request.
        assertEquals(2, plugin.sent.size());
        JsonNode ack = plugin.sent.remove();
        assertEquals("notification.ack", ack.get("event").asText());
        assertEquals("d-1", ack.get("payload").get("delivery_id").asText());
        JsonNode nextPage = plugin.sent.remove();
        assertEquals("notification.fetch_recent", nextPage.get("event").asText());
        assertEquals("d-2", nextPage.get("payload").get("cursor").asText());
        assertEquals(50, nextPage.get("payload").get("limit").asInt());
        assertTrue(nextPage.get("payload").get("unread_only").asBoolean());
        assertTrue(nextPage.get("payload").get("unacked_only").asBoolean());

        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.deliver","payload":{"notification_id":"n-1","delivery_id":"d-1"}}
                """);
        assertEquals(2, received.size());
        assertEquals(1, plugin.sent.size());
        assertEquals("notification.ack", plugin.sent.remove().get("event").asText());
    }

    @Test
    void notificationRecentFollowsPagesUntilTheNewestDeliveryAndStopsOnStalledCursor() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<String> received = new CopyOnWriteArrayList<>();
        plugin.onNotification(delivery -> received.add(delivery.path("delivery_id").asText()));
        plugin.fetchRecentNotifications(20, null);
        JsonNode first = plugin.sent.remove();
        assertEquals("notification.fetch_recent", first.get("event").asText());
        assertTrue(first.get("payload").get("unread_only").asBoolean());
        assertTrue(first.get("payload").get("unacked_only").asBoolean());
        assertFalse(first.get("payload").has("cursor"));

        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.recent","payload":{"notifications":[{"notification_id":"n-1","delivery_id":"d-1","delivery":{"ack_at":"2026-11-21T10:00:00+00:00"}}],"next_cursor":"d-1"}}
                """);
        JsonNode second = plugin.sent.remove();
        assertEquals("d-1", second.get("payload").get("cursor").asText());
        assertEquals(20, second.get("payload").get("limit").asInt());
        assertTrue(plugin.sent.isEmpty());

        // Last page: no cursor, no further request.
        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.recent","payload":{"notifications":[{"notification_id":"n-2","delivery_id":"d-2","delivery":{"ack_at":"2026-11-21T10:00:00+00:00"}}],"next_cursor":null}}
                """);
        assertEquals(List.of("d-1", "d-2"), received);
        assertTrue(plugin.sent.isEmpty());

        // A cursor equal to the one just requested cannot advance: stop instead of looping.
        plugin.handleMessage("""
                {"type":"collaboration","event":"notification.recent","payload":{"notifications":[{"notification_id":"n-3","delivery_id":"d-3","delivery":{"ack_at":"2026-11-21T10:00:00+00:00"}}],"next_cursor":"d-1"}}
                """);
        assertEquals(List.of("d-1", "d-2", "d-3"), received);
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void notificationRecentStopsChainingPagesAtTheReplayCap() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.fetchRecentNotifications(50, null);
        assertEquals("notification.fetch_recent", plugin.sent.remove().get("event").asText());

        int followed = 0;
        for (int page = 1; page <= 25; page++) {
            plugin.handleMessage("{\"type\":\"collaboration\",\"event\":\"notification.recent\",\"payload\":"
                    + "{\"notifications\":[],\"next_cursor\":\"d-" + page + "\"}}");
            if (plugin.sent.poll() != null) {
                followed++;
            }
        }

        // 20 pages per burst: the first request plus 19 chained ones.
        assertEquals(19, followed);
    }

    @Test
    void notificationReadAndFetchRecentUseBackendRequiredFields() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);

        plugin.markNotificationRead("d-1");
        JsonNode read = plugin.sent.remove();
        assertEquals("notification.read", read.get("event").asText());
        assertEquals("d-1", read.get("payload").get("delivery_id").asText());
        assertThrows(IllegalArgumentException.class, () -> plugin.markNotificationRead(" "));

        plugin.fetchRecentNotifications(50, "d-2");
        JsonNode fetch = plugin.sent.remove();
        assertEquals("notification.fetch_recent", fetch.get("event").asText());
        assertEquals(50, fetch.get("payload").get("limit").asInt());
        assertEquals("d-2", fetch.get("payload").get("cursor").asText());
        assertTrue(fetch.get("payload").get("unread_only").asBoolean());
        assertTrue(fetch.get("payload").get("unacked_only").asBoolean());

        plugin.fetchRecentNotifications(100, null);
        JsonNode fetchAll = plugin.sent.remove();
        assertEquals(100, fetchAll.get("payload").get("limit").asInt());
        assertFalse(fetchAll.get("payload").has("cursor"));
        assertThrows(IllegalArgumentException.class, () -> plugin.fetchRecentNotifications(0, null));
        assertThrows(IllegalArgumentException.class, () -> plugin.fetchRecentNotifications(101, null));
    }

    @Test
    void resumeRequestHandlerFailureAllowsPlatformRedelivery() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        AtomicInteger attempts = new AtomicInteger();
        List<CollaborationPlugin.ResumeRequest> received = new CopyOnWriteArrayList<>();
        plugin.onResumeRequested(request -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("resume bootstrap failed");
            }
            received.add(request);
        });
        String message = """
                {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-redeliver","checkpoint_id":"checkpoint-1","checkpoint_version":3,"session_id":"session-1"}}
                """;

        plugin.handleMessage(message);
        assertTrue(plugin.sent.isEmpty());
        plugin.handleMessage(message);

        assertEquals(2, attempts.get());
        assertEquals(1, received.size());
        // GS: without a terminal ack the platform keeps redelivering the same notification_id;
        // every redelivery must reach the handler (in-flight duplicates are gated downstream
        // by the worker's already_running answer and the session resume lease).
        plugin.handleMessage(message);
        assertEquals(3, attempts.get());
        assertEquals(2, received.size());

        // Only a sent terminal ack suppresses further redeliveries.
        plugin.sendResumeNotificationAck("n-redeliver", "checkpoint-1", 3, "accepted");
        assertEquals("accepted", plugin.sent.remove().get("payload").get("result").asText());
        plugin.handleMessage(message);
        assertEquals(3, attempts.get());
    }

    @Test
    void resumeAckGoesOverRestAndSuppressesRedeliveryWithoutAWsFrame() throws Exception {
        AtomicReference<String> request = new AtomicReference<>();
        HttpServer server = resumeAckServer(200, request);
        try {
            RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key");
            List<CollaborationPlugin.ResumeRequest> received = new CopyOnWriteArrayList<>();
            plugin.onResumeRequested(received::add);
            String message = """
                    {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"checkpoint-1:4","checkpoint_id":"checkpoint-1","checkpoint_version":4}}
                    """;
            plugin.handleMessage(message);

            assertTrue(plugin.sendResumeNotificationAck("checkpoint-1:4", "checkpoint-1", 4, "accepted"));

            JsonNode recorded = MAPPER.readTree(request.get());
            assertEquals("POST", recorded.path("method").asText());
            assertEquals("/api/v1/run/checkpoints/checkpoint-1/resume-notification-ack", recorded.path("path").asText());
            assertEquals("Bearer key", recorded.path("authorization").asText());
            JsonNode body = recorded.path("body");
            assertEquals("checkpoint-1:4", body.path("notification_id").asText());
            assertEquals(4, body.path("checkpoint_version").asInt());
            assertEquals("client-1", body.path("client_id").asText());
            assertEquals("device-1", body.path("device_id").asText());
            // The backend never consumes result / checkpoint_id on this call (Electron d9857101).
            assertFalse(body.has("result"));
            assertFalse(body.has("checkpoint_id"));
            assertTrue(plugin.sent.isEmpty());

            plugin.handleMessage(message);
            assertEquals(1, received.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resumeAckFallsBackToTheWsFrameWhenRestIsUnavailable() throws Exception {
        AtomicReference<String> request = new AtomicReference<>();
        HttpServer server = resumeAckServer(404, request);
        try {
            RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key");
            List<CollaborationPlugin.ResumeRequest> received = new CopyOnWriteArrayList<>();
            plugin.onResumeRequested(received::add);
            String message = """
                    {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-1","checkpoint_id":"checkpoint-1","checkpoint_version":2}}
                    """;
            plugin.handleMessage(message);

            assertTrue(plugin.sendResumeNotificationAck("n-1", "checkpoint-1", 2, "accepted"));

            assertEquals("/api/v1/run/checkpoints/checkpoint-1/resume-notification-ack",
                    MAPPER.readTree(request.get()).path("path").asText());
            JsonNode ack = plugin.sent.remove();
            assertEquals("agent_loop.resume_notification_ack", ack.get("event").asText());
            assertEquals("n-1", ack.get("payload").get("notification_id").asText());
            assertEquals("accepted", ack.get("payload").get("result").asText());
            plugin.handleMessage(message);
            assertEquals(1, received.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resumeAckLostOnBothChannelsDoesNotSuppressPlatformRedelivery() throws Exception {
        // Regression: the ack used to be marked as sent even when no socket was attached, so the
        // platform's redelivery after reconnect was dropped and the checkpoint stayed frozen.
        AtomicReference<String> request = new AtomicReference<>();
        HttpServer server = resumeAckServer(404, request);
        try {
            RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key");
            plugin.socketLive = false;
            List<CollaborationPlugin.ResumeRequest> received = new CopyOnWriteArrayList<>();
            plugin.onResumeRequested(received::add);
            String message = """
                    {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-1","checkpoint_id":"checkpoint-1","checkpoint_version":2}}
                    """;
            plugin.handleMessage(message);

            assertFalse(plugin.sendResumeNotificationAck("n-1", "checkpoint-1", 2, "accepted"));

            assertEquals(1, plugin.sent.size());
            plugin.handleMessage(message);
            assertEquals(2, received.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void ignoredResumeAckDoesNotBlockTheListenerThread() throws Exception {
        // A slow REST ack must not stall handleMessage: inbound frames keep flowing meanwhile.
        AtomicReference<String> request = new AtomicReference<>();
        HttpServer server = resumeAckServer(404, request, 1500);
        try {
            RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key");
            long started = System.nanoTime();
            plugin.handleMessage("""
                    {"type":"collaboration","event":"agent_loop.resume_requested","payload":{"notification_id":"n-expired","checkpoint_id":"checkpoint-1","checkpoint_version":2,"expires_at":"2000-01-01T00:00:00+00:00"}}
                    """);

            assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(1000),
                    "handleMessage waited for the REST ack");
            assertEquals("ignored_expired", awaitFrame(plugin).get("payload").get("result").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resumeAckRestGoesThroughTheWiredPosterWithoutUsingTheSocket() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        List<String> posted = new CopyOnWriteArrayList<>();
        AtomicReference<JsonNode> body = new AtomicReference<>();
        plugin.restPoster((path, payload) -> {
            posted.add(path);
            body.set(payload.deepCopy());
            return MAPPER.createObjectNode();
        });

        assertTrue(plugin.sendResumeNotificationAck("n-1", "checkpoint-1", 2, "accepted"));

        assertEquals(List.of("/api/v1/run/checkpoints/checkpoint-1/resume-notification-ack"), posted);
        assertEquals(2, body.get().path("checkpoint_version").asInt());
        assertEquals("n-1", body.get().path("notification_id").asText());
        assertEquals("client-1", body.get().path("client_id").asText());
        assertEquals("device-1", body.get().path("device_id").asText());
        assertTrue(plugin.sent.isEmpty());
    }

    @Test
    void resumeAckFallsBackToWsWhenTheWiredPosterRejectsTheCall() {
        RecordingPlugin plugin = new RecordingPlugin(CollaborationPlugin.ROLE_COLLABORATION_WORKER);
        plugin.restPoster((path, payload) -> {
            throw new java.io.IOException("session token rejected after re-exchange");
        });

        assertTrue(plugin.sendResumeNotificationAck("n-1", "checkpoint-1", 2, "accepted"));

        assertEquals("agent_loop.resume_notification_ack", plugin.sent.remove().get("event").asText());
    }

    /** One-endpoint REST stub recording the request as JSON; answers the given status for every call. */
    private static HttpServer resumeAckServer(int status, AtomicReference<String> request) throws Exception {
        return resumeAckServer(status, request, 0);
    }

    private static HttpServer resumeAckServer(int status, AtomicReference<String> request,
                                              long delayMillis) throws Exception {
        HttpServer server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            request.set(MAPPER.createObjectNode()
                    .put("method", exchange.getRequestMethod())
                    .put("path", exchange.getRequestURI().getPath())
                    .put("authorization", exchange.getRequestHeaders().getFirst("Authorization"))
                    .set("body", MAPPER.readTree(body)).toString());
            byte[] bytes = "{\"acknowledged\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void concurrentSendsAreSerializedOnTheWebSocket() throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin(
                "http://localhost", "key", CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                "client-1", "device-1", null, Map.of());
        ProbeWebSocket probe = new ProbeWebSocket();
        java.lang.reflect.Field field = CollaborationPlugin.class.getDeclaredField("webSocket");
        field.setAccessible(true);
        field.set(plugin, probe);

        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            final int index = i;
            Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    for (int n = 0; n < 8; n++) {
                        plugin.sendTaskStatus("task-" + index, "running");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));

        assertEquals(threads * 8, probe.completed.get());
        assertEquals(0, probe.overlaps.get());
        assertEquals(1, probe.maxConcurrent.get());
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertTrue(condition.getAsBoolean());
    }

    private static final class ProbeWebSocket implements WebSocket {
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxConcurrent = new AtomicInteger();
        private final AtomicInteger overlaps = new AtomicInteger();
        private final AtomicInteger completed = new AtomicInteger();

        @Override
        public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
            int current = inFlight.incrementAndGet();
            maxConcurrent.accumulateAndGet(current, Math::max);
            if (current > 1) {
                overlaps.incrementAndGet();
            }
            return CompletableFuture.supplyAsync(() -> {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                inFlight.decrementAndGet();
                completed.incrementAndGet();
                return this;
            });
        }

        @Override
        public CompletableFuture<WebSocket> sendBinary(java.nio.ByteBuffer data, boolean last) {
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public CompletableFuture<WebSocket> sendPing(java.nio.ByteBuffer message) {
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public CompletableFuture<WebSocket> sendPong(java.nio.ByteBuffer message) {
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public void request(long n) {
        }

        @Override
        public String getSubprotocol() {
            return "";
        }

        @Override
        public boolean isOutputClosed() {
            return false;
        }

        @Override
        public boolean isInputClosed() {
            return false;
        }

        @Override
        public void abort() {
        }
    }

    private static void assertSchedulePayload(JsonNode envelope, String event) {
        assertEquals(event, envelope.get("event").asText());
        JsonNode payload = envelope.get("payload");
        assertEquals("schedule", payload.get("task_type").asText());
        assertEquals("schedule-1", payload.get("schedule_id").asText());
        assertEquals("run-record-1", payload.get("run_record_id").asText());
    }

    private static final class RecordingPlugin extends CollaborationPlugin {
        private final ConcurrentLinkedQueue<JsonNode> sent = new ConcurrentLinkedQueue<>();
        // false simulates "no live socket": frames are recorded but reported as undeliverable.
        private boolean socketLive = true;

        private RecordingPlugin(String role) {
            this(role, "http://localhost", "key");
        }

        private RecordingPlugin(String role, String baseUrl, String apiKey) {
            super(baseUrl, apiKey, role, "client-1", "device-1",
                    ROLE_PRIMARY_CLI.equals(role) ? "instance-1" : null, Map.of());
        }

        @Override
        boolean send(JsonNode envelope) {
            sent.add(envelope.deepCopy());
            return socketLive;
        }
    }

    /** Waits for the next frame the plugin handed to send(); acks raised inside the listener are asynchronous. */
    private static JsonNode awaitFrame(RecordingPlugin plugin) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JsonNode frame = plugin.sent.poll();
            if (frame != null) {
                return frame;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("No outbound collaboration frame arrived");
    }
}
