package io.taiyiflow.sdk.hooks;

import io.taiyiflow.sdk.transport.envelope.StreamEvent;
import io.taiyiflow.sdk.transport.envelope.ToolCallStatus;

/**
 * Hook for observing stream events.
 * Implement this to receive real-time message chunks and events from the agent.
 */
public interface StreamHook {

    /**
     * Called when a new chunk of the response message is received.
     *
     * @param sessionId the session identifier
     * @param chunk the message chunk (delta text)
     */
    default void onChunk(String sessionId, String chunk) {
    }

    /**
     * Called for any stream event (message, heartbeat, custom, etc.).
     *
     * @param sessionId the session identifier
     * @param event the stream event
     */
    default void onEvent(String sessionId, StreamEvent event) {
    }

    /**
     * Called when a tool call record status change is observed
     * ({@code tool_call_status} stream event), including explicit suspension
     * ({@link ToolCallStatus#isSuspended()}) and approval tally updates.
     * Observation only: submitting results or decisions must go through the platform clients.
     *
     * @param sessionId the session identifier
     * @param status the tool call status snapshot (public suspend metadata, no credentials)
     */
    default void onToolCallStatus(String sessionId, ToolCallStatus status) {
    }

    /**
     * Called when an error occurs during streaming.
     *
     * @param sessionId the session identifier
     * @param error the error that occurred
     */
    default void onError(String sessionId, Throwable error) {
    }

    /**
     * Called when the stream is closed (either normally or abnormally).
     *
     * @param sessionId the session identifier
     * @param reason the close reason, if available
     */
    default void onClose(String sessionId, String reason) {
    }
}