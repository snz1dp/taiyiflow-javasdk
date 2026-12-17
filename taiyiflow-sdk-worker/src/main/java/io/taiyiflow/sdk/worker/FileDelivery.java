package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.hooks.ToolExecutionHook;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolDefinition;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Collects files produced by a dispatched task and uploads them to its session (D6). Tool
 * results that report a written file and explicit {@code deliver_file} calls feed the same
 * per-session ledger, which dedupes by local path.
 */
public final class FileDelivery implements ToolExecutionHook {
    public static final int MAX_DELIVERED_FILES = 10;
    public static final String DELIVER_FILE_TOOL = "deliver_file";
    public static final String DELIVER_FILE_DESCRIPTION =
            "Deliver workspace files to the user who dispatched the task. Call it whenever the "
            + "user asks for a file to be sent to them; each file is uploaded immediately.";
    public static final String DELIVER_PROMPT_HINT = "需要交给用户的文件，请调用 deliver_file 工具发送给用户。";

    @FunctionalInterface
    public interface FileUploader {
        String upload(String flowId, String sessionId, Path file) throws Exception;
    }

    private static final Logger log = LoggerFactory.getLogger(FileDelivery.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LOCAL_PREFIX = "c_local_";
    private static final Set<String> RUN_FLAGS = Set.of("reasoning", "internet_search");
    private static final Set<String> RUN_TEXTS = Set.of("thinking_effort", "model");
    private static final Set<String> RUN_LISTS = Set.of("knowledge_scopes", "knowledge_docs");

    private record DeliveredFile(Path path, long size, String remotePath) {
    }

    private static final class TaskFiles {
        private final String sessionId;
        private final String flowId;
        private final Path workspace;
        private final Map<Path, DeliveredFile> files = new LinkedHashMap<>();

        private TaskFiles(String sessionId, String flowId, Path workspace) {
            this.sessionId = sessionId;
            this.flowId = flowId;
            this.workspace = workspace;
        }
    }

    private final FileUploader upload;
    private final Map<String, TaskFiles> tasks = new ConcurrentHashMap<>();

    public FileDelivery(FileUploader upload) {
        this.upload = upload;
    }

    public void begin(String sessionId, String flowId, Path workspace) {
        if (sessionId != null && !sessionId.isBlank()) {
            tasks.put(sessionId, new TaskFiles(sessionId, flowId, workspace));
        }
    }

    public void discard(String sessionId) {
        tasks.remove(sessionId);
    }

    @Override
    public ToolResult after(String sessionId, ToolCall toolCall, ToolResult result) {
        if (result == null || !result.isSuccess() || result.getResult() == null) {
            return result;
        }
        TaskFiles task = sessionId == null ? null : tasks.get(sessionId);
        if (task != null) {
            synchronized (task) {
                collect(task, toolCall == null ? "" : toolCall.getName(), result.getResult());
            }
        }
        return result;
    }

    private static void collect(TaskFiles task, String toolName, JsonNode data) {
        String name = toolName.startsWith(LOCAL_PREFIX) ? toolName.substring(LOCAL_PREFIX.length()) : toolName;
        JsonNode path = data.get("path");
        boolean written = ("write_file".equals(name) && data.path("written").asBoolean(false))
                || ("file_edit".equals(name) && "applied".equals(data.path("status").asText())
                        && data.path("changed").asBoolean(false));
        if (written || name.endsWith("screenshot")) {
            record(task, path);
        }
        JsonNode uploaded = data.get("uploaded_files");
        if (uploaded != null && uploaded.isArray()) {
            for (JsonNode item : uploaded) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                DeliveredFile record = record(task, item.get("local_path"));
                String remotePath = item.path("remote_path").asText("");
                if (record != null && !remotePath.isBlank()) {
                    task.files.put(record.path(), new DeliveredFile(record.path(), record.size(), remotePath));
                }
            }
        }
    }

    private static DeliveredFile record(TaskFiles task, JsonNode rawPath) {
        if (rawPath == null || !rawPath.isTextual() || rawPath.asText().isBlank()) {
            return null;
        }
        Path path;
        try {
            String candidate = rawPath.asText().trim();
            Path lexical = Path.of(candidate).isAbsolute() ? Path.of(candidate) : task.workspace.resolve(candidate);
            path = lexical.toRealPath();
        } catch (IOException | InvalidPathException exception) {
            return null;
        }
        Path workspace;
        try {
            workspace = task.workspace.toRealPath();
        } catch (IOException exception) {
            return null;
        }
        if (!path.startsWith(workspace) || path.equals(workspace)) {
            return null;
        }
        DeliveredFile existing = task.files.get(path);
        if (existing != null) {
            return existing;
        }
        if (!Files.isRegularFile(path)) {
            return null;
        }
        if (task.files.size() >= MAX_DELIVERED_FILES) {
            log.info("Task file delivery cap ({}) reached; {} is not delivered", MAX_DELIVERED_FILES, path);
            return null;
        }
        try {
            DeliveredFile created = new DeliveredFile(path, Files.size(path), null);
            task.files.put(path, created);
            return created;
        } catch (java.io.IOException exception) {
            return null;
        }
    }

