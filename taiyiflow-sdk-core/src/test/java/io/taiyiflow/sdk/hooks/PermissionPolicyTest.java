package io.taiyiflow.sdk.hooks;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PermissionPolicyTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void autoAllowsReadsAndWrites() throws Exception {
        assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.AUTO, "read_file"));
        assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.AUTO, "write_file"));
    }

    @Test
    void confirmOnlyAsksForMutatingTools() throws Exception {
        assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.CONFIRM, "read_file"));
        assertEquals(PermissionHook.Decision.ASK, decision(PermissionPolicy.CONFIRM, "write_file"));
        assertEquals(PermissionHook.Decision.ASK, decision(PermissionPolicy.CONFIRM, "shell_exec"));
        assertEquals(PermissionHook.Decision.ASK, decision(PermissionPolicy.CONFIRM, "process_stop"));
        assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.CONFIRM, "process_output"));
        for (String tool : new String[]{"schedule_create", "schedule_update", "schedule_delete",
                "schedule_toggle", "task_stop", "task_delete", "task_cleanup", "todo_write"}) {
            assertEquals(PermissionHook.Decision.ASK, decision(PermissionPolicy.CONFIRM, tool), tool);
        }
        for (String tool : new String[]{"schedule_list", "schedule_runs", "task_list", "task_output",
                "glob_files", "session_context", "ask_user", "skill_list", "skill_fetch"}) {
            assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.CONFIRM, tool), tool);
        }
    }

    @Test
    void readonlyRejectsMutatingTools() throws Exception {
        assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.READONLY, "search"));
        assertEquals(PermissionHook.Decision.DENY, decision(PermissionPolicy.READONLY, "shell"));
        assertEquals(PermissionHook.Decision.DENY, decision(PermissionPolicy.READONLY, "file_edit"));
    }

    @Test
    void readonlyIsFailClosedWhitelist() throws Exception {
        // H1/D1-A: unclassified tools (MCP c_*, custom registrations, run_subtask) are denied.
        for (String tool : new String[]{"c_local_shell_exec", "mcp_custom_tool", "run_subtask",
                "some_unregistered_tool"}) {
            assertEquals(PermissionHook.Decision.DENY, decision(PermissionPolicy.READONLY, tool), tool);
        }
        for (String tool : new String[]{"read_file", "glob_files", "search_files", "list_files",
                "search", "grep", "task_list", "task_output", "process_list", "process_output",
                "ask_user", "skill_list", "skill_fetch", "image_understanding",
                "audio_understanding", "video_understanding", "schedule_list", "schedule_runs",
                "session_context"}) {
            assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.READONLY, tool), tool);
        }
        // Browser/computer prefix whitelist reused.
        assertEquals(PermissionHook.Decision.ALLOW,
                decision(PermissionPolicy.READONLY, "taiyiflow-in-chrome__read_text"));
        assertEquals(PermissionHook.Decision.DENY,
                decision(PermissionPolicy.READONLY, "taiyiflow-in-chrome__click"));
        assertEquals(PermissionHook.Decision.ALLOW,
                decision(PermissionPolicy.READONLY, "taiyiflow-computer__screenshot"));
        assertEquals(PermissionHook.Decision.DENY,
                decision(PermissionPolicy.READONLY, "taiyiflow-computer__click"));
    }

    @Test
    void runCodeIsGatedLikeAShellTool() throws Exception {
        assertEquals(true, PermissionPolicy.isMutating("run_code"));
        assertEquals(false, PermissionPolicy.isReadOnly("run_code"));
        assertEquals(PermissionHook.Decision.ASK, decision(PermissionPolicy.CONFIRM, "run_code"));
        assertEquals(PermissionHook.Decision.DENY, decision(PermissionPolicy.READONLY, "run_code"));
        assertEquals(PermissionHook.Decision.ALLOW, decision(PermissionPolicy.AUTO, "run_code"));
    }

    @Test
    void runSubtaskIsMutatingForConfirmAndRequestModes() {
        assertEquals(true, PermissionPolicy.isMutating("run_subtask"));
        assertEquals(false, PermissionPolicy.isReadOnly("run_subtask"));
    }

    private PermissionHook.Decision decision(PermissionPolicy policy, String toolName) throws Exception {
        ToolCall call = new ToolCall("call-1", toolName, mapper.createObjectNode());
        return policy.onPermission("session-1", call).get(1, TimeUnit.SECONDS);
    }
}
