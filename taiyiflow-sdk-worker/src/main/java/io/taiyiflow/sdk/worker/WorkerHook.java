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

    default void onError(String stage, Throwable error) {
    }

    default void onStop() {
    }
}
