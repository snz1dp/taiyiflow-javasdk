package io.taiyiflow.sdk.plugins.shell;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.core.process.ManagedProcess;
import io.taiyiflow.sdk.plugins.FileSearchSkipDirs;
import io.taiyiflow.sdk.plugins.workspace.WorkspaceAudit;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;

import static io.taiyiflow.sdk.plugins.ToolDefinitions.tool;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Shell execution with an executable whitelist and bounded workspace change auditing. */
public class ShellPlugin implements PluginManager.ContextualToolHandler, AutoCloseable {

    private static final ObjectMapper mapper = new ObjectMapper();
    private static final long DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int MAX_OUTPUT_CHARS = 1_000_000;
    /** Per-directory expansion cap for directory-level create/edit declarations (mirrors Electron). */
    private static final int DIRECTORY_OPS_MAX_FILES = 1000;
    private static final Set<String> INTERPRETERS = Set.of(
            "python", "python3", "node", "deno", "bun", "bash", "sh", "zsh");
    private static final Set<String> BUILD_COMMANDS = Set.of(
            "npm", "yarn", "pnpm", "mvn", "mvnw", "gradle", "gradlew", "cargo", "go", "make");

    private final Path workingDirectory;
    private final List<String> allowedCommands;
    private final long timeoutSeconds;
    private final WorkspaceAudit workspaceAudit;
    private final BackgroundProcessRegistry backgroundProcesses;

    public ShellPlugin(Path workingDirectory, List<String> allowedCommands) {
        this(workingDirectory, allowedCommands, DEFAULT_TIMEOUT_SECONDS);
    }

