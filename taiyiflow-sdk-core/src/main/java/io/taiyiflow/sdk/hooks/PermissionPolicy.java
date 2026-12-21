package io.taiyiflow.sdk.hooks;

import io.taiyiflow.sdk.transport.envelope.ToolCall;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

public enum PermissionPolicy implements PermissionHook {
    AUTO,
    CONFIRM,
    READONLY;

    private static final Set<String> MUTATING_TOOLS = Set.of(
            "shell", "bash", "execute_command", "shell_exec", "process_stop", "process_cleanup",
            "task_stop", "task_delete", "task_cleanup", "todo_write", "file_edit",
            "document_unstructured", "write_file", "schedule_create", "schedule_update",
            "skill_create", "skill_upload", "skill_delete",
            "schedule_delete", "schedule_toggle", "run_subtask",
            // AT-D4: request_user_action is an interaction that requires confirmation under
            // the default CONFIRM tier (it suspends the run awaiting a human receipt); it is
            // deliberately NOT in the READONLY whitelist — an explicit allow rule is the
            // escape hatch, same posture as other side-effecting tools.
            "request_user_action",
            // Code mode: the script can drive every tool, so the outer run_code is gated like a shell.
            "run_code");

    /**
     * Read-only whitelist for the READONLY policy (cross-SDK proposal H1, decision D1-A).
     * Collected from the tools actually registered by the SDK plugins; desktop-only names
     * (terminal_capture/terminal_read/get_sso_token) are intentionally not included.
     */
    private static final Set<String> READONLY_TOOLS = Set.of(
            "read_file", "glob_files", "search_files", "list_files", "search", "grep",
            "task_list", "task_output", "process_list", "process_output", "ask_user",
            "deliver_file",
            "skill_list", "skill_fetch", "image_understanding", "audio_understanding",
            "video_understanding", "schedule_list", "schedule_runs", "session_context");

    @Override
    public CompletableFuture<Decision> onPermission(String sessionId, ToolCall toolCall) {
        if (this == AUTO) {
            return CompletableFuture.completedFuture(Decision.ALLOW);
        }
        if (this == READONLY) {
            // Fail-closed whitelist (cross-SDK proposal H1, decision D1-A): tools outside
            // READONLY_TOOLS (MCP, custom registrations, run_subtask) are denied.
            Decision decision = isReadOnly(toolCall.getName()) ? Decision.ALLOW : Decision.DENY;
            return CompletableFuture.completedFuture(decision);
        }
        Decision decision = isMutating(toolCall.getName()) ? Decision.ASK : Decision.ALLOW;
        return CompletableFuture.completedFuture(decision);
    }

    public static boolean isMutating(String toolName) {
        if (toolName != null && toolName.startsWith("taiyiflow-in-chrome__")) {
            String suffix = toolName.substring("taiyiflow-in-chrome__".length());
            return !Set.of("tabs_context", "read_text", "read_console").contains(suffix);
        }
        if (toolName != null && toolName.startsWith("taiyiflow-computer__")) {
            String suffix = toolName.substring("taiyiflow-computer__".length());
            return !Set.of("displays_context", "windows_context", "screenshot").contains(suffix);
        }
        return MUTATING_TOOLS.contains(toolName);
    }

    /**
     * Whitelist classification for the READONLY policy (fail-closed).
     *
     * <p>Browser/computer tools reuse the existing prefix + read-only suffix whitelist;
     * built-in tools must appear in {@code READONLY_TOOLS}. Unknown names (MCP {@code c_*}
     * tools, custom registrations) are not read-only. {@link #isMutating(String)} keeps its
     * blacklist semantics for CONFIRM and ask/plan request-mode filtering.
     */
    public static boolean isReadOnly(String toolName) {
        if (toolName != null && toolName.startsWith("taiyiflow-in-chrome__")) {
            String suffix = toolName.substring("taiyiflow-in-chrome__".length());
            return Set.of("tabs_context", "read_text", "read_console").contains(suffix);
        }
        if (toolName != null && toolName.startsWith("taiyiflow-computer__")) {
            String suffix = toolName.substring("taiyiflow-computer__".length());
            return Set.of("displays_context", "windows_context", "screenshot").contains(suffix);
        }
        return READONLY_TOOLS.contains(toolName);
    }

    /** Parses a configuration value (auto/confirm/readonly); unknown keys return null. */
    public static PermissionPolicy fromKey(String key) {
        if (key == null) {
            return null;
        }
        try {
            return valueOf(key.toUpperCase(java.util.Locale.ROOT).trim());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
