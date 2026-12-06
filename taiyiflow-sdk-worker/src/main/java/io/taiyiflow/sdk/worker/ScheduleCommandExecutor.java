package io.taiyiflow.sdk.worker;

/**
 * S-9: executes a schedule task whose {@code request_mode=command} directly as a shell command,
 * WITHOUT sending the prompt to the model (Electron {@code _executeScheduleCommand} parity).
 * Implementations MUST run inside the ShellPlugin sandbox + command whitelist + dangerous-command
 * guard (decision D3: reuse the existing shell boundary, never open a separate execution channel).
 *
 * <p>The default wiring is a rejecting executor: a command-mode task fails explicitly instead of
 * being silently sent to the model (the old S-9 behavior, which was both semantically wrong and a
 * side-effect risk). {@link DigitalWorker} injects a ShellPlugin-backed executor only when builtin
 * tools and a workspace/whitelist are configured, keeping the conservative "optional plugin" stance.
 */
@FunctionalInterface
public interface ScheduleCommandExecutor {
    /**
     * Runs the command and returns its captured stdout+stderr. Implementations must enforce the
     * sandbox/whitelist boundary and may throw to fail the task (e.g. command not whitelisted,
     * sandbox violation, non-zero exit treated as failure).
     *
     * @param command the schedule task prompt, treated as the shell command line
     * @return the command output text reported as the task result
     * @throws Exception when the command cannot or must not run, or fails
     */
    String execute(String command) throws Exception;
}