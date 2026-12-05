package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.collaboration.CollaborationPlugin;

/**
 * Worker SPI for executing a dispatched task. The returned object is reported to the
 * platform as the task's {@code result_payload} and may be forwarded verbatim to the
 * requester (e.g. via task_result notifications), so it must contain only user-visible
 * business output.
 *
 * <p><b>Do not leak model reasoning:</b> if the implementation accumulates raw streaming
 * chunks ({@code data.chunk}) to build its result, it must strip {@code <think>...</think>}
 * reasoning blocks before returning — the SDK does not sanitize custom handler results.
 * The built-in {@link AgentSessionTaskHandler} already does this; custom handlers are
 * responsible for their own output. Raw chunks remain available for local observation
 * via {@code StreamHook.onChunk} and must not be reported as task results.
 */
@FunctionalInterface
public interface WorkerTaskHandler {
    /**
     * Executes the task and returns the user-visible result payload. Never include raw
     * reasoning/thinking content or credentials in the returned object.
     */
    Object execute(CollaborationPlugin.TaskDispatch task, TaskProgress progress) throws Exception;
}
