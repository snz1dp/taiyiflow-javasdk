package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.transport.rest.CollaborationTaskClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.transport.rest.ScheduleClient;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

public final class PlatformTaskReporter implements TaskReporter {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> TERMINAL_STATUSES = Set.of(
            "success", "failed", "cancelled", "timeout", "offline");

    private final WorkerAuth auth;
    private final CollaborationTaskClient tasks;
    private final ScheduleClient schedules;
    // R5 缺陷修复（D-AI4-CANCEL）：后端 REST PATCH 的 status 枚举不含 cancelled
    // （ClientCollaborationTaskUpdate 仅 acknowledged/running/success/failed/offline），
    // 所以非 schedule 任务的 cancelled 优先走 REST feedback 接口（与 WS task.* 共用校验、
    // 允许 cancelled），接口不可用时回落协同 WS task.status(status=cancelled)。两条通道都
    // 不可用时抛异常进入 REPORT_UNKNOWN，由 connection.ready 后 flushUnknownReports 补传，绝不静默丢弃。
    private volatile CancelledStatusSender cancelledStatusSender;
    // Executing terminal identity for the REST feedback route; null keeps cancelled on the WS channel only.
    private volatile String feedbackClientId;
    private volatile String feedbackDeviceId;
    // S-7 双凭证验收：worker 通过协同 WS（tyac- 接入凭证）接收 schedule 任务时，执行回报
    // 必须走 WS task.* 事件而非 REST /client/schedules/runs/{id}/report——后者不在后端
    // tyac- 白名单（auth/utils.py PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES）内，tyac- 调用必 403。
    // 后端 _record_schedule_feedback 已支持 WS 回报（归属校验用 WS 连接 owner + 终态幂等丢弃），
    // SDK 侧 sendScheduleAck/Status/Result/Error 与后端事件格式一一对应。
    private volatile ScheduleStatusSender scheduleStatusSender;

    @FunctionalInterface
    public interface CancelledStatusSender {
        /** Sends task.status(status=cancelled) over the collaboration WS; must throw when undeliverable. */
        void send(String taskId, String cancelRequestId, Long expectedVersion) throws Exception;
    }

    @FunctionalInterface
    public interface ScheduleStatusSender {
        /**
         * Sends a schedule execution report over the collaboration WS.
         * Maps to backend _record_schedule_feedback: ack→running, status→按 status 字段,
         * result→success(result_payload), error→failed(error_message). Must throw when undeliverable.
         * durationMs: optional execution duration in milliseconds (timeout scenario).
         * cancelRequestId: SC-D6 optional cancel request id (cancelled terminal; backend
         * _record_schedule_task_feedback consumes it whitelist-style, invalid values ignored).
         */
        void send(String scheduleId, String runRecordId, String status, Object result, String error,
                  Long durationMs, String cancelRequestId) throws Exception;
    }

    public PlatformTaskReporter(String baseUrl, WorkerAuth auth, Duration timeout,
                                Map<String, String> credentialHeaders) {
        this(auth, new RestClient(baseUrl, auth::accessToken, timeout, credentialHeaders));
    }

    PlatformTaskReporter(WorkerAuth auth, RestClient rest) {
        this(auth, new CollaborationTaskClient(rest), new ScheduleClient(rest));
    }

    PlatformTaskReporter(WorkerAuth auth, CollaborationTaskClient tasks, ScheduleClient schedules) {
        this.auth = auth;
        this.tasks = tasks;
        this.schedules = schedules;
    }

    /** Wires the collaboration-WS sender for cancelled terminal confirmation (D-AI4-CANCEL). */
    public PlatformTaskReporter cancelledStatusSender(CancelledStatusSender sender) {
        this.cancelledStatusSender = sender;
        return this;
    }

    /** Wires the executing terminal so cancelled terminal confirmation can take the REST feedback route. */
    public PlatformTaskReporter cancelledFeedbackIdentity(String clientId, String deviceId) {
        this.feedbackClientId = clientId;
        this.feedbackDeviceId = deviceId;
        return this;
    }

