package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.collaboration.CollaborationPlugin;

public interface WorkerHook {
    default void onReady(DigitalWorker worker) {
    }

    default void onTaskStart(CollaborationPlugin.TaskDispatch task) {
    }

    /**
     * Local observation only (decision D4): the task's agent session froze in WAITING
     * (tool_suspend) and awaits external tool results. The task stays RUNNING and no
     * platform progress is reported; the platform resume notification is the wake-up
     * source. Any worker-side backfill must go through the platform clients
     * (SuspendedToolCallClient / ExternalToolResultClient) to keep the platform audit.
     */
    default void onTaskWaiting(String taskId, java.util.List<String> waitingCallIds) {
    }

    default void onTaskFinish(CollaborationPlugin.TaskDispatch task, TaskExecutionState state) {
    }

    /**
     * PN-A (D2=B): observation of every notification.v1 delivery, with the platform payload
     * verbatim (notification_id/delivery_id/sender_principal_id/sender_kind/sender_display_name/
     * intent/payload/title/content/... — see backend notifications.build_notification_delivery_payload).
     * The delivery is acknowledged by the plugin before hooks run; hook failures never affect
     * the ack or other hooks. intent=task_result deliveries additionally drive a read-only
     * terminal reconciliation (see TaskResultReconciler); this hook stays observation-only.
     */
    default void onNotification(com.fasterxml.jackson.databind.JsonNode delivery) {
    }

    default void onError(String stage, Throwable error) {
    }

    default void onStop() {
    }
}
