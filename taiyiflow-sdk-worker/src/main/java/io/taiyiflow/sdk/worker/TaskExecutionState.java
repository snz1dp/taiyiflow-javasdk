package io.taiyiflow.sdk.worker;

public enum TaskExecutionState {
    QUEUED,
    RUNNING,
    PAUSED,
    SUCCESS,
    FAILED,
    CANCELLED,
    /** S-10: schedule task exceeded its client-side timeout budget; reported as status=timeout. */
    TIMEOUT,
    REPORT_UNKNOWN
}
