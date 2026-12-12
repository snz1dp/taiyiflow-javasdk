package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlatformTaskReporterTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TASK_PATH = "/api/v1/agents/client/collaborations/task-1";
    private static final String RUN_PATH = "/api/v1/agents/client/schedules/runs/run-record-1";

    private HttpServer server;
    private String baseUrl;
    private final List<RequestRecord> requests = new ArrayList<>();
    private ObjectNode taskSnapshot;
    private ObjectNode runSnapshot;
    private boolean conflictNextTaskPatch;
    private Integer feedbackStatus;
    private boolean feedbackTransitions = true;
    private boolean feedbackNextConflict;
    private boolean feedbackDisconnect;
    private boolean feedbackUnauthorizedOnce;

    @BeforeEach
    void startServer() throws Exception {
        taskSnapshot = MAPPER.createObjectNode().put("id", "task-1").put("status", "dispatched").put("version", 3);
        runSnapshot = MAPPER.createObjectNode().put("id", "run-record-1").put("status", "running");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String rawBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode body = rawBody.isEmpty() ? null : MAPPER.readTree(rawBody);
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            synchronized (requests) {
                requests.add(new RequestRecord(method, path, authorization, body));
            }
            int status = "Bearer old-token".equals(authorization) ? 401 : 200;
            JsonNode response = MAPPER.createObjectNode();
            if (status == 200 && "GET".equals(method) && TASK_PATH.equals(path)) {
                response = taskSnapshot;
            } else if (status == 200 && "PATCH".equals(method) && TASK_PATH.equals(path)) {
                if (conflictNextTaskPatch) {
                    conflictNextTaskPatch = false;
                    taskSnapshot.put("status", "running");
                    taskSnapshot.put("version", taskSnapshot.path("version").asInt() + 1);
                    status = 409;
                } else {
                    apply(taskSnapshot, body);
                    response = taskSnapshot;
                }
            } else if (status == 200 && "GET".equals(method) && RUN_PATH.equals(path)) {
                response = runSnapshot;
            } else if (status == 200 && "POST".equals(method) && (RUN_PATH + "/report").equals(path)) {
                apply(runSnapshot, body);
                response = runSnapshot;
            } else if (status == 200 && "POST".equals(method) && (TASK_PATH + "/feedback").equals(path)
                    && feedbackUnauthorizedOnce) {
                // Expired user session token on the feedback endpoint.
                feedbackUnauthorizedOnce = false;
                status = 401;
            } else if (status == 200 && "POST".equals(method) && (TASK_PATH + "/feedback").equals(path)) {
                if (feedbackDisconnect) {
                    // Transport failure: the connection drops before any response.
                    exchange.close();
                    return;
                }
                // null = backend without the feedback endpoint (older deployment).
                status = feedbackStatus == null ? 404 : feedbackStatus;
                if (status == 200 && feedbackTransitions) {
                    apply(taskSnapshot, body);
                }
                if (status == 409 && feedbackNextConflict) {
                    // The cancellation was confirmed elsewhere in between.
                    feedbackNextConflict = false;
                    taskSnapshot.put("status", "cancelled").put("cancel_request_id", "cancel-1");
                }
                response = MAPPER.createObjectNode().put("task_id", "task-1").put("accepted", true);
            }
            byte[] bytes = (status == 401 ? "{\"message\":\"unauthorized\"}" : MAPPER.writeValueAsString(response))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void refreshesDynamicTokenAndConfirmsTaskAndScheduleReports() throws Exception {
        PlatformTaskReporter reporter = reporter();
        CollaborationPlugin.TaskDispatch task = task();
        reporter.running(task, MAPPER.createObjectNode().put("percent", 10));
        reporter.success(task, Map.of("summary", "done"));
        reporter.success(schedule(), "done");
        synchronized (requests) {
            assertEquals(7, requests.size());
            assertEquals("Bearer old-token", requests.get(0).authorization);
            assertEquals("Bearer new-token", requests.get(1).authorization);
            assertEquals("GET", requests.get(0).method);
            assertEquals(TASK_PATH, requests.get(0).path);
            assertEquals("PATCH", requests.get(2).method);
            assertEquals(3, requests.get(2).body.required("expected_version").asInt());
            // R5 缺陷修复（D-STATE）：running 带 progress 走进度回报（仅 status_payload，不带 status），
            // 避免平台 running → running 流转拒绝（409）。
            assertEquals(false, requests.get(2).body.has("status"));
            assertEquals(10, requests.get(2).body.required("status_payload").required("percent").asInt());
            assertEquals(4, requests.get(4).body.required("expected_version").asInt());
            assertEquals("done", requests.get(4).body.required("result_payload").required("summary").asText());
            assertEquals("GET", requests.get(5).method);
            assertEquals(RUN_PATH, requests.get(5).path);
            assertEquals(RUN_PATH + "/report", requests.get(6).path);
            assertEquals("done", requests.get(6).body.required("result_payload").required("result").asText());
        }
    }

    @Test
    void identicalTerminalReportIsIdempotentAndDifferentResultDoesNotOverwrite() throws Exception {
        taskSnapshot.put("status", "success").put("version", 8);
        taskSnapshot.putObject("result_payload").put("summary", "done");
        PlatformTaskReporter reporter = reporter();
        reporter.success(task(), Map.of("summary", "done"));
        assertThrows(PlatformTaskReporter.ReportConflictException.class,
                () -> reporter.success(task(), Map.of("summary", "other")));
        synchronized (requests) {
            assertEquals(3, requests.size());
            assertEquals("GET", requests.get(0).method);
            assertEquals("GET", requests.get(1).method);
            assertEquals("GET", requests.get(2).method);
        }
    }

    @Test
    void versionConflictRereadsAndRetriesOnlyLegalTransition() throws Exception {
        conflictNextTaskPatch = true;
        PlatformTaskReporter reporter = reporter();
        reporter.success(task(), "done");
        synchronized (requests) {
            assertEquals(5, requests.size());
            assertEquals(3, requests.get(2).body.required("expected_version").asInt());
            assertEquals(4, requests.get(4).body.required("expected_version").asInt());
            assertEquals("success", requests.get(4).body.required("status").asText());
        }
    }

    @Test
    void cancelledUsesWsChannelAndRepeatsWithoutResending() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledStatusSender((taskId, requestId, version) -> {
            sent.add(taskId + "|" + requestId + "|" + version);
            // 模拟 WS 送达后平台落库 cancelled（后端 _resolve_feedback_status）。
            taskSnapshot.put("status", "cancelled").put("version", 10);
            taskSnapshot.put("cancel_request_id", requestId);
        });
        reporter.cancelled(task(), "cancel-1");
        reporter.cancelled(task(), "cancel-1");
        synchronized (requests) {
            // D-AI4-CANCEL：REST 只读快照，不发 PATCH（后端 schema 拒绝 cancelled）。
            // 首次 GET 401 触发令牌刷新重读，共 3 次 GET。
            assertEquals(3, requests.size());
            assertEquals("GET", requests.get(0).method);
            assertEquals("GET", requests.get(1).method);
            assertEquals("GET", requests.get(2).method);
        }
        assertEquals(List.of("task-1|cancel-1|9"), sent);
    }

    @Test
    void cancelledPrefersRestFeedbackAndSkipsTheWsSender() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        feedbackStatus = 200;
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledFeedbackIdentity("client-1", "device-1")
                .cancelledStatusSender((taskId, requestId, version) -> sent.add(taskId));

        reporter.cancelled(task(), "cancel-1");
        reporter.cancelled(task(), "cancel-1");

        assertTrue(sent.isEmpty());
        synchronized (requests) {
            // 首次 GET 401 触发令牌刷新重读；POST 后只读复核快照；第二次调用按 cancelled 快照幂等短路。
            assertEquals(List.of("GET", "GET", "POST", "GET", "GET"),
                    requests.stream().map(request -> request.method).toList());
            RequestRecord feedback = requests.get(2);
            // 会话令牌过期：首个 GET 401 后用持久化令牌换牌，反馈请求携带换取到的新会话令牌。
            assertEquals("Bearer old-token", requests.get(0).authorization);
            assertEquals("Bearer new-token", feedback.authorization);
            assertEquals(TASK_PATH + "/feedback", feedback.path);
            assertEquals("status", feedback.body.required("event").asText());
            assertEquals("cancelled", feedback.body.required("status").asText());
            assertEquals("client-1", feedback.body.required("client_id").asText());
            assertEquals("device-1", feedback.body.required("device_id").asText());
            assertEquals(9, feedback.body.required("expected_version").asInt());
            assertEquals("cancel-1", feedback.body.path("status_payload").path("cancel_request_id").asText());
        }
    }

    @Test
    void cancelledFallsBackToWsWhenRestFeedbackIsUnavailable() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledFeedbackIdentity("client-1", "device-1")
                .cancelledStatusSender((taskId, requestId, version) -> {
                    sent.add(taskId + "|" + requestId + "|" + version);
                    taskSnapshot.put("status", "cancelled").put("version", 10);
                });

        reporter.cancelled(task(), "cancel-1");

        assertEquals(List.of("task-1|cancel-1|9"), sent);
        synchronized (requests) {
            assertEquals(List.of("GET", "GET", "POST"),
                    requests.stream().map(request -> request.method).toList());
        }
    }

    @Test
    void cancelledFallsBackToWsWhenRestFeedbackTransportFails() throws Exception {
        // 连接级失败（非 HTTP 状态）：REST 路由不可达而协同 WS 仍在线时仍须送达。
        taskSnapshot.put("status", "running").put("version", 9);
        feedbackDisconnect = true;
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledFeedbackIdentity("client-1", "device-1")
                .cancelledStatusSender((taskId, requestId, version) -> sent.add(taskId));

        reporter.cancelled(task(), "cancel-1");

        assertEquals(List.of("task-1"), sent);
        synchronized (requests) {
            assertEquals(List.of("GET", "GET", "POST"),
                    requests.stream().map(request -> request.method).toList());
        }
    }

    @Test
    void cancelledFeedback401IsNeverTreatedAsAnUnavailableEndpoint() throws Exception {
        // 401 是会话令牌失效而非接口不可用：换牌重试后仍 401 则抛出进入 REPORT_UNKNOWN，
        // 不得降级到 WS（WS 握手用的是同一枚已失效的令牌）。
        taskSnapshot.put("status", "running").put("version", 9);
        feedbackStatus = 200;
        feedbackUnauthorizedOnce = true;
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledFeedbackIdentity("client-1", "device-1")
                .cancelledStatusSender((taskId, requestId, version) -> sent.add(taskId));

        io.taiyiflow.sdk.transport.rest.RestClient.RestException error = assertThrows(
                io.taiyiflow.sdk.transport.rest.RestClient.RestException.class,
                () -> reporter.cancelled(task(), "cancel-1"));

        assertEquals(401, error.getStatusCode());
        assertEquals(List.of(), sent);
        synchronized (requests) {
            assertEquals(List.of("GET", "GET", "POST"),
                    requests.stream().map(request -> request.method).toList());
        }
    }

    @Test
    void cancelledFallsBackToWsWhenFeedbackIsAcceptedWithoutTransition() throws Exception {
        // 后端对归属或目标终端不匹配的回报静默丢弃，但仍答复 accepted。
        taskSnapshot.put("status", "running").put("version", 9);
        feedbackStatus = 200;
        feedbackTransitions = false;
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledFeedbackIdentity("client-1", "device-1")
                .cancelledStatusSender((taskId, requestId, version) -> sent.add(taskId));

        reporter.cancelled(task(), "cancel-1");

        assertEquals(List.of("task-1"), sent);
        synchronized (requests) {
            assertEquals(List.of("GET", "GET", "POST", "GET"),
                    requests.stream().map(request -> request.method).toList());
        }
    }

    @Test
    void cancelledFeedbackConflictRereadsAndStopsWhenAlreadyCancelled() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        feedbackStatus = 409;
        feedbackNextConflict = true;
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.cancelledFeedbackIdentity("client-1", "device-1")
                .cancelledStatusSender((taskId, requestId, version) -> sent.add(taskId));

        reporter.cancelled(task(), "cancel-1");

        assertTrue(sent.isEmpty());
        synchronized (requests) {
            assertEquals(List.of("GET", "GET", "POST", "GET"),
                    requests.stream().map(request -> request.method).toList());
        }
    }

    @Test
    void cancelledFeedbackConflictTwicePropagatesForReportUnknownCompensation() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        feedbackStatus = 409;
        PlatformTaskReporter reporter = reporter();
        reporter.cancelledFeedbackIdentity("client-1", "device-1");

        assertThrows(io.taiyiflow.sdk.transport.rest.RestClient.RestException.class,
                () -> reporter.cancelled(task(), "cancel-1"));
        synchronized (requests) {
            assertEquals(List.of("GET", "GET", "POST", "GET", "POST"),
                    requests.stream().map(request -> request.method).toList());
        }
    }

    @Test
    void scheduleTerminalReportsGoOverWsSenderWithZeroRestCalls() throws Exception {
        // S-7 双凭证验收：接线 scheduleStatusSender 后，schedule 终态回报走协同 WS task.* 事件，
        // 不再发 REST /client/schedules/runs/{id}/report（tyac- 凭证调该 REST 必被白名单 403）。
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.scheduleStatusSender((scheduleId, runRecordId, status, result, error, durationMs, cancelRequestId) ->
                sent.add(scheduleId + "|" + runRecordId + "|" + status
                        + "|" + (result == null ? "-" : result) + "|" + (error == null ? "-" : error)
                        + "|" + (durationMs == null ? "-" : durationMs)
                        + "|" + (cancelRequestId == null ? "-" : cancelRequestId)));

        CollaborationPlugin.TaskDispatch sched = schedule();
        sched.scheduleId = "sched-1";
        reporter.running(sched, null);
        reporter.success(sched, "done");
        reporter.failure(sched, "boom");
        reporter.timeout(sched, "timed out", 1500L);

        synchronized (requests) {
            // WS 优先路径零 REST 请求（无 GET 快照、无 POST report）。
            assertEquals(0, requests.size());
        }
        assertEquals(List.of(
                "sched-1|run-record-1|running|-|-|-|-",
                "sched-1|run-record-1|success|{\"result\":\"done\"}|-|-|-",
                "sched-1|run-record-1|failed|-|boom|-|-",
                "sched-1|run-record-1|timeout|-|timed out|1500|-"), sent);
    }

    @Test
    void scheduleWsSenderFailurePropagatesForReportUnknownCompensation() throws Exception {
        // WS 发送器不可用时抛异常 → TaskExecutor 记 REPORT_UNKNOWN，connection.ready 后补传，绝不静默丢弃。
        PlatformTaskReporter reporter = reporter();
        reporter.scheduleStatusSender((scheduleId, runRecordId, status, result, error, durationMs, cancelRequestId) -> {
            throw new IllegalStateException("Collaboration WS not connected; schedule report undeliverable");
        });
        CollaborationPlugin.TaskDispatch sched = schedule();
        sched.scheduleId = "sched-1";
        assertThrows(IllegalStateException.class, () -> reporter.success(sched, "done"));
        synchronized (requests) {
            assertEquals(0, requests.size());
        }
    }

    @Test
    void cancelledWithoutSenderThrowsForReportUnknownCompensation() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        PlatformTaskReporter reporter = reporter();
        assertThrows(IllegalStateException.class, () -> reporter.cancelled(task(), "cancel-1"));
        synchronized (requests) {
            // 首次 GET 401 → 刷新令牌重读，共 2 次 GET。
            assertEquals(2, requests.size());
            assertEquals("GET", requests.get(0).method);
            assertEquals("GET", requests.get(1).method);
        }
    }

    @Test
    void cancelledSenderFailurePropagatesAndTerminalSnapshotShortCircuits() throws Exception {
        taskSnapshot.put("status", "running").put("version", 9);
        PlatformTaskReporter reporter = reporter();
        reporter.cancelledStatusSender((taskId, requestId, version) -> {
            throw new IllegalStateException("Collaboration WS not connected; task.status undeliverable");
        });
        assertThrows(IllegalStateException.class, () -> reporter.cancelled(task(), "cancel-1"));
        // 平台已 cancelled 且 request_id 一致：幂等短路，不再触发发送器。
        taskSnapshot.put("status", "cancelled").put("version", 10).put("cancel_request_id", "cancel-1");
        reporter.cancelled(task(), "cancel-1");
    }

    @Test
    void scheduleCancelledCarriesCancelRequestIdOverWsSender() throws Exception {
        // SC-D6: schedule cancelled 终态从 status_payload 提取 cancel_request_id 透传 WS 封套，
        // 后端 _record_schedule_task_feedback 白名单消费（非法值静默忽略）。
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.scheduleStatusSender((scheduleId, runRecordId, status, result, error, durationMs, cancelRequestId) ->
                sent.add(scheduleId + "|" + runRecordId + "|" + status + "|" + cancelRequestId));
        CollaborationPlugin.TaskDispatch sched = schedule();
        sched.scheduleId = "sched-1";
        reporter.cancelled(sched, "cancel-9");
        assertEquals(List.of("sched-1|run-record-1|cancelled|cancel-9"), sent);
        synchronized (requests) {
            // WS 优先路径零 REST 请求。
            assertEquals(0, requests.size());
        }
    }

    @Test
    void scheduleCancelledWithoutCancelRequestIdStillReportsOverWsSender() throws Exception {
        // O-4 反证：cancel_request_id 缺省时封套与旧版一致（null 透传，后端静默忽略），不阻断回报。
        PlatformTaskReporter reporter = reporter();
        List<String> sent = new ArrayList<>();
        reporter.scheduleStatusSender((scheduleId, runRecordId, status, result, error, durationMs, cancelRequestId) ->
                sent.add(scheduleId + "|" + runRecordId + "|" + status + "|" + cancelRequestId));
        CollaborationPlugin.TaskDispatch sched = schedule();
        sched.scheduleId = "sched-1";
        reporter.cancelled(sched, null);
        assertEquals(List.of("sched-1|run-record-1|cancelled|null"), sent);
    }

    @Test
    void scheduleCancelledRestFallbackCarriesStatusPayloadCancelRequestId() throws Exception {
        // SC-D REST 回退路径：未接线 WS 发送器时 cancelled 走 REST report，
        // status_payload.cancel_request_id 落库（后端 update_client_schedule_run_record 白名单消费）。
        PlatformTaskReporter reporter = reporter();
        CollaborationPlugin.TaskDispatch sched = schedule();
        sched.scheduleId = "sched-1";
        reporter.cancelled(sched, "cancel-7");
        synchronized (requests) {
            // 首次 GET 401 → 刷新令牌重读，共 3 次请求（GET×2 + POST×1）。
            assertEquals(3, requests.size());
            assertEquals("GET", requests.get(0).method);
            assertEquals(RUN_PATH, requests.get(0).path);
            assertEquals("GET", requests.get(1).method);
            assertEquals(RUN_PATH, requests.get(1).path);
            assertEquals("POST", requests.get(2).method);
            assertEquals(RUN_PATH + "/report", requests.get(2).path);
            assertEquals("cancelled", requests.get(2).body.required("status").asText());
            assertEquals("cancel-7",
                    requests.get(2).body.required("status_payload").required("cancel_request_id").asText());
        }
    }

    private PlatformTaskReporter reporter() throws Exception {
        RefreshingAuth auth = new RefreshingAuth();
        auth.authenticate(baseUrl);
        return new PlatformTaskReporter(baseUrl, auth, Duration.ofSeconds(2), Map.of());
    }

    private static CollaborationPlugin.TaskDispatch task() {
        CollaborationPlugin.TaskDispatch task = new CollaborationPlugin.TaskDispatch();
        task.taskType = "task";
        task.taskId = "task-1";
        return task;
    }

    private static CollaborationPlugin.TaskDispatch schedule() {
        CollaborationPlugin.TaskDispatch schedule = new CollaborationPlugin.TaskDispatch();
        schedule.taskType = "schedule";
        schedule.runRecordId = "run-record-1";
        return schedule;
    }

    private static void apply(ObjectNode snapshot, JsonNode report) {
        // R5 缺陷修复（D-STATE）：进度回报（progress）不带 status，仅更新 status_payload。
        if (report.has("status")) snapshot.put("status", report.required("status").asText());
        if (report.has("status_payload")) snapshot.set("status_payload", report.get("status_payload"));
        if (report.has("result_payload")) snapshot.set("result_payload", report.get("result_payload"));
        if (report.has("error_message")) snapshot.put("error_message", report.get("error_message").asText());
        if (report.path("status_payload").has("cancel_request_id")) {
            snapshot.put("cancel_request_id", report.path("status_payload").path("cancel_request_id").asText());
        }
        if (snapshot.has("version")) snapshot.put("version", snapshot.path("version").asInt() + 1);
    }

    private static final class RefreshingAuth extends WorkerAuth {
        private volatile String token = "old-token";
        @Override public String accessToken() { return token; }
        @Override protected void doAuthenticate(String baseUrl) { }
        @Override protected boolean doRefresh() { token = "new-token"; return true; }
        @Override protected boolean supportsRefresh() { return true; }
    }

    private record RequestRecord(String method, String path, String authorization, JsonNode body) { }
}
