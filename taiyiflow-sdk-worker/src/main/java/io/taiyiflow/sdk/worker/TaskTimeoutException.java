package io.taiyiflow.sdk.worker;

/**
 * S-10: a schedule task exceeded its client-side {@code timeout_seconds} budget. The handler
 * interrupts the local session and throws this so {@link TaskExecutor} reports the platform
 * run as {@code status=timeout} (mirroring the backend server-route timeout in
 * {@code services/schedule/executor.py}), never as a generic failure. The local interrupt does
 * NOT cancel the platform run — the terminal status is decided by this report, consistent with
 * the "stop() must not cancel the platform task" fix.
 */
final class TaskTimeoutException extends Exception {
    private final long timeoutSeconds;
    private final long durationMs;

    TaskTimeoutException(long timeoutSeconds, long durationMs) {
        super("Task execution timed out after " + timeoutSeconds + "s", null, false, false);
        this.timeoutSeconds = timeoutSeconds;
        this.durationMs = durationMs;
    }

    long getTimeoutSeconds() {
        return timeoutSeconds;
    }

    long getDurationMs() {
        return durationMs;
    }
}