    public void register(PluginManager plugins) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ObjectNode paths = properties.putObject("paths");
        paths.put("type", "array");
        paths.putObject("items").put("type", "string");
        paths.put("description", "Workspace file paths (relative or absolute) to deliver");
        schema.putArray("required").add("paths");
        plugins.register(new ToolDefinition(DELIVER_FILE_TOOL, DELIVER_FILE_DESCRIPTION, schema),
                (PluginManager.ContextualToolHandler) this::deliver);
    }

    private ToolResult deliver(ToolExecutionContext context, ToolCall call) {
        JsonNode raw = call.getArguments() == null ? null : call.getArguments().get("paths");
        List<String> paths = new ArrayList<>();
        if (raw != null && raw.isArray()) {
            raw.forEach(item -> paths.add(item.isTextual() ? item.asText() : null));
        } else if (raw != null && raw.isTextual()) {
            paths.add(raw.asText());
        }
        if (paths.isEmpty() || paths.stream().anyMatch(path -> path == null || path.isBlank())) {
            return ToolResult.error(call.getId(), "Missing or invalid 'paths' argument");
        }
        String sessionId = context.getSessionId();
        TaskFiles task = sessionId == null ? null : tasks.get(sessionId);
        if (task == null) {
            if (context.getWorkspace() == null || context.getFlowId() == null) {
                return ToolResult.error(call.getId(), "deliver_file requires a session workspace");
            }
            task = new TaskFiles(sessionId, context.getFlowId(), context.getWorkspace());
        }
        synchronized (task) {
            ObjectNode result = MAPPER.createObjectNode();
            ArrayNode delivered = result.putArray("delivered");
            ArrayNode failed = null;
            for (String rawPath : paths) {
                DeliveredFile record = record(task, MAPPER.getNodeFactory().textNode(rawPath));
                String error = null;
                if (record == null) {
                    error = "File is missing or the delivery limit is reached";
                } else {
                    try {
                        delivered.add(entry(record, ensureUploaded(task, record)));
                    } catch (Exception exception) {
                        log.warn("deliver_file upload failed for {}", record.path().getFileName(), exception);
                        error = String.valueOf(exception.getMessage());
                    }
                }
                if (error != null) {
                    if (failed == null) {
                        failed = result.putArray("failed");
                    }
                    failed.addObject().put("path", rawPath).put("error", error);
                }
            }
            return ToolResult.success(call.getId(), result);
        }
    }

    private String ensureUploaded(TaskFiles task, DeliveredFile record) throws Exception {
        if (record.remotePath() != null) {
            return record.remotePath();
        }
        String remotePath = upload.upload(task.flowId, task.sessionId, record.path);
        task.files.put(record.path(), new DeliveredFile(record.path(), Files.size(record.path()), remotePath));
        return remotePath;
    }

    private static ObjectNode entry(DeliveredFile record, String remotePath) throws Exception {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("file_path", remotePath);
        entry.put("name", record.path().getFileName().toString());
        entry.put("size", Files.size(record.path()));
        return entry;
    }

    /** Uploads the files collected so far; a failure drops the file, never the task. */
    public ArrayNode flush(String sessionId) {
        TaskFiles task = tasks.remove(sessionId);
        ArrayNode files = MAPPER.createArrayNode();
        if (task == null) {
            return files;
        }
        synchronized (task) {
            Iterator<DeliveredFile> iterator = task.files.values().iterator();
            while (iterator.hasNext()) {
                DeliveredFile record = iterator.next();
                try {
                    files.add(entry(record, ensureUploaded(task, record)));
                } catch (Exception exception) {
                    log.warn("Task output upload failed for {}", record.path().getFileName(), exception);
                    iterator.remove();
                }
            }
        }
        return files;
    }

    /**
     * Normalized dispatch run options: the six dialog option keys read from the top level of the
     * dispatch command (other dispatch fields are ignored); invalid values are dropped rather
     * than failing the task.
     */
    public static Map<String, JsonNode> runOptions(JsonNode value) {
        Map<String, JsonNode> options = new LinkedHashMap<>();
        if (value == null || !value.isObject()) {
            return options;
        }
        value.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode item = entry.getValue();
            if (RUN_FLAGS.contains(key) && item.isBoolean()) {
                options.put(key, item);
            } else if (RUN_TEXTS.contains(key) && item.isTextual() && !item.asText().isBlank()
                    // A custom model may need the user's desktop tunnel; a background Worker has no
                    // client network, so it keeps the default model instead.
                    && !("model".equals(key) && item.asText().trim().startsWith("custom:"))) {
                options.put(key, MAPPER.getNodeFactory().textNode(item.asText().trim()));
            } else if (RUN_LISTS.contains(key) && item.isArray() && !item.isEmpty()
                    && allText(item)) {
                options.put(key, item.deepCopy());
            }
        });
        return options;
    }

    private static boolean allText(JsonNode array) {
        for (JsonNode item : array) {
            if (!item.isTextual() || item.asText().isBlank()) {
                return false;
            }
        }
        return true;
    }
}
