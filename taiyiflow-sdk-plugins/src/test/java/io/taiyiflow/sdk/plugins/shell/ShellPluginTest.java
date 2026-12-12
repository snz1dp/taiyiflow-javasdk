package io.taiyiflow.sdk.plugins.shell;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.plugins.FileSearchSkipDirs;
import io.taiyiflow.sdk.plugins.workspace.WorkspaceAudit;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ShellPluginTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    private ToolCall makeCall(String command) throws Exception {
        return new ToolCall("tc-1", "shell", mapper.readTree("{\"command\":\"" + command + "\"}"));
    }

    private ToolCall scanCall(String command, String declaredPath, boolean artifact) {
        ObjectNode args = mapper.createObjectNode();
        args.put("command", command);
        args.put("scan_workspace", true);
        if (declaredPath != null) {
            ObjectNode declaration = args.putArray("fileOperations").addObject();
            declaration.put("type", "create");
            declaration.put("path", declaredPath);
            declaration.put("is_artifact", artifact);
        }
        ToolCall call = new ToolCall("tc-1", "shell", args);
        call.setSessionId("session-1");
        call.setRunId("run-1");
        return call;
    }

    @Test
    void allowedCommandExecutes() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
        ToolResult result = plugin.execute(makeCall("echo hello"));
        assertTrue(result.isSuccess());
        assertTrue(result.getResult().get("output").asText().contains("hello"));
        assertEquals(0, result.getResult().get("exitCode").asInt());
    }

    @Test
    void shellOperatorsCannotBypassWhitelist() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
        Path marker = tempDir.resolve("marker");

        ToolResult result = plugin.execute(makeCall("echo safe; touch " + marker));

        assertTrue(result.isSuccess());
        assertFalse(Files.exists(marker));
        assertTrue(result.getResult().get("output").asText().contains("safe; touch"));
    }

    @Test
    void executableNameMustMatchExactly() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);

        ToolResult result = plugin.execute(makeCall("echo-malicious"));

        assertFalse(result.isSuccess());
    }

    @Test
    void disallowedCommandRejected() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
        ToolResult result = plugin.execute(makeCall("rm -rf /"));
        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("not in whitelist"));
    }

    @Test
    void recursiveGrepGetsTheDefaultExcludeDirs() {
        List<String> rewritten = ShellPlugin.withDefaultGrepExcludes(List.of("grep", "-rl", "needle", "."));

        int excludes = FileSearchSkipDirs.DEFAULT.size();
        assertEquals(1 + excludes + 3, rewritten.size());
        assertEquals("grep", rewritten.get(0));
        var excludeArgs = rewritten.subList(1, 1 + excludes);
        assertTrue(excludeArgs.stream().allMatch(arg -> arg.startsWith("--exclude-dir=")));
        assertEquals(FileSearchSkipDirs.DEFAULT, excludeArgs.stream()
                .map(arg -> arg.substring("--exclude-dir=".length())).collect(java.util.stream.Collectors.toSet()));
        assertEquals(List.of("-rl", "needle", "."), rewritten.subList(1 + excludes, rewritten.size()));
    }

    @Test
    void grepExcludeArgsFollowTheRecursiveFlagWhereverItIsSpelled() {
        assertTrue(ShellPlugin.withDefaultGrepExcludes(List.of("grep", "-R", "-i", "needle")).size() > 4);
        assertTrue(ShellPlugin.withDefaultGrepExcludes(List.of("grep", "--dereference-recursive", "needle")).size() > 3);
        assertTrue(ShellPlugin.withDefaultGrepExcludes(List.of("/usr/bin/GREP.exe", "-r", "needle")).size() > 3);
    }

    @Test
    void grepWithoutRecursionOrWithOwnExcludesIsLeftUntouched() {
        List<List<String>> untouched = List.of(
                List.of("grep", "needle", "a.txt"),
                List.of("grep", "-r", "--exclude-dir=dist", "needle"),
                List.of("grep", "-r", "--no-exclude-dir=dist", "needle"),
                List.of("grep", "--", "-r"),
                List.of("find", "-r", "."),
                List.of("egrep", "-r", "needle"));

        for (List<String> arguments : untouched) {
            assertEquals(arguments, ShellPlugin.withDefaultGrepExcludes(arguments), arguments.toString());
        }
    }

    @Test
    void recursiveGrepSkipsHeavyDirectoriesUnlessTheCallerExcludesOthers() throws Exception {
        Files.createDirectories(tempDir.resolve("node_modules/dep"));
        Files.writeString(tempDir.resolve("node_modules/dep/dep.txt"), "needle");
        Files.createDirectories(tempDir.resolve("src"));
        Files.writeString(tempDir.resolve("src/main.txt"), "needle");
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("grep"), 10);

        ToolResult result = plugin.execute(makeCall("grep -rl needle ."));
        assertTrue(result.isSuccess(), result::getError);
        assertEquals(0, result.getResult().get("exitCode").asInt());
        assertTrue(result.getResult().get("output").asText().contains("main.txt"));
        assertFalse(result.getResult().get("output").asText().contains("dep.txt"));

        ToolResult ownExcludes = plugin.execute(makeCall("grep -rl --exclude-dir=src needle ."));
        assertEquals(0, ownExcludes.getResult().get("exitCode").asInt());
        assertTrue(ownExcludes.getResult().get("output").asText().contains("dep.txt"));
        assertFalse(ownExcludes.getResult().get("output").asText().contains("main.txt"));
    }

    @Test
    void emptyWhitelistRejectsAll() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of(), 10);
        ToolResult result = plugin.execute(makeCall("echo test"));
        assertFalse(result.isSuccess());
    }

    @Test
    void missingCommandArgumentReturnsError() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
        ToolCall call = new ToolCall("tc-1", "shell", mapper.createObjectNode());
        ToolResult result = plugin.execute(call);
        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("Missing 'command'"));
    }

    @Test
    void nullArgumentsReturnsError() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
        ToolCall call = new ToolCall("tc-1", "shell", null);
        ToolResult result = plugin.execute(call);
        assertFalse(result.isSuccess());
    }

    @Test
    void commandWithNonZeroExitCode() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("ls"), 10);
        ToolResult result = plugin.execute(makeCall("ls /nonexistent_path_xyz_12345"));
        assertTrue(result.isSuccess());
        assertNotEquals(0, result.getResult().get("exitCode").asInt());
    }

    @Test
    void workingDirectoryRespected() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("pwd"), 10);
        ToolResult result = plugin.execute(makeCall("pwd"));
        assertTrue(result.isSuccess());
        assertTrue(result.getResult().get("output").asText().contains(tempDir.getFileName().toString()));
    }

    @Test
    void unterminatedLongLineIsTruncatedWithFixedSizeReads() throws Exception {
        StringBuilder output = new StringBuilder();
        AtomicBoolean truncated = new AtomicBoolean();

        ShellPlugin.readOutput(new StringReader("x".repeat(1_000_100)), output, truncated);

        assertEquals(1_000_000, output.length());
        assertTrue(truncated.get());
    }

    @Test
    void workspaceScanReportsUndeclaredArtifactMetadata() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("touch"), 10);

        ToolResult result = plugin.execute(scanCall("touch artifact.txt", null, true));

        assertTrue(result.isSuccess(), result::getError);
        assertTrue(result.getResult().get("workspace_audit").get("complete").asBoolean());
        assertTrue(result.getResult().get("workspace_audit").get("note").asText()
                .contains("not a complete transaction record"));
        assertEquals(1, result.getResult().get("file_operations").size());
        var artifact = result.getResult().get("file_operations").get(0);
        assertEquals("create", artifact.get("type").asText());
        assertEquals(tempDir.resolve("artifact.txt").toRealPath().toString(),
                artifact.get("path").asText());
        assertEquals(0, artifact.get("size").asLong());
        assertTrue(artifact.has("mtime"));
        assertEquals(64, artifact.get("sha256").asText().length());
        assertEquals("workspace_scan", artifact.get("source").asText());
    }

    @Test
    void declaredAndScannedArtifactsAreDeduplicated() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("touch"), 10);

        ToolResult result = plugin.execute(scanCall("touch declared.txt", "declared.txt", true));

        assertTrue(result.isSuccess(), result::getError);
        assertEquals(1, result.getResult().get("file_operations").size());
        assertEquals(1, result.getResult().get("workspace_audit")
                .get("declared_operations").asInt());
        assertEquals(0, result.getResult().get("workspace_audit").get("scan_changes").asInt());
    }

    @Test
    void nonArtifactDeclarationIsAlsoExcludedFromScan() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("touch"), 10);

        ToolResult result = plugin.execute(scanCall("touch temporary.txt", "temporary.txt", false));

        assertTrue(result.isSuccess(), result::getError);
        assertFalse(result.getResult().has("file_operations"));
        assertTrue(result.getResult().get("workspace_audit").get("complete").asBoolean());
    }

    @Test
    void refreshedBaselineDoesNotReportSameArtifactTwice() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("touch", "echo"), 10);
        ToolResult first = plugin.execute(scanCall("touch once.txt", null, true));
        assertTrue(first.isSuccess(), first::getError);
        assertEquals(1, first.getResult().get("file_operations").size());

        ToolResult second = plugin.execute(scanCall("echo done", null, true));

        assertTrue(second.isSuccess(), second::getError);
        assertTrue(second.getResult().get("workspace_audit").get("complete").asBoolean());
        assertFalse(second.getResult().has("file_operations"));
    }

    @Test
    void foregroundScanReportsEditsWithoutSessionAttribution() throws Exception {
        // XD-A / N-1a: foreground commands report every scan-discovered change, including
        // edits to files this session never wrote or declared (Electron f96ad1e7).
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
        Path external = tempDir.resolve("external.txt");
        Files.writeString(external, "v1");
        assertTrue(plugin.execute(scanCall("echo warmup", null, true)).isSuccess());

        Files.writeString(external, "v2-external-change");
        ToolResult unattributed = plugin.execute(scanCall("echo check", null, true));
        assertTrue(unattributed.isSuccess(), unattributed::getError);
        assertEquals(1, unattributed.getResult().get("workspace_audit").get("scan_changes").asInt());
        JsonNode change = unattributed.getResult().get("file_operations").get(0);
        assertEquals("edit", change.get("type").asText());
        assertEquals(external.toRealPath().toString(), change.get("path").asText());
        assertEquals("workspace_scan", change.get("source").asText());

        Files.delete(external);
        ToolResult deleted = plugin.execute(scanCall("echo after-delete", null, true));
        assertTrue(deleted.isSuccess(), deleted::getError);
        assertEquals("delete", deleted.getResult().get("file_operations").get(0).get("type").asText());
    }

    @Test
    void fileToolWritesAndForeignEditsBothReportedInForeground() throws Exception {
        PluginManager pm = new PluginManager();
        io.taiyiflow.sdk.plugins.BuiltinPlugins.registerAll(pm, tempDir, List.of("echo"));
        try {
            Path owned = tempDir.resolve("owned.txt");
            Path foreign = tempDir.resolve("foreign.txt");
            Files.writeString(foreign, "f1");
            ToolCall write = new ToolCall("w-1", "write_file",
                    mapper.readTree("{\"path\":\"owned.txt\",\"content\":\"o1\"}"));
            assertTrue(pm.execute(write).isSuccess());
            assertTrue(pm.execute(scanCall("echo warmup", null, true)).isSuccess());

            Files.writeString(owned, "o2-external");
            Files.writeString(foreign, "f2-external");
            ToolResult result = pm.execute(scanCall("echo check", null, true));
            assertTrue(result.isSuccess(), result::getError);
            JsonNode ops = result.getResult().get("file_operations");
            assertEquals(2, ops.size());
            for (JsonNode op : ops) {
                assertEquals("edit", op.get("type").asText());
            }
        } finally {
            pm.close();
        }
    }

    @Test
    void scanBudgetDegradationIsExplicitAndDoesNotFakeNoChanges() throws Exception {
        Files.writeString(tempDir.resolve("one"), "1");
        Files.writeString(tempDir.resolve("two"), "2");
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10,
                new WorkspaceAudit.Limits(4, 1, 5_000, 4, 1024));

        ToolResult result = plugin.execute(scanCall("echo done", null, true));

        assertTrue(result.isSuccess(), result::getError);
        var audit = result.getResult().get("workspace_audit");
        assertFalse(audit.get("complete").asBoolean());
        assertEquals("MAX_ENTRIES_EXCEEDED", audit.get("degradation_reasons").get(0).asText());
        assertFalse(result.getResult().has("file_operations"));
    }

    @Test
    void backgroundProcessSupportsIncrementalOutputAndCleanup() throws Exception {
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-background", new ToolExecutionContext.CancellationSource());
            ToolResult started = plugin.execute(context, backgroundCall(
                    "sh -c 'printf first; sleep 0.2; printf second; printf error >&2'", false));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();
            assertTrue(handle.startsWith("proc_"));

            JsonNode initial = awaitOutput(plugin, context, handle, "first");
            long stdoutOffset = initial.get("stdout").get("next_offset").asLong();
            JsonNode finished = awaitTerminal(plugin, context, handle);
            assertEquals(0, finished.get("exit_code").asInt());
            assertTrue(finished.get("stdout").get("data").asText().contains("second"));
            assertTrue(finished.get("stderr").get("data").asText().contains("error"));
            assertEquals("exited", finished.get("status").asText());
            assertTrue(stdoutOffset > 0);

            ToolResult cleanup = plugin.processCleanup(context, processCall("process_cleanup", handle));
            assertTrue(cleanup.getResult().get("removed").asBoolean());
            assertFalse(plugin.processOutput(context, processCall("process_output", handle)).isSuccess());
        }
    }

    @Test
    void backgroundOutputIsContinuouslyDrainedAndBounded() throws Exception {
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("python3"), 10)) {
            ToolExecutionContext context = context("session-large-output", new ToolExecutionContext.CancellationSource());
            ToolResult started = plugin.execute(context, backgroundCall(
                    "python3 -c 'import sys; sys.stdout.write(\"x\" * 200000)'", false));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();

            JsonNode finished = awaitTerminal(plugin, context, handle);
            assertEquals(0, finished.get("exit_code").asInt());
            JsonNode stdout = finished.get("stdout");
            assertTrue(stdout.get("offset_reset").asBoolean());
            assertTrue(stdout.get("dropped_chars").asLong() > 0);
            assertEquals(65_536, stdout.get("data").asText().length());
            assertEquals(200_000, stdout.get("next_offset").asLong());
        }
    }

    @Test
    void stopTerminatesRegisteredProcessTree() throws Exception {
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-tree", new ToolExecutionContext.CancellationSource());
            ToolResult started = plugin.execute(context, backgroundCall(
                    "sh -c 'sleep 60 & child=$!; echo $child > child.pid; wait'", false));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();
            long childPid = awaitPid(tempDir.resolve("child.pid"));

            ToolResult stopped = plugin.processStop(context, processCall("process_stop", handle));
            assertTrue(stopped.isSuccess(), stopped::getError);
            assertTrue(stopped.getResult().get("stop_requested").asBoolean());
            awaitProcessExit(childPid);
            assertFalse(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void staleAndCrossSessionHandlesNeverTargetOperatingSystemPids() throws Exception {
        ShellPlugin first = new ShellPlugin(tempDir, List.of("sh"), 10);
        ToolExecutionContext context = context("session-owner", new ToolExecutionContext.CancellationSource());
        ToolResult started = first.execute(context, backgroundCall("sh -c 'sleep 60'", false));
        String handle = started.getResult().get("process_handle").asText();

        ToolResult foreign = first.processStop(context("session-other",
                new ToolExecutionContext.CancellationSource()), processCall("process_stop", handle));
        assertFalse(foreign.isSuccess());
        assertEquals("lost", foreign.getResult().get("status").asText());
        first.close();

        try (ShellPlugin restarted = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolResult stale = restarted.processOutput(context, processCall("process_output", handle));
            assertFalse(stale.isSuccess());
            assertEquals("unknown_or_lost", stale.getResult().get("error").asText());
            assertTrue(restarted.processList(context, processCall("process_list", null))
                    .getResult().get("processes").isEmpty());
        }
    }

    @Test
    void cancellationAndPluginCloseStopBackgroundProcesses() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10);
        ToolExecutionContext.CancellationSource cancellation = new ToolExecutionContext.CancellationSource();
        ToolExecutionContext context = context("session-cancel", cancellation);
        ToolResult started = plugin.execute(context, backgroundCall(
                "sh -c 'sleep 60 & child=$!; echo $child > cancel.pid; wait'", false));
        String handle = started.getResult().get("process_handle").asText();
        long childPid = awaitPid(tempDir.resolve("cancel.pid"));

        cancellation.cancel();
        awaitProcessExit(childPid);
        assertEquals("stopped", awaitTerminal(plugin, context, handle).get("status").asText());
        plugin.close();
        assertFalse(plugin.processOutput(context, processCall("process_output", handle)).isSuccess());
    }

    @Test
    void backgroundExitRefreshesWorkspaceArtifactAudit() throws Exception {
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-artifact", new ToolExecutionContext.CancellationSource());
            ToolResult started = plugin.execute(context, backgroundCall(
                    "sh -c 'printf artifact > background.txt'", true));
            String handle = started.getResult().get("process_handle").asText();

            JsonNode finished = awaitTerminal(plugin, context, handle);
            assertEquals(0, finished.get("exit_code").asInt());
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!finished.has("workspace_audit") && System.nanoTime() < deadline) {
                Thread.sleep(20);
                finished = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            }
            assertTrue(finished.path("workspace_audit").path("complete").asBoolean());
            assertEquals(1, finished.path("file_operations").size());
            assertEquals("create", finished.get("file_operations").get(0).get("type").asText());
            assertEquals(tempDir.resolve("background.txt").toRealPath().toString(),
                    finished.get("file_operations").get(0).get("path").asText());
        }
    }

    @Test
    void sessionFinishAndCloseHooksReleaseWorkspaceAuditState() {
        PluginManager pm = new PluginManager();
        WorkspaceAudit audit = new WorkspaceAudit(tempDir);
        ShellPlugin.register(pm, tempDir, List.of("echo"), 10, audit);
        Path file = tempDir.resolve("owned.txt");
        audit.markSnapshot("session-1", file);
        audit.captureBaseline("session-1", "run-1");
        assertTrue(audit.hasSnapshot("session-1", file));

        pm.notifySessionFinish("session-1");
        assertFalse(audit.hasSnapshot("session-1", file),
                "terminal finish must release the session's write-attribution snapshots");

        audit.markSnapshot("session-2", file);
        pm.notifySessionClose("session-2");
        assertFalse(audit.hasSnapshot("session-2", file),
                "close must release audit state of sessions that never reached a terminal finish");
    }

    // ---- XD-A: directory declarations, background declarations, third_party, schema ----

    private ToolCall directoryCall(String command, String directoryPath, String type, boolean artifact) {
        ObjectNode args = mapper.createObjectNode();
        args.put("command", command);
        args.put("scan_workspace", true);
        ObjectNode declaration = args.putArray("fileOperations").addObject();
        declaration.put("type", type);
        declaration.put("path", directoryPath);
        declaration.put("is_artifact", artifact);
        ToolCall call = new ToolCall("tc-dir", "shell", args);
        call.setSessionId("session-1");
        call.setRunId("run-1");
        return call;
    }

    @Test
    void directoryDeclarationExpandsFilesCreatedByCommand() throws Exception {
        // N-1b: dist/ does not exist before the command; trailing-slash declaration expands
        // post-execution into per-file creates, and the ignored directory is still tracked.
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10);
        ToolResult result = plugin.execute(directoryCall(
                "sh -c 'mkdir -p dist; printf a > dist/a.txt; printf b > dist/b.txt; printf c > dist/c.txt'",
                "dist/", "create", true));

        assertTrue(result.isSuccess(), result::getError);
        JsonNode ops = result.getResult().get("file_operations");
        assertEquals(3, ops.size());
        assertEquals(3, result.getResult().get("workspace_audit").get("declared_operations").asInt());
        assertEquals(0, result.getResult().get("workspace_audit").get("scan_changes").asInt());
        for (JsonNode op : ops) {
            assertEquals("create", op.get("type").asText());
            assertTrue(op.get("path").asText().contains("dist"));
            assertFalse(op.has("source"), "expanded declarations are not scan-sourced");
        }
    }

    @Test
    void directoryExpansionTypesFollowSessionSnapshots() throws Exception {
        // Existing directory: file with a session snapshot becomes edit, others create.
        Path out = tempDir.resolve("out");
        Files.createDirectory(out);
        Files.writeString(out.resolve("known.txt"), "k1");
        Files.writeString(out.resolve("fresh.txt"), "f1");
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10);
        ToolResult warm = plugin.execute(directoryCall("sh -c 'echo warmup'", "out/known.txt", "edit", true));
        assertTrue(warm.isSuccess(), () -> "warmup failed: " + warm.getError() + " " + warm.getResult());

        ToolResult result = plugin.execute(directoryCall(
                "sh -c 'printf k2 > out/known.txt; printf f2 > out/fresh.txt'", "out", "edit", true));

        assertTrue(result.isSuccess(), result::getError);
        JsonNode ops = result.getResult().get("file_operations");
        assertEquals(2, ops.size());
        for (JsonNode op : ops) {
            String expected = op.get("path").asText().endsWith("known.txt") ? "edit" : "create";
            assertEquals(expected, op.get("type").asText());
        }
    }

    @Test
    void directoryExpansionTruncatesAtCapWithExplicitDegradation() throws Exception {
        Path bulk = tempDir.resolve("bulk");
        Files.createDirectory(bulk);
        for (int i = 0; i < 1005; i++) {
            Files.writeString(bulk.resolve(String.format("f%04d.txt", i)), "x");
        }
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);

        ToolResult result = plugin.execute(directoryCall("echo done", "bulk", "create", true));

        assertTrue(result.isSuccess(), result::getError);
        assertEquals(1000, result.getResult().get("file_operations").size());
        JsonNode audit = result.getResult().get("workspace_audit");
        assertFalse(audit.get("complete").asBoolean());
        boolean truncated = false;
        for (JsonNode reason : audit.get("degradation_reasons")) {
            truncated |= "DIRECTORY_OPS_TRUNCATED".equals(reason.asText());
        }
        assertTrue(truncated, "truncation must be explicit: " + audit);
        // Files beyond the cap must not leak back through the scan channel.
        assertEquals(0, audit.get("scan_changes").asInt());
    }

    @Test
    void nonArtifactDirectoryDeclarationStaysOutOfChangeList() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10);
        ToolResult result = plugin.execute(directoryCall(
                "sh -c 'mkdir -p tmpwork; printf a > tmpwork/a.txt'", "tmpwork/", "create", false));

        assertTrue(result.isSuccess(), result::getError);
        assertFalse(result.getResult().has("file_operations"));
        assertTrue(result.getResult().get("workspace_audit").get("complete").asBoolean());
    }

    @Test
    void renameAndDeleteDirectoryDeclarationsAreNotExpanded() throws Exception {
        Path data = tempDir.resolve("data");
        Files.createDirectory(data);
        Files.writeString(data.resolve("a.txt"), "a");
        Files.writeString(data.resolve("b.txt"), "b");
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);

        ToolResult result = plugin.execute(directoryCall("echo done", "data", "delete", true));

        assertTrue(result.isSuccess(), result::getError);
        JsonNode ops = result.getResult().get("file_operations");
        assertEquals(1, ops.size());
        assertEquals("delete", ops.get(0).get("type").asText());
        assertEquals(data.toRealPath().toString(), ops.get(0).get("path").asText());
    }

    @Test
    void directoryDeclarationOutsideSandboxIsRejected() throws Exception {
        Path outside = Files.createTempDirectory("xd-outside");
        try {
            Files.writeString(outside.resolve("secret.txt"), "s");
            ShellPlugin plugin = new ShellPlugin(tempDir, List.of("echo"), 10);
            ToolResult result = plugin.execute(directoryCall(
                    "echo done", outside.toAbsolutePath() + "/", "create", true));

            assertTrue(result.isSuccess(), result::getError);
            // Unsafe path resolves to null: no declaration output, no expansion of foreign files.
            assertFalse(result.getResult().has("file_operations"));
        } finally {
            Files.deleteIfExists(outside.resolve("secret.txt"));
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void backgroundTaskConsumesFileOperationsDeclarations() throws Exception {
        // N-1b background: declarations survive into task_output; scan excludes declared paths.
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-bg-declare",
                    new ToolExecutionContext.CancellationSource());
            ObjectNode args = mapper.createObjectNode();
            args.put("command", "sh -c 'printf built > declared-bg.txt'");
            args.put("background", true);
            args.put("scan_workspace", true);
            ObjectNode declaration = args.putArray("fileOperations").addObject();
            declaration.put("type", "create");
            declaration.put("path", "declared-bg.txt");
            ToolResult started = plugin.execute(context, new ToolCall("bg-declare", "shell", args));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();

            JsonNode finished = awaitTerminal(plugin, context, handle);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!finished.has("workspace_audit") && System.nanoTime() < deadline) {
                Thread.sleep(20);
                finished = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            }
            assertEquals(1, finished.path("file_operations").size());
            JsonNode op = finished.get("file_operations").get(0);
            assertEquals("create", op.get("type").asText());
            assertEquals(tempDir.resolve("declared-bg.txt").toRealPath().toString(), op.get("path").asText());
            assertFalse(op.has("source"), "declaration channel, not scan");
            assertEquals(1, finished.get("workspace_audit").get("declared_operations").asInt());
            assertEquals(0, finished.get("workspace_audit").get("scan_changes").asInt());
        }
    }

    @Test
    void backgroundDirectoryDeclarationExpandsInTaskOutput() throws Exception {
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-bg-dir",
                    new ToolExecutionContext.CancellationSource());
            ObjectNode args = mapper.createObjectNode();
            args.put("command", "sh -c 'mkdir -p build; printf x > build/x.js; printf y > build/y.js'");
            args.put("background", true);
            args.put("scan_workspace", true);
            ObjectNode declaration = args.putArray("fileOperations").addObject();
            declaration.put("type", "create");
            declaration.put("path", "build/");
            ToolResult started = plugin.execute(context, new ToolCall("bg-dir", "shell", args));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();

            JsonNode finished = awaitTerminal(plugin, context, handle);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!finished.has("workspace_audit") && System.nanoTime() < deadline) {
                Thread.sleep(20);
                finished = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            }
            assertEquals(2, finished.path("file_operations").size());
            assertEquals(2, finished.get("workspace_audit").get("declared_operations").asInt());
            assertEquals(0, finished.get("workspace_audit").get("scan_changes").asInt());
        }
    }

    @Test
    void backgroundDirectoryDeclarationIsExpandedOnceAcrossReads() throws Exception {
        // Electron 318a9897 / Python: re-expanding on every read flipped create into edit.
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-bg-once",
                    new ToolExecutionContext.CancellationSource());
            ToolResult started = plugin.execute(context, backgroundDirectoryCall("build/"));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();

            JsonNode first = awaitBackgroundAudit(plugin, context, handle);
            JsonNode second = plugin.processOutput(context, processCall("process_output", handle)).getResult();

            assertEquals(2, first.path("file_operations").size());
            assertEquals(first.get("file_operations"), second.get("file_operations"));
            assertEquals(first.get("workspace_audit"), second.get("workspace_audit"));
            for (JsonNode op : second.get("file_operations")) {
                assertEquals("create", op.get("type").asText());
            }
        }
    }

    @Test
    void backgroundArtifactsAreReportedOnlyAfterExit() throws Exception {
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ToolExecutionContext context = context("session-bg-late",
                    new ToolExecutionContext.CancellationSource());
            ObjectNode args = mapper.createObjectNode();
            args.put("command", "sh -c 'sleep 1; printf x > late.txt'");
            args.put("background", true);
            ObjectNode declaration = args.putArray("fileOperations").addObject();
            declaration.put("type", "create");
            declaration.put("path", "late.txt");
            ToolResult started = plugin.execute(context, new ToolCall("bg-late", "shell", args));
            assertTrue(started.isSuccess(), started::getError);
            String handle = started.getResult().get("process_handle").asText();

            JsonNode running = plugin.processOutput(context, processCall("process_output", handle)).getResult();

            assertTrue(running.get("exit_code").isNull());
            assertFalse(running.has("file_operations"), "nothing is harvested while the process runs");
            JsonNode finished = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            long deadline = System.nanoTime() + 8_000_000_000L;
            while (finished.get("exit_code").isNull() && System.nanoTime() < deadline) {
                Thread.sleep(20);
                finished = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            }
            assertEquals(1, finished.path("file_operations").size());
            assertEquals("create", finished.get("file_operations").get(0).get("type").asText());
        }
    }

    @Test
    void blankTypeOrPathDeclarationsAreSkipped() throws Exception {
        // Electron 318a9897 / Python: a blank path resolved to the audit root and
        // reported the whole workspace as artifacts of the command.
        Files.writeString(tempDir.resolve("untouched.txt"), "u1");
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            ObjectNode args = mapper.createObjectNode();
            args.put("command", "sh -c 'printf x > out.txt'");
            args.put("scan_workspace", true);
            ArrayNode declarations = args.putArray("fileOperations");
            declarations.addObject().put("type", "create").put("path", "");
            declarations.addObject().put("type", "").put("path", "out.txt");
            declarations.addObject().put("type", "  ").put("path", "out.txt");
            declarations.addObject().put("type", "create").put("path", "   ");
            declarations.addObject().put("type", 7).put("path", "out.txt");
            declarations.addObject().put("type", "create").put("path", "out.txt");

            ToolResult result = plugin.execute(context("session-blank",
                    new ToolExecutionContext.CancellationSource()), new ToolCall("blank", "shell", args));

            assertTrue(result.isSuccess(), result::getError);
            JsonNode ops = result.getResult().get("file_operations");
            assertEquals(1, ops.size(), () -> "only the well-formed declaration is tracked: " + ops);
            assertEquals(tempDir.resolve("out.txt").toRealPath().toString(), ops.get(0).get("path").asText());
            assertEquals(1, result.getResult().get("workspace_audit").get("declared_operations").asInt());
        }
    }

    private ToolCall backgroundDirectoryCall(String directory) {
        ObjectNode args = mapper.createObjectNode();
        args.put("command", "sh -c 'mkdir -p build; printf x > build/x.js; printf y > build/y.js'");
        args.put("background", true);
        args.put("scan_workspace", true);
        ObjectNode declaration = args.putArray("fileOperations").addObject();
        declaration.put("type", "create");
        declaration.put("path", directory);
        return new ToolCall("bg-dir", "shell", args);
    }

    /** Wait until the exit audit is settled so the first read is deterministic. */
    private JsonNode awaitBackgroundAudit(ShellPlugin plugin, ToolExecutionContext context,
                                          String handle) throws Exception {
        awaitTerminal(plugin, context, handle);
        long deadline = System.nanoTime() + 5_000_000_000L;
        JsonNode result = plugin.processOutput(context, processCall("process_output", handle)).getResult();
        while (!result.has("workspace_audit") && System.nanoTime() < deadline) {
            Thread.sleep(20);
            result = plugin.processOutput(context, processCall("process_output", handle)).getResult();
        }
        return result;
    }

    @Test
    void backgroundScanKeepsAttributionFilterForUnattributedEdits() throws Exception {
        // Counter-proof for N-1a: the foreground relaxation must NOT leak into background tasks.
        try (ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10)) {
            Path external = tempDir.resolve("bg-external.txt");
            Files.writeString(external, "v1");
            ToolExecutionContext context = context("session-bg-filter",
                    new ToolExecutionContext.CancellationSource());
            // Warm the baseline so the later edit is a diff, not a create.
            ToolResult warm = plugin.execute(context, backgroundCall("sh -c 'true'", true));
            String warmHandle = warm.getResult().get("process_handle").asText();
            JsonNode warmDone = awaitTerminal(plugin, context, warmHandle);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!warmDone.has("workspace_audit") && System.nanoTime() < deadline) {
                Thread.sleep(20);
                warmDone = plugin.processOutput(context, processCall("process_output", warmHandle)).getResult();
            }

            Files.writeString(external, "v2-external");
            ToolResult started = plugin.execute(context, backgroundCall("sh -c 'true'", true));
            String handle = started.getResult().get("process_handle").asText();
            JsonNode finished = awaitTerminal(plugin, context, handle);
            deadline = System.nanoTime() + 5_000_000_000L;
            while (!finished.has("workspace_audit") && System.nanoTime() < deadline) {
                Thread.sleep(20);
                finished = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            }
            assertTrue(finished.get("workspace_audit").get("complete").asBoolean());
            assertFalse(finished.has("file_operations"),
                    "background edit without session attribution must stay filtered: " + finished);
        }
    }

    @Test
    void thirdPartyDirectoryIsIgnoredByWorkspaceScan() throws Exception {
        // N-1c: third_party trees must not enter the baseline (nor blow the entry budget).
        Path thirdParty = tempDir.resolve("third_party");
        Files.createDirectory(thirdParty);
        Files.writeString(thirdParty.resolve("vendored.txt"), "v1");
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sh"), 10,
                new WorkspaceAudit.Limits(12, 2, 5_000, 4, 1024));

        ToolResult warm = plugin.execute(scanCall("sh -c 'true'", null, true));
        assertTrue(warm.isSuccess(), warm::getError);
        assertTrue(warm.getResult().get("workspace_audit").get("complete").asBoolean(),
                "third_party files must not consume the entry budget");

        Files.writeString(thirdParty.resolve("vendored.txt"), "v2");
        Files.writeString(tempDir.resolve("real.txt"), "r1");
        ToolResult result = plugin.execute(scanCall("sh -c 'true'", null, true));
        assertTrue(result.isSuccess(), result::getError);
        JsonNode ops = result.getResult().get("file_operations");
        assertEquals(1, ops.size());
        assertEquals(tempDir.resolve("real.txt").toRealPath().toString(), ops.get(0).get("path").asText());
        assertTrue(WorkspaceAudit.isIgnoredDirectory("third_party"));
    }

    @Test
    void shellExecSchemaExposesScanAndFileOperationParameters() {
        // XD-D5: implemented parameters must be visible to the model (regression guard).
        PluginManager pm = new PluginManager();
        try {
            ShellPlugin.register(pm, tempDir, List.of("echo"));
            var definition = pm.getDefinition("shell_exec");
            JsonNode properties = definition.getInputSchema().get("properties");
            assertTrue(properties.has("command"));
            assertTrue(properties.has("cwd"));
            assertTrue(properties.has("background"));
            assertTrue(properties.has("scan_workspace"));
            assertTrue(properties.has("fileOperations"));
            assertTrue(properties.get("scan_workspace").get("description").asText()
                    .contains("third_party"));
            assertTrue(properties.get("fileOperations").get("description").asText()
                    .contains("目录"));
            assertTrue(definition.getDescription().contains("fileOperations"));
            assertTrue(definition.getDescription().contains("dist/"));
        } finally {
            pm.close();
        }
    }

    @Test
    void registerAddsMultipleAliases() {
        PluginManager pm = new PluginManager();
        ShellPlugin.register(pm, tempDir, List.of("echo"));
        assertTrue(pm.hasHandler("shell"));
        assertTrue(pm.hasHandler("bash"));
        assertTrue(pm.hasHandler("execute_command"));
        assertTrue(pm.hasHandler("shell_exec"));
        for (String alias : new String[]{"task_list", "task_output", "task_stop", "task_delete", "task_cleanup"}) {
            assertTrue(pm.hasHandler(alias));
        }
        pm.close();
    }

    @Test
    void commandTimeout() throws Exception {
        ShellPlugin plugin = new ShellPlugin(tempDir, List.of("sleep"), 1);
        ToolResult result = plugin.execute(makeCall("sleep 60"));
        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("timed out"));
    }

    @Test
    void registerAllAppliesExplicitShellTimeout() throws Exception {
        PluginManager pm = new PluginManager();
        try {
            io.taiyiflow.sdk.plugins.BuiltinPlugins.registerAll(pm, tempDir, List.of("sleep"), 1);
            ToolResult result = pm.execute(makeCall("sleep 60"));
            assertFalse(result.isSuccess());
            assertTrue(result.getError().contains("timed out"));
        } finally {
            pm.close();
        }
    }

    private ToolCall backgroundCall(String command, boolean scan) {
        ObjectNode args = mapper.createObjectNode();
        args.put("command", command);
        args.put("background", true);
        args.put("scan_workspace", scan);
        return new ToolCall("background-call", "shell", args);
    }

    private ToolCall processCall(String name, String handle) {
        ObjectNode args = mapper.createObjectNode();
        if (handle != null) {
            args.put("process_handle", handle);
        }
        return new ToolCall("process-call", name, args);
    }

    private ToolExecutionContext context(String sessionId,
                                         ToolExecutionContext.CancellationSource cancellation) {
        return ToolExecutionContext.builder("flow-test", sessionId)
                .runId("run-" + sessionId)
                .taskId("task-" + sessionId)
                .workspace(tempDir)
                .cancellation(cancellation)
                .build();
    }

    private JsonNode awaitOutput(ShellPlugin plugin, ToolExecutionContext context,
                                 String handle, String expected) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        JsonNode result;
        do {
            result = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            if (result.get("stdout").get("data").asText().contains(expected)) {
                return result;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("Timed out waiting for process output: " + result);
        return result;
    }

    private JsonNode awaitTerminal(ShellPlugin plugin, ToolExecutionContext context,
                                   String handle) throws Exception {
        long deadline = System.nanoTime() + 8_000_000_000L;
        JsonNode result;
        do {
            result = plugin.processOutput(context, processCall("process_output", handle)).getResult();
            if (!result.get("exit_code").isNull()) {
                return result;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("Timed out waiting for process exit: " + result);
        return result;
    }

    private long awaitPid(Path path) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (Files.exists(path) && Files.size(path) > 0) {
                return Long.parseLong(Files.readString(path).trim());
            }
            Thread.sleep(20);
        }
        fail("Timed out waiting for child PID file");
        return -1;
    }

    private void awaitProcessExit(long pid) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            if (System.nanoTime() >= deadline) {
                fail("Child process is still alive: " + pid);
            }
            Thread.sleep(20);
        }
    }
}
