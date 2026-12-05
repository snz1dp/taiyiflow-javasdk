package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.transport.rest.CollaborationTaskClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * PN-A (D2=B): read-only terminal reconciliation driven by intent=task_result notification
 * deliveries (backend service.py _notify_terminal_task; payload task_id/task_kind/status/
 * correlation_id/source_session_id/executor_principal_id, dedup_key
 * collaboration-task:{id}:terminal).
 *
 * <p>Strictly read-only (AGENTS.md constraints 7/8): the only platform call is
 * {@code GET /api/v1/agents/client/collaborations/{task_id}} (tyac- whitelist covered,
 * owner-checked). A platform/local terminal mismatch is surfaced as a warning + observer
 * callback — never a cancel, replay or local-state rewrite. Unknown task ids trigger no
 * platform call at all.
 *
 * <p>Idempotency: the plugin already dedups by delivery_id; this layer additionally dedups
 * by task_id+status so notification.recent re-deliveries don't repeat the GET. Failed GETs
 * enter a short per-task cooldown instead of a retry storm; the notification ack is never
 * affected (the plugin acks before handlers run).
 */
final class TaskResultReconciler {
    private static final Logger log = LoggerFactory.getLogger(TaskResultReconciler.class);
    private static final int DEDUP_CAPACITY = 1000;
    private static final long FAILURE_COOLDOWN_MILLIS = 60_000;

    /** Read-only platform lookup; wired to CollaborationTaskClient.get in production. */
    @FunctionalInterface
    interface TaskLookup {
        JsonNode get(String taskId) throws Exception;
    }

    /** Local registry probe: null when the task id is unknown to this worker. */
    @FunctionalInterface
    interface LocalStateLookup {
        TaskExecutionState stateOf(String taskId);
    }

    /**
     * Observation of a platform/local terminal mismatch. The platform status is authoritative;
     * the callback must not mutate execution or issue writes.
     */
    @FunctionalInterface
    interface MismatchObserver {
        void onMismatch(String taskId, String platformStatus, TaskExecutionState localState);
    }

    private final TaskLookup lookup;
    private final LocalStateLookup localStates;
    private final MismatchObserver mismatchObserver;
    // PN-D tier b: todos this worker dispatched as the source side; null keeps tier b inert.
    private final TodoDispatchRegistry dispatchRegistry;
    private final Set<String> reconciled = Collections.newSetFromMap(
            Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > DEDUP_CAPACITY;
                }
            }));
    private final Map<String, Long> failedAtMillis = new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > DEDUP_CAPACITY;
        }
    };

    TaskResultReconciler(RestClient rest, LocalStateLookup localStates, MismatchObserver mismatchObserver) {
        this(new CollaborationTaskClient(rest)::get, localStates, mismatchObserver, null);
    }

    TaskResultReconciler(TaskLookup lookup, LocalStateLookup localStates, MismatchObserver mismatchObserver) {
        this(lookup, localStates, mismatchObserver, null);
    }

    TaskResultReconciler(TaskLookup lookup, LocalStateLookup localStates, MismatchObserver mismatchObserver,
                         TodoDispatchRegistry dispatchRegistry) {
        this.lookup = lookup;
        this.localStates = localStates;
        this.mismatchObserver = mismatchObserver;
        this.dispatchRegistry = dispatchRegistry;
    }

    /** Entry point from the notification handler; never throws. */
    void onDelivery(JsonNode delivery) {
        try {
            reconcile(delivery);
        } catch (RuntimeException exception) {
            // Defensive: reconciliation must never break notification processing.
            log.warn("task_result reconciliation failed unexpectedly", exception);
        }
    }

    private void reconcile(JsonNode delivery) {
        if (!"task_result".equals(delivery.path("intent").asText(""))) {
            return;
        }
        JsonNode payload = delivery.path("payload");
        String taskId = payload.path("task_id").asText("");
        if (taskId.isBlank()) {
            log.debug("task_result delivery without task_id; ignoring");
            return;
        }
        String notifiedStatus = payload.path("status").asText("");
        String dedupKey = taskId + ":" + notifiedStatus;
        synchronized (reconciled) {
            if (!reconciled.add(dedupKey)) {
                return;
            }
        }
        TaskExecutionState localState = localStates.stateOf(taskId);
        if (localState == null) {
            // 档 b（PN-D）：本 worker 作为来源方派发的 todo——只更新本地终态缓存，
            // 通知 payload 即平台终态权威（service.py _notify_terminal_task），零平台调用。
            if (dispatchRegistry != null && dispatchRegistry.recordTerminal(taskId, notifiedStatus)) {
                return;
            }
            // 档 c：未知 taskId（非本 worker 执行/派发）——只落 debug，不发起任何平台调用。
            log.debug("task_result for unknown task {}; no reconciliation query", taskId);
            return;
        }
        synchronized (failedAtMillis) {
            Long failedAt = failedAtMillis.get(taskId);
            if (failedAt != null && System.currentTimeMillis() - failedAt < FAILURE_COOLDOWN_MILLIS) {
                // 短冷却：失败后不重试风暴；冷却结束后的新投递可再次对账。
                reconciled.remove(dedupKey);
                return;
            }
        }
        JsonNode platformTask;
        try {
            platformTask = lookup.get(taskId);
        } catch (Exception exception) {
            synchronized (failedAtMillis) {
                failedAtMillis.put(taskId, System.currentTimeMillis());
            }
            reconciled.remove(dedupKey);
            log.warn("task_result reconciliation GET failed for task {}: {}", taskId, exception.getMessage());
            return;
        }
        synchronized (failedAtMillis) {
            failedAtMillis.remove(taskId);
        }
        String platformStatus = platformTask.path("status").asText("");
        TaskExecutionState platformState = mapPlatformStatus(platformStatus);
        if (platformState == null) {
            log.debug("task_result for task {} carries non-terminal platform status {}; no mismatch",
                    taskId, platformStatus);
            return;
        }
        if (platformState != localState) {
            // 档 a：平台终态与本地不一致——只告警 + 观察，不取消、不重放、不改写本地执行（约束 8）。
            log.warn("task_result terminal mismatch for task {}: platform={}, local={} (read-only, no action)",
                    taskId, platformStatus, localState);
            try {
                mismatchObserver.onMismatch(taskId, platformStatus, localState);
            } catch (RuntimeException exception) {
                log.warn("task_result mismatch observer failed for task {}", taskId, exception);
            }
        } else {
            log.debug("task_result terminal confirmed for task {}: {}", taskId, platformStatus);
        }
    }

    /** Same platform-status mapping as TaskExecutor.reconcile (snapshot channel). */
    private static TaskExecutionState mapPlatformStatus(String status) {
        return switch (status) {
            case "success" -> TaskExecutionState.SUCCESS;
            case "failed", "offline", "timeout", "expired" -> TaskExecutionState.FAILED;
            case "cancelled" -> TaskExecutionState.CANCELLED;
            default -> null;
        };
    }

    /** Consumer adapter for the DigitalWorker notification assembly. */
    Consumer<JsonNode> asConsumer() {
        return this::onDelivery;
    }
}