    public ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds) {
        this(workingDirectory, allowedCommands, timeoutSeconds,
                new WorkspaceAudit(workingDirectory));
    }

    public ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds,
                       WorkspaceAudit.Limits auditLimits) {
        this(workingDirectory, allowedCommands, timeoutSeconds,
                new WorkspaceAudit(workingDirectory, auditLimits));
    }

    public ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds,
                       WorkspaceAudit workspaceAudit) {
        this(workingDirectory, allowedCommands, timeoutSeconds, workspaceAudit,
                new BackgroundProcessRegistry(64, 65_536, Duration.ofSeconds(2)));
    }

    ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds,
                WorkspaceAudit workspaceAudit, BackgroundProcessRegistry backgroundProcesses) {
        this.workingDirectory = workingDirectory == null ? null
                : workingDirectory.toAbsolutePath().normalize();
        this.allowedCommands = allowedCommands == null ? List.of() : List.copyOf(allowedCommands);
        this.timeoutSeconds = timeoutSeconds;
        this.workspaceAudit = workspaceAudit;
        this.backgroundProcesses = backgroundProcesses;
    }

    @Override
    public ToolResult execute(ToolExecutionContext context, ToolCall toolCall) throws Exception {
        JsonNode args = toolCall.getArguments();
        if (args == null || !args.has("command")) {
            return ToolResult.error(toolCall.getId(), "Missing 'command' argument");
        }

        String command = args.get("command").asText();
        List<String> arguments;
        try {
            arguments = tokenize(command);
        } catch (IllegalArgumentException e) {
            return ToolResult.error(toolCall.getId(), e.getMessage());
        }
        if (!isAllowed(arguments)) {
            return ToolResult.error(toolCall.getId(), "Command not in whitelist: " + command);
        }
        arguments = withDefaultGrepExcludes(arguments);

        Path commandDirectory;
        try {
            commandDirectory = resolveWorkingDirectory(args);
        } catch (IllegalArgumentException | IOException e) {
            return ToolResult.error(toolCall.getId(), e.getMessage());
        }

        List<DeclaredOperation> declared = parseDeclaredOperations(args);
        for (DeclaredOperation operation : declared) {
            workspaceAudit.markSnapshot(context.getSessionId(), operation.path());
            workspaceAudit.markSnapshot(context.getSessionId(), operation.newPath());
        }
        boolean scanEnabled = shouldScan(args, arguments);
        WorkspaceAudit.Scan baseline = scanEnabled ? captureBaseline(context) : null;

        ProcessBuilder pb = new ProcessBuilder(arguments);
        pb.directory(commandDirectory.toFile());
        if (args.path("background").asBoolean(false)) {
            pb.redirectErrorStream(false);
            Process process = pb.start();
            try {
                BackgroundProcessRegistry.Entry entry = backgroundProcesses.start(
                        process, arguments, commandDirectory, context, workspaceAudit, baseline, declared);
                ObjectNode result = processResult(entry);
                result.put("started", true);
                return ToolResult.success(toolCall.getId(), result);
            } catch (RuntimeException e) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return ToolResult.error(toolCall.getId(), e.getMessage());
            }
        }
        pb.redirectErrorStream(true);

        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        AtomicBoolean outputTruncated = new AtomicBoolean();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (Reader r = new InputStreamReader(process.getInputStream())) {
                readOutput(r, output, outputTruncated);
            } catch (Exception ignored) {
            }
        });

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.getInputStream().close();
            reader.join(1000);
            ObjectNode result = baseResult(output, outputTruncated);
            result.put("timedOut", true);
            appendArtifacts(context, declared, baseline, result);
            ToolResult timeout = ToolResult.error(toolCall.getId(),
                    "Command timed out after " + timeoutSeconds + "s");
            timeout.setResult(result);
            return timeout;
        }

        reader.join(1000);
        if (reader.isAlive()) {
            process.getInputStream().close();
            reader.join(1000);
        }

        ObjectNode result = baseResult(output, outputTruncated);
        result.put("exitCode", process.exitValue());
        appendArtifacts(context, declared, baseline, result);
        return ToolResult.success(toolCall.getId(), result);
    }

    public ToolResult processList(ToolExecutionContext context, ToolCall toolCall) {
        ObjectNode result = mapper.createObjectNode();
        ArrayNode processes = result.putArray("processes");
        backgroundProcesses.list(context.getSessionId()).forEach(entry -> processes.add(processResult(entry)));
        return ToolResult.success(toolCall.getId(), result);
    }

    public ToolResult processOutput(ToolExecutionContext context, ToolCall toolCall) {
        String handle = handleArgument(toolCall.getArguments());
        BackgroundProcessRegistry.Entry entry = backgroundProcesses.find(handle, context.getSessionId());
        if (entry == null) {
            return lostProcess(toolCall, handle);
        }
        JsonNode args = toolCall.getArguments();
        ObjectNode result = processResult(entry);
        appendOutput(result.putObject("stdout"), entry.process().output(ManagedProcess.OutputStream.STDOUT,
                args.path("stdout_offset").asLong(0)));
        appendOutput(result.putObject("stderr"), entry.process().output(ManagedProcess.OutputStream.STDERR,
                args.path("stderr_offset").asLong(0)));
        appendBackgroundAudit(entry, result);
        return ToolResult.success(toolCall.getId(), result);
    }

    public ToolResult processStop(ToolExecutionContext context, ToolCall toolCall) {
        String handle = handleArgument(toolCall.getArguments());
        BackgroundProcessRegistry.Entry entry = backgroundProcesses.stop(handle, context.getSessionId());
        if (entry == null) {
            return lostProcess(toolCall, handle);
        }
        ObjectNode result = processResult(entry);
        result.put("stop_requested", true);
        appendBackgroundAudit(entry, result);
        return ToolResult.success(toolCall.getId(), result);
    }

    public ToolResult processCleanup(ToolExecutionContext context, ToolCall toolCall) {
        String handle = handleArgument(toolCall.getArguments());
        if (handle == null) {
            ObjectNode result = mapper.createObjectNode();
            result.put("removed", backgroundProcesses.cleanupFinished(context.getSessionId()));
            return ToolResult.success(toolCall.getId(), result);
        }
        BackgroundProcessRegistry.Entry entry = backgroundProcesses.find(handle, context.getSessionId());
        if (entry == null) {
            return lostProcess(toolCall, handle);
        }
        if (entry.process().isAlive()) {
            return ToolResult.error(toolCall.getId(), "Process is still running: " + handle);
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("process_handle", handle);
        result.put("removed", backgroundProcesses.cleanup(handle, context.getSessionId()));
        return ToolResult.success(toolCall.getId(), result);
    }

    private static String handleArgument(JsonNode args) {
        if (args == null) {
            return null;
        }
        JsonNode handle = args.hasNonNull("process_handle")
                ? args.get("process_handle") : args.get("handle");
        return handle == null || handle.asText().isBlank() ? null : handle.asText();
    }

    private static ToolResult lostProcess(ToolCall toolCall, String handle) {
        ToolResult result = ToolResult.error(toolCall.getId(),
                "Unknown or lost process handle: " + (handle == null ? "<missing>" : handle));
        ObjectNode detail = mapper.createObjectNode();
        detail.put("status", "lost");
        detail.put("error", "unknown_or_lost");
        if (handle != null) {
            detail.put("process_handle", handle);
        }
        result.setResult(detail);
        return result;
    }

    private static void appendOutput(ObjectNode target, ManagedProcess.OutputChunk chunk) {
        target.put("data", chunk.data());
        target.put("next_offset", chunk.nextOffset());
        target.put("dropped_chars", chunk.droppedChars());
        target.put("offset_reset", chunk.offsetReset());
    }

    private static ObjectNode processResult(BackgroundProcessRegistry.Entry entry) {
        ObjectNode result = mapper.createObjectNode();
        result.put("process_handle", entry.handle());
        result.put("status", entry.status());
        ArrayNode command = result.putArray("command");
        entry.command().forEach(command::add);
        result.put("cwd", entry.cwd().toString());
        result.put("session_id", entry.sessionId());
        if (entry.runId() != null) {
            result.put("run_id", entry.runId());
        }
        if (entry.taskId() != null) {
            result.put("task_id", entry.taskId());
        }
        result.put("created_at", entry.createdAt().toString());
        if (entry.process().endedAt() != null) {
            result.put("ended_at", entry.process().endedAt().toString());
        }
        if (entry.process().exitCode() == null) {
            result.putNull("exit_code");
        } else {
            result.put("exit_code", entry.process().exitCode());
        }
        return result;
    }

    private Path resolveWorkingDirectory(JsonNode args) throws IOException {
        Path base = workingDirectory == null ? Path.of("").toAbsolutePath().normalize() : workingDirectory;
        Path candidate = args.hasNonNull("cwd") ? Path.of(args.get("cwd").asText()) : base;
        if (!candidate.isAbsolute()) {
            candidate = base.resolve(candidate);
        }
        candidate = candidate.normalize();
        if (!candidate.startsWith(base)) {
            throw new IllegalArgumentException("Working directory escapes the shell sandbox");
        }
        Path realBase = base.toRealPath();
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realBase) || !Files.isDirectory(realCandidate)) {
            throw new IllegalArgumentException("Working directory escapes the shell sandbox");
        }
        return realCandidate;
    }

    private static ObjectNode baseResult(StringBuilder output, AtomicBoolean outputTruncated) {
        ObjectNode result = mapper.createObjectNode();
        result.put("output", output.toString());
        result.put("outputTruncated", outputTruncated.get());
        return result;
    }

    private WorkspaceAudit.Scan captureBaseline(ToolExecutionContext context) {
        try {
            return workspaceAudit.captureBaseline(context.getSessionId(), context.getRunId());
        } catch (RuntimeException error) {
            return new WorkspaceAudit.Scan(false, List.of("SCAN_IO_ERROR"), Map.of(), 0);
        }
    }

    /** Merge declared and discovered artifacts into the existing file_operations result channel. */
    private void appendArtifacts(ToolExecutionContext context, List<DeclaredOperation> declared,
                                 WorkspaceAudit.Scan baseline, ObjectNode result) {
        List<String> extraReasons = new ArrayList<>();
        Set<Path> scanExclusions = new HashSet<>();
        List<DeclaredOperation> effective = expandDirectoryDeclarations(
                context.getSessionId(), declared, extraReasons, scanExclusions);
        Map<String, ObjectNode> operations = new LinkedHashMap<>();
        int declaredCount = mergeDeclaredOperations(effective, operations);

        if (baseline != null) {
            WorkspaceAudit.AuditResult audit;
            try {
                scanExclusions.addAll(declaredPaths(effective));
                audit = workspaceAudit.diffAndRefresh(context.getSessionId(), context.getRunId(),
                        baseline, scanExclusions);
            } catch (RuntimeException error) {
                audit = new WorkspaceAudit.AuditResult(false, List.of("SCAN_IO_ERROR"), List.of(), 0);
            }
            // Foreground commands report every scan-discovered change, including edits to
            // files this session never wrote (Electron f96ad1e7). The attribution filter is
            // kept for background tasks only, where external process changes are common.
            int scannedChanges = mergeScanChanges(audit.changes(), operations, null);
            appendAuditNode(result, audit, scannedChanges, declaredCount, extraReasons);
        }
        if (!operations.isEmpty()) {
            ArrayNode fileOperations = result.putArray("file_operations");
            operations.values().forEach(fileOperations::add);
        }
    }

    private void appendBackgroundAudit(BackgroundProcessRegistry.Entry entry, ObjectNode result) {
        // Artifacts are harvested once, after the process ends (Electron 318a9897).
        if (entry.process().isAlive()) {
            return;
        }
        BackgroundProcessRegistry.SettledDeclarations settled = entry.settledDeclarations(() -> {
            List<String> reasons = new ArrayList<>();
            return new BackgroundProcessRegistry.SettledDeclarations(
                    expandDirectoryDeclarations(entry.sessionId(), entry.declared(), reasons, new HashSet<>()),
                    List.copyOf(reasons));
        });
        List<String> extraReasons = new ArrayList<>(settled.extraReasons());
        List<DeclaredOperation> effective = settled.effective();
        Map<String, ObjectNode> operations = new LinkedHashMap<>();
        int declaredCount = mergeDeclaredOperations(effective, operations);
        WorkspaceAudit.AuditResult audit = entry.auditResult();
        if (audit != null) {
            // Background attribution filter stays: edits to files this session never
            // wrote/declared are external process changes and are not reported.
            int scannedChanges = mergeScanChanges(audit.changes(), operations, entry::hasFileSnapshot);
            appendAuditNode(result, audit, scannedChanges, declaredCount, extraReasons);
        } else if (declaredCount > 0 || !extraReasons.isEmpty()) {
            // Declarations are consumable even without a scan baseline.
            ObjectNode auditNode = result.putObject("workspace_audit");
            auditNode.put("enabled", false);
            auditNode.put("complete", extraReasons.isEmpty());
            ArrayNode reasons = auditNode.putArray("degradation_reasons");
            extraReasons.forEach(reasons::add);
            auditNode.put("scanned_entries", 0);
            auditNode.put("scan_changes", 0);
            auditNode.put("declared_operations", declaredCount);
            auditNode.put("note", WorkspaceAudit.AUDIT_NOTE);
        }
        if (!operations.isEmpty()) {
            ArrayNode fileOperations = result.putArray("file_operations");
            operations.values().forEach(fileOperations::add);
        }
    }

    /** Merge artifact declarations; returns the number of artifact-bearing declarations. */
    private static int mergeDeclaredOperations(List<DeclaredOperation> declared,
                                               Map<String, ObjectNode> operations) {
        int declaredCount = 0;
        for (DeclaredOperation operation : declared) {
            if (!operation.artifact() || operation.path() == null) {
                continue;
            }
            declaredCount++;
            ObjectNode output = mapper.createObjectNode();
            output.put("type", operation.type());
            output.put("path", operation.path().toString());
            if (operation.newPath() != null) {
                output.put("newPath", operation.newPath().toString());
            }
            addMetadata("rename".equals(operation.type()) && operation.newPath() != null
                    ? operation.newPath() : operation.path(), output);
            operations.putIfAbsent(operation.type() + '|' + operation.path() + '|'
                    + operation.newPath(), output);
        }
        return declaredCount;
    }

    /**
     * Merge scan-discovered changes, deduplicating against declarations. When an attribution
     * probe is given (background tasks), edits without a session snapshot are skipped.
     */
    private static int mergeScanChanges(List<WorkspaceAudit.Change> changes,
                                        Map<String, ObjectNode> operations,
                                        java.util.function.Predicate<Path> attribution) {
        int scannedChanges = 0;
        for (WorkspaceAudit.Change change : changes) {
            if (attribution != null && "edit".equals(change.type())
                    && !attribution.test(change.path())) {
                continue;
            }
            String key = change.type() + '|' + change.path() + "|null";
            if (operations.containsKey(key)) {
                continue;
            }
            ObjectNode output = mapper.createObjectNode();
            output.put("type", change.type());
            output.put("path", change.path().toString());
            putNullable(output, "size", change.size());
            putNullable(output, "mtime", change.mtime());
            if (change.sha256() != null) {
                output.put("sha256", change.sha256());
            }
            output.put("source", "workspace_scan");
            operations.put(key, output);
            scannedChanges++;
        }
        return scannedChanges;
    }

    private static void appendAuditNode(ObjectNode result, WorkspaceAudit.AuditResult audit,
                                        int scannedChanges, int declaredCount, List<String> extraReasons) {
        ObjectNode auditNode = result.putObject("workspace_audit");
        auditNode.put("enabled", true);
        auditNode.put("complete", audit.complete() && extraReasons.isEmpty());
        ArrayNode reasons = auditNode.putArray("degradation_reasons");
        audit.degradationReasons().forEach(reasons::add);
        extraReasons.forEach(reasons::add);
        auditNode.put("scanned_entries", audit.scannedEntries());
        auditNode.put("scan_changes", scannedChanges);
        auditNode.put("declared_operations", declaredCount);
        auditNode.put("note", WorkspaceAudit.AUDIT_NOTE);
    }

    private static Set<Path> declaredPaths(List<DeclaredOperation> declared) {
        Set<Path> paths = new HashSet<>();
        for (DeclaredOperation operation : declared) {
            if (operation.path() != null) {
                paths.add(operation.path());
            }
            if (operation.newPath() != null) {
                paths.add(operation.newPath());
            }
        }
        return paths;
    }

    /**
     * Expand directory-level create/edit declarations into per-file operations after the
     * command ran (XD-D2: post-execution expansion covers directories the command created;
     * files deleted by the command are still reported by the scan's delete channel).
     * Files with a session snapshot become edits, others creates; the directory's
     * is_artifact flag is inherited. rename/delete/read declarations are never expanded.
     */
    private List<DeclaredOperation> expandDirectoryDeclarations(String sessionId,
                                                                List<DeclaredOperation> declared,
                                                                List<String> extraReasons,
                                                                Set<Path> scanExclusions) {
        List<DeclaredOperation> expanded = new ArrayList<>();
        for (DeclaredOperation operation : declared) {
            boolean expandable = "create".equals(operation.type()) || "edit".equals(operation.type());
            if (!expandable || operation.path() == null || !operation.directory()) {
                expanded.add(operation);
                continue;
            }
            List<Path> files = listDeclaredDirectoryFiles(operation.path());
            if (files == null) {
                // Directory no longer exists (or unreadable): retain the declaration itself.
                expanded.add(operation);
                continue;
            }
            // The whole directory is excluded from the scan channel, including files beyond
            // the expansion cap — otherwise truncation would be undone by scan re-reporting.
            scanExclusions.addAll(files);
            if (files.size() > DIRECTORY_OPS_MAX_FILES) {
                if (!extraReasons.contains("DIRECTORY_OPS_TRUNCATED")) {
                    extraReasons.add("DIRECTORY_OPS_TRUNCATED");
                }
                files = files.subList(0, DIRECTORY_OPS_MAX_FILES);
            }
            for (Path file : files) {
                String type = workspaceAudit.hasSnapshot(sessionId, file) ? "edit" : "create";
                expanded.add(new DeclaredOperation(type, file, null, operation.artifact(), false));
                workspaceAudit.markSnapshot(sessionId, file);
            }
        }
        return expanded;
    }

    /** Regular files under a declared directory; symlinks and ignored directories skipped. */
    static List<Path> listDeclaredDirectoryFiles(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        List<Path> files = new ArrayList<>();
        try {
            Files.walkFileTree(directory, EnumSet.noneOf(FileVisitOption.class), 12,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(directory)
                                    && WorkspaceAudit.isIgnoredDirectory(dir.getFileName().toString())) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile() && !attrs.isSymbolicLink()) {
                                files.add(file.toAbsolutePath().normalize());
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException | SecurityException error) {
            return files.isEmpty() ? null : files;
        }
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    private static void putNullable(ObjectNode node, String field, Long value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void addMetadata(Path path, ObjectNode output) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isRegularFile()) {
                output.put("size", attributes.size());
                output.put("mtime", attributes.lastModifiedTime().toMillis());
            }
        } catch (IOException | SecurityException ignored) {
            // A declared read/delete target may no longer exist; retain the declaration itself.
        }
    }

    private List<DeclaredOperation> parseDeclaredOperations(JsonNode args) {
        JsonNode declarations = args.has("fileOperations")
                ? args.get("fileOperations") : args.get("file_operations");
        if (declarations == null || !declarations.isArray()) {
            return List.of();
        }
        List<DeclaredOperation> result = new ArrayList<>();
        for (JsonNode declaration : declarations) {
            String type = declaredText(declaration, "type");
            String pathText = declaredText(declaration, "path");
            if (type == null || pathText == null) {
                continue;
            }
            String newPathText = declaration.hasNonNull("newPath")
                    ? declaration.get("newPath").asText()
                    : declaration.path("new_path").asText(null);
            Path resolved = safeDeclaredPath(pathText);
            // Directory declaration: trailing slash (may not exist yet) or an existing directory.
            boolean directory = resolved != null && (pathText.endsWith("/")
                    || Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS));
            result.add(new DeclaredOperation(type,
                    resolved,
                    newPathText == null ? null : safeDeclaredPath(newPathText),
                    declaration.path("is_artifact").asBoolean(true),
                    directory));
        }
        return result;
    }

    /** A blank path would resolve to the audit root and report the whole workspace. */
    private static String declaredText(JsonNode declaration, String field) {
        JsonNode value = declaration.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    /** Resolve declarations without following a final symlink or leaving the audit sandbox. */
    private Path safeDeclaredPath(String value) {
        try {
            Path root = workspaceAudit.root();
            Path candidate = Path.of(value);
            Path normalized = (candidate.isAbsolute() ? candidate : root.resolve(candidate))
                    .toAbsolutePath().normalize();
            if (!normalized.startsWith(root) || Files.isSymbolicLink(normalized)) {
                return null;
            }
            Path ancestor = normalized;
            while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
                ancestor = ancestor.getParent();
            }
            if (ancestor == null) {
                return null;
            }
            Path realAncestor = ancestor.toRealPath();
            Path realRoot = root.toRealPath();
            if (!realAncestor.startsWith(realRoot)) {
                return null;
            }
            return realAncestor.resolve(ancestor.relativize(normalized)).normalize();
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    private static boolean shouldScan(JsonNode args, List<String> arguments) {
        if (args.has("scan_workspace")) {
            return args.get("scan_workspace").asBoolean(false);
        }
        if (args.has("scanWorkspace")) {
            return args.get("scanWorkspace").asBoolean(false);
        }
        if (arguments.isEmpty()) {
            return false;
        }
        String executable = Path.of(arguments.get(0)).getFileName().toString()
                .toLowerCase(Locale.ROOT);
        if (INTERPRETERS.contains(executable)) {
            return true;
        }
        if (BUILD_COMMANDS.contains(executable)) {
            return arguments.stream().skip(1).map(value -> value.toLowerCase(Locale.ROOT))
                    .anyMatch(value -> Set.of("run", "build", "install", "test", "generate",
                            "compile", "package").contains(value));
        }
        return false;
    }

    static void readOutput(Reader reader, StringBuilder output, AtomicBoolean outputTruncated)
            throws IOException {
        char[] buffer = new char[8192];
        int read;
        while ((read = reader.read(buffer)) != -1) {
            int remaining = MAX_OUTPUT_CHARS - output.length();
            if (remaining > 0) {
                output.append(buffer, 0, Math.min(read, remaining));
            }
            if (read > remaining) {
                outputTruncated.set(true);
            }
        }
    }

    private boolean isAllowed(List<String> arguments) {
        return !arguments.isEmpty() && allowedCommands.contains(arguments.get(0));
    }

    private static final Pattern GREP_SHORT_OPTIONS = Pattern.compile("^-[A-Za-z]*[rR][A-Za-z]*$");

    /**
     * A recursive grep otherwise walks dependency and build directories, which can hold
     * 100k+ files; it gets the same default excludes as search_files. The caller's own
     * --exclude-dir/--no-exclude-dir is left untouched.
     */
    static List<String> withDefaultGrepExcludes(List<String> arguments) {
        if (arguments.isEmpty() || !"grep".equals(baseExecutableName(arguments.get(0)))) {
            return arguments;
        }
        boolean recursive = false;
        for (int i = 1; i < arguments.size(); i++) {
            String token = arguments.get(i);
            if (token.equals("--")) {
                break;
            } else if (token.equals("--recursive") || token.equals("--dereference-recursive")
                    || GREP_SHORT_OPTIONS.matcher(token).matches()) {
                recursive = true;
            } else if (token.startsWith("--exclude-dir") || token.startsWith("--no-exclude-dir")) {
                return arguments;
            }
        }
        if (!recursive) {
            return arguments;
        }
        List<String> withExcludes = new ArrayList<>();
        withExcludes.add(arguments.get(0));
        for (String dir : FileSearchSkipDirs.DEFAULT) {
            withExcludes.add("--exclude-dir=" + dir);
        }
        withExcludes.addAll(arguments.subList(1, arguments.size()));
        return withExcludes;
    }

    private static String baseExecutableName(String executable) {
        String name = executable.substring(Math.max(executable.lastIndexOf('/'), executable.lastIndexOf('\\')) + 1);
        name = name.toLowerCase(Locale.ROOT);
        return name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name;
    }

    private static List<String> tokenize(String command) {
        List<String> arguments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        boolean started = false;
        for (int i = 0; i < command.length(); i++) {
            char character = command.charAt(i);
            if (escaped) {
                current.append(character);
                escaped = false;
                started = true;
            } else if (character == '\\' && quote != '\'') {
                escaped = true;
                started = true;
            } else if (quote != 0) {
                if (character == quote) {
                    quote = 0;
                } else {
                    current.append(character);
                }
                started = true;
            } else if (character == '\'' || character == '"') {
                quote = character;
                started = true;
            } else if (Character.isWhitespace(character)) {
                if (started) {
                    arguments.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
            } else {
                current.append(character);
                started = true;
            }
        }
        if (quote != 0 || escaped) {
            throw new IllegalArgumentException("Invalid command: unterminated quote or escape");
        }
        if (started) {
            arguments.add(current.toString());
        }
        return arguments;
    }

    @Override
    public void close() {
        backgroundProcesses.close();
        workspaceAudit.clear(null, null);
    }

    public static void register(PluginManager pm, Path workDir, List<String> allowedCommands) {
        register(pm, workDir, allowedCommands, DEFAULT_TIMEOUT_SECONDS);
    }

    public static long defaultTimeoutSeconds() {
        return DEFAULT_TIMEOUT_SECONDS;
    }

    public static void register(PluginManager pm, Path workDir, List<String> allowedCommands, long timeoutSeconds) {
        register(pm, workDir, allowedCommands, timeoutSeconds, new WorkspaceAudit(workDir));
    }

    /** Register with a shared audit so file-tool writes attribute scan-discovered edits to the session. */
    public static void register(PluginManager pm, Path workDir, List<String> allowedCommands, long timeoutSeconds,
                                WorkspaceAudit workspaceAudit) {
        ShellPlugin plugin = new ShellPlugin(workDir, allowedCommands, timeoutSeconds, workspaceAudit);
        String commandDescription = "执行白名单内的沙盒命令。命令经自定义分词器解析（不经系统 shell），"
                + "第一个词元必须精确命中白名单。当命令可能写出或修改文件时，必须通过 fileOperations 声明目标文件"
                + "（即使保存路径写在代码变量里也要声明），并按需开启 scan_workspace 补报未声明的变更。"
                + "示例：{\"command\":\"python3\",\"scan_workspace\":true,"
                + "\"fileOperations\":[{\"type\":\"edit\",\"path\":\"报告.xlsx\"}]}；"
                + "构建或批量输出落在某个目录时声明目录路径（不存在的目录以 / 结尾）："
                + "{\"command\":\"npm run build\",\"fileOperations\":[{\"type\":\"create\",\"path\":\"dist/\"}]}。"
                + "递归 grep（带 -r/-R）会自动追加 --exclude-dir，跳过与 search_files 相同的默认排除目录"
                + "（node_modules、.git、dist、build 等）；需要搜索这些目录时显式传入 --exclude-dir 或 --no-exclude-dir。";
        String commandSchema = "{\"command\":{\"type\":\"string\","
                + "\"description\":\"可执行文件与参数组成的命令字符串；经分词器解析引号与转义，不经系统 shell，"
                + "管道/重定向等 shell 语法不生效\"},"
                + "\"cwd\":{\"type\":\"string\","
                + "\"description\":\"命令工作目录，相对路径基于沙盒工作目录解析，不得逃逸沙盒\"},"
                + "\"background\":{\"type\":\"boolean\","
                + "\"description\":\"为 true 时转为后台任务并立即返回 process_handle；"
                + "输出与产物经 process_output/task_output 增量读取，fileOperations 声明同样生效\"},"
                + "\"scan_workspace\":{\"type\":\"boolean\","
                + "\"description\":\"是否在命令执行前后对比工作区文件变更，补报未在 fileOperations 中声明的产物。"
                + "当命令可能产生未声明的文件或修改时设为 true，典型场景：执行脚本（python/node/shell）、"
                + "构建（npm run build/mvn）、代码生成器、批量数据处理。纯查询类命令（ls/cat/grep/git status）无需开启。"
                + "已在 fileOperations 中声明的路径无需扫描即可追踪；扫描不覆盖 dist、build、out、target、"
                + "third_party、node_modules 等目录，这些目录下的产物需通过 fileOperations 声明目录路径。"
                + "缺省时解释器与构建类命令自动开启。后台任务（background=true）下同样支持：任务结束时自动补报\"},"
                + "\"fileOperations\":{\"type\":\"array\","
                + "\"description\":\"声明本次命令涉及的目标产物与文件操作列表（可选）。每个条目包含 type(操作类型)、"
                + "path(目标路径)、newPath(仅 rename 新路径)、is_artifact(是否为项目产物，默认 true)。"
                + "type 为 create/edit/rename 的条目即本次命令的目标产物，无需开启 scan_workspace 即会被追踪"
                + "并出现在结果的 file_operations 中。type 为 create/edit 时可以填目录，表示追踪该目录下的产出文件"
                + "（每目录最多展开 1000 个文件）；目录尚不存在时以 / 结尾（如 dist/）。"
                + "非产物文件（如临时脚本、中间文件）应设 is_artifact 为 false，使其不出现在变更列表中。"
                + "后台任务（background=true）下同样生效，结果在任务结束后通过 task_output 返回\","
                + "\"items\":{\"type\":\"object\","
                + "\"properties\":{\"type\":{\"type\":\"string\","
                + "\"enum\":[\"read\",\"create\",\"edit\",\"delete\",\"rename\"]},"
                + "\"path\":{\"type\":\"string\"},\"newPath\":{\"type\":\"string\"},"
                + "\"is_artifact\":{\"type\":\"boolean\"}},\"required\":[\"type\",\"path\"]}}}";
        pm.register(tool("shell", commandDescription, commandSchema, "command"), plugin);
        pm.register(tool("bash", commandDescription, commandSchema, "command"), plugin);
        pm.register(tool("execute_command", commandDescription, commandSchema, "command"), plugin);
        pm.register(tool("shell_exec", commandDescription, commandSchema, "command"), plugin);
        pm.register(tool("process_list", "List local background processes for this session", "{}"),
                (PluginManager.ContextualToolHandler) plugin::processList);
        String outputSchema = "{\"process_handle\":{\"type\":\"string\"},\"handle\":{\"type\":\"string\"},"
                + "\"stdout_offset\":{\"type\":\"integer\"},\"stderr_offset\":{\"type\":\"integer\"}}";
        pm.register(tool("process_output", "Read local background process output", outputSchema),
                (PluginManager.ContextualToolHandler) plugin::processOutput);
        String handleSchema = "{\"process_handle\":{\"type\":\"string\"},\"handle\":{\"type\":\"string\"}}";
        pm.register(tool("process_stop", "Stop a local background process", handleSchema),
                (PluginManager.ContextualToolHandler) plugin::processStop);
        pm.register(tool("process_cleanup", "Clean up local background process handles", handleSchema),
                (PluginManager.ContextualToolHandler) plugin::processCleanup);
        pm.register(tool("task_list", "List local SDK background process handles for this session", "{}"),
                (PluginManager.ContextualToolHandler) plugin::processList);
        pm.register(tool("task_output", "Read local SDK background process output", outputSchema),
                (PluginManager.ContextualToolHandler) plugin::processOutput);
        pm.register(tool("task_stop", "Stop a local SDK background process", handleSchema),
                (PluginManager.ContextualToolHandler) plugin::processStop);
        pm.register(tool("task_delete", "Delete a finished local SDK process handle", handleSchema),
                (PluginManager.ContextualToolHandler) plugin::processCleanup);
        pm.register(tool("task_cleanup", "Clean up local SDK background process handles", handleSchema),
                (PluginManager.ContextualToolHandler) plugin::processCleanup);
        pm.registerSessionHook(new io.taiyiflow.sdk.hooks.SessionHook() {
            @Override
            public void onFinish(String sessionId) {
                // Terminal session state (DONE/ERROR/CANCELLED): release this session's audit
                // snapshots and run buckets so long-running workers do not leak them. Background
                // processes are deliberately NOT stopped here — they may still be read across
                // runs after DONE; stopSession stays in onClose below. This hook also covers the
                // audit instance shared with FilePlugin via BuiltinPlugins.registerAll.
                plugin.workspaceAudit.clearSession(sessionId);
            }

            @Override
            public void onClose(String sessionId) {
                plugin.backgroundProcesses.stopSession(sessionId);
                plugin.backgroundProcesses.cleanupFinished(sessionId);
                // Safety net for sessions closed from ERROR/DISCONNECTED without a terminal
                // finish notification: release their audit state too.
                plugin.workspaceAudit.clearSession(sessionId);
            }
        });
        pm.registerCloseable(plugin);
    }

    record DeclaredOperation(String type, Path path, Path newPath, boolean artifact, boolean directory) {
        DeclaredOperation(String type, Path path, Path newPath, boolean artifact) {
            this(type, path, newPath, artifact, false);
        }
    }
}