    /** Wires the collaboration-WS sender for schedule execution reports (S-7 dual-credential). */
    public PlatformTaskReporter scheduleStatusSender(ScheduleStatusSender sender) {
        this.scheduleStatusSender = sender;
        return this;
    }

    @Override
    public void acknowledged(CollaborationPlugin.TaskDispatch task) throws Exception {
        if (isSchedule(task)) {
            // 定时任务无 acknowledged 生命周期，沿用 running 语义。
            ObjectNode report = MAPPER.createObjectNode().put("status", "running");
            reportSchedule(task, "running", null, null, report);
            return;
        }
        reportTask(task, "acknowledged", null, null, null);
    }

    @Override
    public void running(CollaborationPlugin.TaskDispatch task, JsonNode progress) throws Exception {
        if (isSchedule(task)) {
            ObjectNode report = MAPPER.createObjectNode().put("status", "running");
            reportSchedule(task, "running", null, null, report);
            return;
        }
        // R5 缺陷修复（D-STATE）：带 progress 的 running 回报是运行中进度更新，
        // 平台不允许 running → running 流转（409），改为仅更新 status_payload（不带 status）。
        // 不带 progress 的 running 是 acknowledged → running 的状态流转，保留 status=running。
        if (progress != null && !progress.isNull()) {
            reportTask(task, "progress", null, progress, null);
        } else {
            reportTask(task, "running", null, null, null);
        }
    }

    @Override
    public void success(CollaborationPlugin.TaskDispatch task, Object result) throws Exception {
        ObjectNode payload = objectPayload(MAPPER.valueToTree(result), "result");
        if (isSchedule(task)) {
            ObjectNode report = MAPPER.createObjectNode().put("status", "success");
            report.set("result_payload", payload);
            reportSchedule(task, "success", payload, null, report);
            return;
        }
        reportTask(task, "success", payload, null, null);
    }

    @Override
    public void failure(CollaborationPlugin.TaskDispatch task, String error) throws Exception {
        String message = error == null || error.isBlank() ? "Task execution failed" : error;
        if (isSchedule(task)) {
            ObjectNode report = MAPPER.createObjectNode()
                    .put("status", "failed")
                    .put("error_message", message);
            reportSchedule(task, "failed", null, message, report);
            return;
        }
        reportTask(task, "failed", null, null, message);
    }

    @Override
    public void cancelled(CollaborationPlugin.TaskDispatch task, String cancelRequestId) throws Exception {
        if (isSchedule(task)) {
            ObjectNode report = MAPPER.createObjectNode().put("status", "cancelled");
            report.putObject("status_payload").put("cancel_request_id", cancelRequestId);
            reportSchedule(task, "cancelled", null, null, report);
            return;
        }
        // D-AI4-CANCEL：REST PATCH 不接受 cancelled（422），取消确认走 REST feedback，回落协同 WS task.status。
        // 先按平台快照幂等短路（已 cancelled 且 request_id 一致则不重复发送）；
        // REST 接口不可用时回落 WS 发送器，两者都不可用时抛异常 → TaskExecutor 记 REPORT_UNKNOWN，
        // connection.ready 后 flushUnknownReports 补传。
        String taskId = requireTaskId(task);
        auth.executeWithRetry(() -> {
            JsonNode snapshot;
            for (int attempt = 0; ; attempt++) {
                snapshot = tasks.get(taskId);
                if (matchesTerminal(snapshot, "cancelled", null, null, cancelRequestId)) {
                    return null;
                }
                requireMutable(snapshot, taskId, "cancelled");
                if (feedbackClientId == null) {
                    break;
                }
                try {
                    if (reportCancelledOverRest(taskId, cancelRequestId, version(snapshot))) {
                        return null;
                    }
                    break;
                } catch (RestClient.RestException exception) {
                    // 409: the snapshot moved underneath the report; reread once before giving up.
                    if (exception.getStatusCode() != 409 || attempt == 1) {
                        throw exception;
                    }
                }
            }
            CancelledStatusSender sender = cancelledStatusSender;
            if (sender == null) {
                throw new IllegalStateException(
                        "Cancelled confirmation requires the collaboration WS task.status channel; "
                                + "no sender wired (REST PATCH rejects status=cancelled)");
            }
            sender.send(taskId, cancelRequestId, version(snapshot));
            return null;
        });
    }

