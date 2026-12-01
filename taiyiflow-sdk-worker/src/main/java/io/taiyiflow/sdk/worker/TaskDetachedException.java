package io.taiyiflow.sdk.worker;

/**
 * Local-only shutdown detach (AGENTS.md constraint 8): the worker releases its execution slot
 * without cancelling or reporting the platform run. The task stays RUNNING server-side and a
 * restarted instance re-adopts it. Never reported as a terminal task status.
 */
final class TaskDetachedException extends RuntimeException {
    TaskDetachedException() {
        super("Task detached locally for worker shutdown; platform run untouched", null, false, false);
    }
}