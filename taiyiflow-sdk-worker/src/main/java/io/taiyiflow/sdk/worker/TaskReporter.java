package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;

public interface TaskReporter {
    void running(CollaborationPlugin.TaskDispatch task, JsonNode progress) throws Exception;

    void success(CollaborationPlugin.TaskDispatch task, Object result) throws Exception;

    void failure(CollaborationPlugin.TaskDispatch task, String error) throws Exception;

    /** Defaults to unsupported; DigitalWorker uses PlatformTaskReporter unless a custom reporter overrides this method. */
    default void cancelled(CollaborationPlugin.TaskDispatch task, String cancelRequestId) throws Exception {
        throw new UnsupportedOperationException("Task cancellation reporting is not supported");
    }
}