    /**
     * Reports status=cancelled through the REST feedback endpoint.
     *
     * @return true when the platform snapshot reads cancelled afterwards. False when the endpoint
     *     is unavailable or answered without transitioning the task, leaving the WS channel to the caller.
     */
    private boolean reportCancelledOverRest(String taskId, String cancelRequestId, Long expectedVersion)
            throws Exception {
        ObjectNode statusPayload = MAPPER.createObjectNode();
        if (cancelRequestId != null && !cancelRequestId.isBlank()) {
            statusPayload.put("cancel_request_id", cancelRequestId);
        }
        ObjectNode fields = MAPPER.createObjectNode()
                .put("status", "cancelled")
                .put("client_id", feedbackClientId)
                .put("device_id", feedbackDeviceId);
        fields.set("status_payload", statusPayload);
        if (expectedVersion != null) {
            fields.put("expected_version", expectedVersion);
        }
        try {
            tasks.feedback(taskId, "status", fields);
        } catch (RestClient.RestException exception) {
            // 401 is an expired session token, not an unavailable endpoint: let executeWithRetry
            // re-exchange it through the persistent token and rerun the report.
            if (exception.getStatusCode() != 409 && exception.getStatusCode() != 401) {
                return false;
            }
            throw exception;
        } catch (IOException exception) {
            // Transport failure on the REST route; the collaboration WS may still be up.
            return false;
        }
        // The endpoint answers accepted even when it dropped the report (other owner or target terminal).
        return "cancelled".equals(tasks.get(taskId).path("status").asText(""));
    }

    @Override
    public void timeout(CollaborationPlugin.TaskDispatch task, String error, long durationMs) throws Exception {
        // S-10: schedule-only terminal status. Mirrors the backend server-route timeout report
        // (services/schedule/executor.py: status=timeout + error_message + duration_ms). The local
        // interrupt already happened in the handler; this report is the authoritative terminal.
        String message = error == null || error.isBlank()
                ? "Task execution timed out" : error;
        ObjectNode report = MAPPER.createObjectNode()
                .put("status", "timeout")
                .put("error_message", message);
        if (durationMs > 0) {
            report.put("duration_ms", durationMs);
        }
        reportSchedule(task, "timeout", null, message, report);
    }

    private void reportTask(CollaborationPlugin.TaskDispatch task, String status, ObjectNode result,
                            JsonNode progress, String detail) throws Exception {
        String taskId = requireTaskId(task);
        auth.executeWithRetry(() -> {
            for (int attempt = 0; attempt < 2; attempt++) {
                JsonNode snapshot = tasks.get(taskId);
                if (matchesTerminal(snapshot, status, result, progress, detail)) {
                    return null;
                }
                requireMutable(snapshot, taskId, status);
                try {
                    return switch (status) {
                        case "acknowledged" -> tasks.acknowledged(taskId, version(snapshot));
                        case "running" -> tasks.running(taskId, null, version(snapshot));
                        case "progress" -> tasks.progress(taskId, progress, version(snapshot));
                        case "success" -> tasks.success(taskId, result, version(snapshot));
                        case "failed" -> tasks.failure(taskId, detail, version(snapshot));
                        default -> throw new IllegalArgumentException("Unsupported task report status " + status);
                    };
                } catch (RestClient.RestException exception) {
                    if (exception.getStatusCode() != 409 || attempt == 1) {
                        throw exception;
                    }
                }
            }
            return null;
        });
    }

