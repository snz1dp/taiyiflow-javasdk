package io.taiyiflow.sdk.core.state;

/**
 * Session execution state machine.
 */
public enum SessionState {
    /** Session created but not started */
    IDLE,
    /** Connecting to backend */
    CONNECTING,
    /** Streaming response */
    STREAMING,
    /** Executing tool calls */
    TOOL_CALLING,
    /** Pause requested but not yet frozen */
    PAUSING,
    /** Execution paused at a server-side checkpoint */
    PAUSED,
    /**
     * Execution frozen at a tool-suspend checkpoint: waiting for external tool results.
     * Unlike {@link #PAUSED} the wake-up source is the platform (checkpoint becomes ready and
     * a resume notification arrives), unfinished tool calls are NOT cancelled, and late tool
     * results remain reportable.
     */
    WAITING,
    /** Resume stream is being established */
    RESUMING,
    /** Session cancelled on the server */
    CANCELLED,
    /** Connection lost while execution may continue */
    DISCONNECTED,
    /** Confirmed execution loss is being recovered with a new run */
    RESTARTING,
    /** Session completed successfully */
    DONE,
    /** Session was interrupted */
    INTERRUPTED,
    /** Session failed with error */
    ERROR;

    /**
     * Durable server-side freeze shared by PAUSED (user resume required) and WAITING
     * (external tool results pending): await() returns, stream close/error handlers exit
     * early, and the session still occupies an execution slot.
     */
    public boolean isFrozen() {
        return this == PAUSED || this == WAITING;
    }
}
