package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;

public interface TaskReporter {
    /**
     * R5 缺陷修复（D-STATE）：平台状态机 dispatched → acknowledged → running → success。
     * worker 收到派发后须先回报 acknowledged，再回报 running；默认实现回退到 running 以兼容自定义 reporter。
     */
    default void acknowledged(CollaborationPlugin.TaskDispatch task) throws Exception {
        running(task, null);
    }

    void running(CollaborationPlugin.TaskDispatch task, JsonNode progress) throws Exception;

    void success(CollaborationPlugin.TaskDispatch task, Object result) throws Exception;

    void failure(CollaborationPlugin.TaskDispatch task, String error) throws Exception;

    /** Defaults to unsupported; DigitalWorker uses PlatformTaskReporter unless a custom reporter overrides this method. */
    default void cancelled(CollaborationPlugin.TaskDispatch task, String cancelRequestId) throws Exception {
        throw new UnsupportedOperationException("Task cancellation reporting is not supported");
    }

    /**
     * S-10: reports a schedule task that exceeded its client-side timeout budget as
     * {@code status=timeout} (backend {@code ClientScheduleRunStatus.timeout}). Defaults to
     * unsupported; PlatformTaskReporter implements it for schedule tasks. Non-schedule tasks
     * never reach this path (the timeout budget is schedule-only).
     */
    default void timeout(CollaborationPlugin.TaskDispatch task, String error, long durationMs) throws Exception {
        throw new UnsupportedOperationException("Task timeout reporting is not supported");
    }
}
