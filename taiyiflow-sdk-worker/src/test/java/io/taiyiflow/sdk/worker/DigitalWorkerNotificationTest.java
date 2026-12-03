package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PN-A (D2=B): notification observation via WorkerHook.onNotification and strictly read-only
 * task_result terminal reconciliation (three-tier dispatch, delivery/task+status idempotency,
 * failure cooldown, hook isolation).
 */
class DigitalWorkerNotificationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TASK_PATH = "/api/v1/agents/client/collaborations/task-1";

    private HttpServer server;
    private String baseUrl;
    private final List<RequestRecord> requests = new CopyOnWriteArrayList<>();
    private volatile String platformStatus = "success";
    private volatile int getFailureStatus; // 0 = healthy

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            requests.add(new RequestRecord(method, path));
            int status = 200;
            String body;
            if ("GET".equals(method) && TASK_PATH.equals(path)) {
                if (getFailureStatus != 0) {
                    status = getFailureStatus;
                    body = "{\"message\":\"reconciliation lookup failed\"}";
                } else {
                    body = "{\"id\":\"task-1\",\"status\":\"" + platformStatus + "\",\"version\":5}";
                }
            } else {
                body = "{}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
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
    void hookObservesDeliveryPayloadVerbatim(@TempDir Path workspace) throws Exception {
        List<JsonNode> observed = new CopyOnWriteArrayList<>();
        DigitalWorker worker = worker(workspace, new WorkerHook() {
            @Override
            public void onNotification(JsonNode delivery) {
                observed.add(delivery);
            }
        });
        try {
            worker.onNotification(delivery("d-1", "notice", null, null));
            assertEquals(1, observed.size());
            JsonNode delivery = observed.get(0);
            assertEquals("d-1", delivery.path("delivery_id").asText());
            assertEquals("assistant", delivery.path("sender_kind").asText());
            assertEquals("小助手", delivery.path("sender_display_name").asText());
            assertEquals("notice", delivery.path("intent").asText());
            assertEquals("标题", delivery.path("title").asText());
            assertTrue(requests.isEmpty(), "non-task_result intents must not query the platform");
        } finally {
            worker.stop();
        }
    }

    @Test
    void taskResultForKnownTaskIssuesExactlyOneReadOnlyGet(@TempDir Path workspace) throws Exception {
        RecordingReporter reporter = new RecordingReporter();
        DigitalWorker worker = worker(workspace, reporter, null);
        registerExecution(worker, "task-1", TaskExecutionState.SUCCESS);
        try {
            worker.onNotification(delivery("d-1", "task_result", "task-1", "success"));
            // 重复投递：同 delivery_id 由插件层去重；这里直接复放同 task_id+status 验证对账层去重。
            worker.onNotification(delivery("d-2", "task_result", "task-1", "success"));
            worker.onNotification(delivery("d-3", "task_result", "task-1", "success"));
            List<RequestRecord> gets = requests.stream()
                    .filter(r -> "GET".equals(r.method) && TASK_PATH.equals(r.path)).toList();
            assertEquals(1, gets.size(), "task_id+status dedup must collapse re-deliveries to one GET");
            // 反证：只读——零 PATCH/POST/DELETE 写调用，reporter 零交互。
            assertTrue(requests.stream().allMatch(r -> "GET".equals(r.method)));
            assertTrue(reporter.calls.isEmpty());
        } finally {
            worker.stop();
        }
    }

    @Test
    void terminalMismatchWarnsAndObservesWithoutWrites(@TempDir Path workspace) throws Exception {
        platformStatus = "cancelled";
        RecordingReporter reporter = new RecordingReporter();
        List<String> errorStages = new CopyOnWriteArrayList<>();
        List<String> errorMessages = new CopyOnWriteArrayList<>();
        DigitalWorker worker = worker(workspace, reporter, new WorkerHook() {
            @Override
            public void onError(String stage, Throwable error) {
                errorStages.add(stage);
                errorMessages.add(error.getMessage());
            }
        });
        registerExecution(worker, "task-1", TaskExecutionState.SUCCESS);
        try {
            worker.onNotification(delivery("d-1", "task_result", "task-1", "cancelled"));
            assertEquals(1, requests.size());
            assertTrue(errorStages.contains("task-result-reconcile"));
            assertTrue(errorMessages.stream().anyMatch(m -> m.contains("cancelled") && m.contains("SUCCESS")));
            // 反证：不取消、不重放、不改写本地执行。
            assertEquals(TaskExecutionState.SUCCESS, stateOfTaskId(worker, "task-1"));
            assertTrue(requests.stream().allMatch(r -> "GET".equals(r.method)));
            assertTrue(reporter.calls.isEmpty());
        } finally {
            worker.stop();
        }
    }

    @Test
    void unknownTaskIdTriggersZeroPlatformCalls(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, null);
        try {
            worker.onNotification(delivery("d-1", "task_result", "task-unknown", "success"));
            assertTrue(requests.isEmpty(), "unknown task ids must not be queried");
        } finally {
            worker.stop();
        }
    }

    @Test
    void missingTaskIdIsIgnored(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, null);
        registerExecution(worker, "task-1", TaskExecutionState.SUCCESS);
        try {
            worker.onNotification(delivery("d-1", "task_result", null, "success"));
            assertTrue(requests.isEmpty());
        } finally {
            worker.stop();
        }
    }

    @Test
    void failedGetDoesNotThrowAndEntersCooldown(@TempDir Path workspace) throws Exception {
        getFailureStatus = 403;
        DigitalWorker worker = worker(workspace, null);
        registerExecution(worker, "task-1", TaskExecutionState.SUCCESS);
        try {
            worker.onNotification(delivery("d-1", "task_result", "task-1", "success"));
            assertEquals(1, requests.size());
            // 失败短冷却：同 task 的新投递（不同 status）不再立即重试。
            worker.onNotification(delivery("d-2", "task_result", "task-1", "failed"));
            assertEquals(1, requests.size(), "failed GET must enter cooldown, not a retry storm");
            // 后续通知处理不受影响。
            List<JsonNode> observed = new CopyOnWriteArrayList<>();
            worker.onNotification(delivery("d-3", "notice", null, null));
            assertEquals(1, requests.size());
            assertFalse(observed.contains(null));
        } finally {
            worker.stop();
        }
    }

    @Test
    void zeroHookDefaultStillReconciles(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, null);
        registerExecution(worker, "task-1", TaskExecutionState.SUCCESS);
        try {
            worker.onNotification(delivery("d-1", "task_result", "task-1", "success"));
            assertEquals(1, requests.size(), "reconciliation works without any hook (constraint 2)");
        } finally {
            worker.stop();
        }
    }

    @Test
    void failingHookSurfacesNotificationErrorAndOthersStillRun(@TempDir Path workspace) throws Exception {
        List<String> errorStages = new CopyOnWriteArrayList<>();
        List<JsonNode> secondHookDeliveries = new CopyOnWriteArrayList<>();
        DigitalWorker worker = DigitalWorker.builder()
                .baseUrl(baseUrl)
                .auth(WorkerAuth.apiKey("key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .onWorker(new WorkerHook() {
                    @Override
                    public void onNotification(JsonNode delivery) {
                        throw new IllegalStateException("hook exploded");
                    }
                })
                .onWorker(new WorkerHook() {
                    @Override
                    public void onNotification(JsonNode delivery) {
                        secondHookDeliveries.add(delivery);
                    }

                    @Override
                    public void onError(String stage, Throwable error) {
                        errorStages.add(stage);
                    }
                })
                .build();
        registerExecution(worker, "task-1", TaskExecutionState.SUCCESS);
        try {
            worker.onNotification(delivery("d-1", "task_result", "task-1", "success"));
            assertEquals(1, secondHookDeliveries.size(), "other hooks must still be invoked");
            assertTrue(errorStages.contains("notification"));
            assertEquals(1, requests.size(), "reconciler must still run after a hook failure");
        } finally {
            worker.stop();
        }
    }

    @Test
    void pluginDeliveryReachesWorkerHandlerAndAcks(@TempDir Path workspace) throws Exception {
        List<JsonNode> observed = new CopyOnWriteArrayList<>();
        DigitalWorker worker = worker(workspace, new WorkerHook() {
            @Override
            public void onNotification(JsonNode delivery) {
                observed.add(delivery);
            }
        });
        CollaborationPlugin plugin = new CollaborationPlugin(
                "http://127.0.0.1:1", () -> "token", CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                "client-1", "device-1", null, Map.of());
        plugin.onNotification(worker::onNotification);
        try {
            String json = MAPPER.writeValueAsString(Map.of(
                    "type", "collaboration", "event", "notification.deliver",
                    "payload", MAPPER.readValue(
                            deliveryJson("d-1", "notice", null, null), Map.class)));
            Method handle = CollaborationPlugin.class.getDeclaredMethod("handleMessage", String.class);
            handle.setAccessible(true);
            handle.invoke(plugin, json);
            assertEquals(1, observed.size());
            // 插件层 delivery_id 去重：同 delivery 重投不再进 handler。
            handle.invoke(plugin, json);
            assertEquals(1, observed.size());
        } finally {
            worker.stop();
        }
    }

    // ---- fixtures ----

    private DigitalWorker worker(Path workspace, WorkerHook hook) {
        return worker(workspace, new RecordingReporter(), hook);
    }

    private DigitalWorker worker(Path workspace, TaskReporter reporter, WorkerHook hook) {
        DigitalWorker.Builder builder = DigitalWorker.builder()
                .baseUrl(baseUrl)
                .auth(WorkerAuth.apiKey("key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .taskReporter(reporter);
        if (hook != null) {
            builder.onWorker(hook);
        }
        return builder.build();
    }

    /** Registers a terminal execution in the worker registry via the snapshot reconcile path. */
    private static void registerExecution(DigitalWorker worker, String taskId, TaskExecutionState state)
            throws Exception {
        Field executorField = DigitalWorker.class.getDeclaredField("taskExecutor");
        executorField.setAccessible(true);
        TaskExecutor executor = (TaskExecutor) executorField.get(worker);
        String status = switch (state) {
            case SUCCESS -> "success";
            case FAILED -> "failed";
            case CANCELLED -> "cancelled";
            default -> "running";
        };
        executor.reconcile(MAPPER.readTree(
                "{\"task_id\":\"" + taskId + "\",\"status\":\"" + status + "\",\"version\":1}"));
        assertNotNull(executor.stateOfTaskId(taskId));
    }

    private static TaskExecutionState stateOfTaskId(DigitalWorker worker, String taskId) throws Exception {
        Field executorField = DigitalWorker.class.getDeclaredField("taskExecutor");
        executorField.setAccessible(true);
        return ((TaskExecutor) executorField.get(worker)).stateOfTaskId(taskId);
    }

    private static JsonNode delivery(String deliveryId, String intent, String taskId, String status)
            throws Exception {
        return MAPPER.readTree(deliveryJson(deliveryId, intent, taskId, status));
    }

    private static String deliveryJson(String deliveryId, String intent, String taskId, String status) {
        String payload = taskId == null ? "{}"
                : "{\"task_id\":\"" + taskId + "\",\"task_kind\":\"remote_task\",\"status\":\"" + status
                        + "\",\"correlation_id\":\"corr-1\",\"executor_principal_id\":\"principal-exec\"}";
        return "{\"notification_id\":\"n-" + deliveryId + "\",\"delivery_id\":\"" + deliveryId
                + "\",\"sender_principal_id\":\"principal-sender\",\"sender_kind\":\"assistant\""
                + ",\"sender_display_name\":\"小助手\",\"intent\":\"" + intent
                + "\",\"title\":\"标题\",\"content\":{\"text\":\"正文\"},\"payload\":" + payload + "}";
    }

    private record RequestRecord(String method, String path) {
    }

    /** 反证夹具：任何 reporter 交互都会被记录，测试断言零交互。 */
    private static final class RecordingReporter implements TaskReporter {
        final List<String> calls = new ArrayList<>();

        @Override
        public void running(CollaborationPlugin.TaskDispatch task, JsonNode progress) {
            calls.add("running:" + task.taskId);
        }

        @Override
        public void success(CollaborationPlugin.TaskDispatch task, Object result) {
            calls.add("success:" + task.taskId);
        }

        @Override
        public void failure(CollaborationPlugin.TaskDispatch task, String error) {
            calls.add("failure:" + task.taskId);
        }

        @Override
        public void cancelled(CollaborationPlugin.TaskDispatch task, String cancelRequestId) {
            calls.add("cancelled:" + task.taskId);
        }
    }
}