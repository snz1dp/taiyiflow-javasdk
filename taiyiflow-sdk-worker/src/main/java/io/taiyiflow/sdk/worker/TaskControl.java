package io.taiyiflow.sdk.worker;

interface TaskControl {
    void pause() throws Exception;

    void resume() throws Exception;

    void cancel() throws Exception;

    /**
     * Local-only detach for worker shutdown/restart: stop occupying the local execution slot
     * without cancelling the platform run. The platform task stays RUNNING and a restarted
     * instance re-adopts it (frozen runs via waiting-task reconciliation, active runs via
     * attach/resume). Default falls back to cancel for controls without detach support.
     */
    default void detach() throws Exception {
        cancel();
    }

    void invalidate();
}