    private void reportSchedule(CollaborationPlugin.TaskDispatch task, String status, ObjectNode result,
                                String error, ObjectNode report) throws Exception {
        String runRecordId = requireRunRecordId(task);
        // S-7 双凭证验收：worker 经协同 WS（tyac- 接入）接收 schedule 任务时，回报走 WS task.*
        // 事件（后端 _record_schedule_feedback 归属校验用 WS 连接 owner + 终态幂等丢弃）。
        // tyac- 凭证调 REST /client/schedules/runs/{id}/report 必被白名单 403，故 WS 优先。
        // 未接线 WS 发送器（非 worker/非 WS 接入场景）时回退 REST，保持向后兼容。
        ScheduleStatusSender wsSender = scheduleStatusSender;
        if (wsSender != null) {
            String scheduleId = task.scheduleId == null ? "" : task.scheduleId;
            Long durationMs = report.hasNonNull("duration_ms") ? report.get("duration_ms").asLong() : null;
            // SC-D6: cancelled 终态从 status_payload 提取 cancel_request_id 透传 WS 封套
            // （后端 _record_schedule_task_feedback 白名单消费，非法值静默忽略）。
            String cancelRequestId = "cancelled".equals(status) ? cancelRequestId(report) : null;
            auth.executeWithRetry(() -> {
                wsSender.send(scheduleId, runRecordId, status, result, error, durationMs, cancelRequestId);
                return null;
            });
            return;
        }
        auth.executeWithRetry(() -> {
            JsonNode snapshot = schedules.getRun(runRecordId);
            if (matchesTerminal(snapshot, status, result, null,
                    "cancelled".equals(status) ? cancelRequestId(report) : error)) {
                return null;
            }
            requireMutable(snapshot, runRecordId, status);
            return schedules.report(runRecordId, report);
        });
    }

    private static boolean matchesTerminal(JsonNode snapshot, String targetStatus, JsonNode result,
                                           JsonNode progress, String detail) {
        if (snapshot == null || !TERMINAL_STATUSES.contains(snapshot.path("status").asText())) {
            return false;
        }
        if (!targetStatus.equals(snapshot.path("status").asText())) {
            return false;
        }
        return switch (targetStatus) {
            case "success" -> snapshot.path("result_payload").equals(result);
            case "failed" -> snapshot.path("error_message").asText("").equals(detail);
            case "cancelled" -> {
                String expected = detail == null ? "" : detail;
                String actual = snapshot.path("cancel_request_id").asText("");
                if (actual.isEmpty()) {
                    actual = snapshot.path("status_payload").path("cancel_request_id").asText("");
                }
                // SC-D6: cancel_request_id 可能缺省（旧封套/未带），空对空视为一致。
                yield expected.equals(actual);
            }
            default -> true;
        };
    }

    private static void requireMutable(JsonNode snapshot, String id, String targetStatus)
            throws ReportConflictException {
        if (snapshot != null && TERMINAL_STATUSES.contains(snapshot.path("status").asText())) {
            throw new ReportConflictException(id, snapshot.path("status").asText(), targetStatus);
        }
    }

    private static Long version(JsonNode snapshot) {
        return snapshot != null && snapshot.hasNonNull("version") ? snapshot.required("version").asLong() : null;
    }

    private static String cancelRequestId(ObjectNode report) {
        String value = report.path("status_payload").path("cancel_request_id").asText("");
        return value.isBlank() ? null : value;
    }

    private static boolean isSchedule(CollaborationPlugin.TaskDispatch task) {
        return "schedule".equals(task.taskType);
    }

    private static String requireTaskId(CollaborationPlugin.TaskDispatch task) {
        if (task.taskId == null || task.taskId.isBlank()) {
            throw new IllegalArgumentException("Platform reporting requires a collaboration taskId");
        }
        return task.taskId;
    }

    private static String requireRunRecordId(CollaborationPlugin.TaskDispatch task) {
        if (task.runRecordId == null || task.runRecordId.isBlank()) {
            throw new IllegalArgumentException("Platform reporting requires a schedule runRecordId");
        }
        return task.runRecordId;
    }

    private static ObjectNode objectPayload(JsonNode value, String field) {
        if (value != null && value.isObject()) {
            return (ObjectNode) value;
        }
        return MAPPER.createObjectNode().set(field, value == null ? MAPPER.nullNode() : value);
    }

    public static final class ReportConflictException extends Exception {
        private ReportConflictException(String id, String platformStatus, String targetStatus) {
            super("Platform task " + id + " is already " + platformStatus + "; cannot report " + targetStatus);
        }
    }
}
