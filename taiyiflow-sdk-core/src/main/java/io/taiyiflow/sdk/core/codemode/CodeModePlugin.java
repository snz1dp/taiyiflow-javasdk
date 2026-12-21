package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/** Registers {@code run_code}: a JavaScript function body run by the embedded GraalJS engine. */
public final class CodeModePlugin {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CodeModePlugin.class);

    private final CodeModeToolClient client;
    private final java.util.function.Supplier<Map<String, List<JsonNode>>> clientToolGroups;

    public CodeModePlugin(CodeModeToolClient client,
                          java.util.function.Supplier<Map<String, List<JsonNode>>> clientToolGroups) {
        this.client = Objects.requireNonNull(client, "client");
        this.clientToolGroups = Objects.requireNonNull(clientToolGroups, "clientToolGroups");
    }

    /** Handler only: the definition joins the supply when code mode is on. */
    public static void register(PluginManager plugins, CodeModeToolClient client,
                                java.util.function.Supplier<Map<String, List<JsonNode>>> clientToolGroups) {
        CodeModePlugin plugin = new CodeModePlugin(client, clientToolGroups);
        plugins.register(CodeMode.RUN_CODE_TOOL_NAME, new PluginManager.ContextualToolHandler() {
            @Override
            public ToolResult execute(ToolExecutionContext context, ToolCall toolCall) throws Exception {
                return plugin.runCode(toolCall, context);
            }
        });
    }

    ToolResult runCode(ToolCall call, ToolExecutionContext context) {
        if (context.getSubCallDispatcher() == null) {
            return ToolResult.error(call.getId(), "当前配置未启用代码模式");
        }
        JsonNode argsNode = call.getArguments();
        String code = argsNode == null ? ""
                : argsNode.path("code").asText(argsNode.path("script").asText(""));
        if (code.isBlank()) {
            return ToolResult.error(call.getId(), "run_code 缺少 code");
        }
        if (code.getBytes(StandardCharsets.UTF_8).length > CodeMode.MAX_SCRIPT_BYTES) {
            return ToolResult.error(call.getId(), "run_code 脚本超过 " + CodeMode.MAX_SCRIPT_BYTES + " 字节限制");
        }
        double requested = CodeMode.DEFAULT_TIMEOUT_SECONDS;
        if (argsNode != null && argsNode.hasNonNull("timeout")) {
            double value = argsNode.get("timeout").asDouble(Double.NaN);
            if (!Double.isNaN(value) && value > 0) {
                requested = value;
            }
        }
        long configuredMillis = (long) (Math.max(1, Math.min(requested, 600)) * 1000.0);
        long budgetMillis = CodeMode.computeTimeoutMillis(call.getTimeoutSeconds(), configuredMillis);
        ScriptSession session = new ScriptSession(this, context, call);
        try (ExecutorService worker = Executors.newFixedThreadPool(CodeMode.MAX_PARALLEL_CALLS)) {
            JsonNode value = CodeModeScriptRunner.run(code, session, worker,
                    System.nanoTime() + budgetMillis * 1_000_000L,
                    () -> context.getCancellation().isCancellationRequested());
            session.report();
            return ToolResult.success(call.getId(), CodeMode.normalizeResult(value));
        } catch (CodeModeException e) {
            session.report();
            return ToolResult.error(call.getId(), e.getMessage());
        } catch (Exception e) {
            session.report();
            return ToolResult.error(call.getId(), "代码模式脚本执行失败： " + scriptMessage(e));
        }
    }

    private static String scriptMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /** One script run: call cap, parallel gate, sub-call recording and the sub-call report. */
    static final class ScriptSession implements CodeModeScriptRunner.Host {
        private final CodeModePlugin plugin;
        private final ToolExecutionContext context;
        private final ToolCall call;
        private final AtomicInteger count = new AtomicInteger();
        private final Semaphore gate = new Semaphore(CodeMode.MAX_PARALLEL_CALLS);
        private final List<ObjectNode> subCalls = new ArrayList<>();

        ScriptSession(CodeModePlugin plugin, ToolExecutionContext context, ToolCall call) {
            this.plugin = plugin;
            this.context = context;
            this.call = call;
        }

        @Override
        public Object call(String name, Map<String, Object> args) throws Exception {
            String tool = name == null ? "" : name.trim();
            boolean serverCall = CodeMode.isServerTool(tool);
            long started = System.nanoTime();
            String subCallId = UUID.randomUUID().toString();
            try {
                gate.acquire();
                try {
                    if (count.incrementAndGet() > CodeMode.MAX_CALLS) {
                        throw new IllegalStateException("代码模式脚本工具调用超过 "
                                + CodeMode.MAX_CALLS + " 次限制");
                    }
                    return invoke(tool, args, subCallId);
                } finally {
                    gate.release();
                }
            } catch (Exception e) {
                if (!serverCall) {
                    // Server tools are not listed in the report; local failures are, including
                    // cap and forbidden-tool rejections that never reached a handler.
                    record(tool, subCallId, args, "error", CodeMode.clipError(scriptMessage(e)), started);
                }
                throw e;
            }
        }

        List<ObjectNode> subCalls() {
            return subCalls;
        }

        /** Reports local sub-calls to the server; failures are logged and never fail the run. */
        void report() {
            List<ObjectNode> snapshot;
            synchronized (this) {
                snapshot = new ArrayList<>(subCalls);
            }
            if (snapshot.isEmpty()) {
                return;
            }
            try {
                plugin.client.reportSubCalls(CodeModeToolClient.reportPayload(context.getFlowId(),
                        context.getSessionId(), context.getRunId(), call.getId(), snapshot));
            } catch (Exception e) {
                log.warn("代码模式子调用上报失败: {}", e.getMessage());
            }
        }

        private Object invoke(String tool, Map<String, Object> args, String subCallId) throws Exception {
            long started = System.nanoTime();
            if (tool.isEmpty()) {
                throw new IllegalStateException("call 缺少工具名");
            }
            if (CodeMode.isForbiddenTool(tool)) {
                throw new IllegalStateException("代码模式脚本禁止调用对话控制工具: " + tool);
            }
            if (CodeMode.isServerTool(tool)) {
                return plugin.client.call(context.getFlowId(), context.getSessionId(),
                        context.getRunId(), call.getId(), subCallId, tool,
                        CodeModeScriptRunner.MAPPER.valueToTree(args));
            }
            Object value = dispatchLocal(tool, args);
            record(tool, subCallId, args, "success", null, started);
            return value;
        }

        private Object dispatchLocal(String tool, Map<String, Object> args) {
            String handlerName = handlerName(tool);
            ToolCall sub = new ToolCall(UUID.randomUUID().toString(), handlerName,
                    CodeModeScriptRunner.MAPPER.valueToTree(args));
            sub.setFlowId(context.getFlowId());
            sub.setSessionId(context.getSessionId());
            sub.setRunId(context.getRunId());
            ToolResult result = context.getSubCallDispatcher().dispatch(sub);
            if (!result.isSuccess()) {
                throw new IllegalStateException(result.getError() == null ? "工具调用失败" : result.getError());
            }
            return result.getResult();
        }

        private String handlerName(String tool) {
            if (tool.startsWith("c_local_")) {
                String local = tool.substring("c_local_".length());
                if (local.isEmpty() || local.contains("-")) {
                    throw new IllegalStateException("本机工具名无效: " + tool);
                }
                return local;
            }
            if (tool.contains("-")) {
                throw new IllegalStateException("本机工具名无效: " + tool);
            }
            if (tool.startsWith("c_")) {
                for (Map.Entry<String, List<JsonNode>> entry : plugin.clientToolGroups.get().entrySet()) {
                    for (JsonNode definition : entry.getValue()) {
                        if (CodeMode.scriptToolName(entry.getKey(), definition.path("name").asText(""))
                                .equals(tool)) {
                            return tool;
                        }
                    }
                }
                throw new IllegalStateException("未知的代码模式客户端工具: " + tool);
            }
            return tool;
        }

        private synchronized void record(String tool, String subCallId, Map<String, Object> args,
                                         String status, String error, long started) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("sub_call_id", subCallId);
            node.put("name", tool);
            node.set("arguments", CodeMode.summarizeReportArgs(
                    CodeModeScriptRunner.MAPPER.valueToTree(args)));
            node.put("status", status);
            if (error != null) {
                node.put("error", error);
            }
            node.put("duration_ms", (System.nanoTime() - started) / 1_000_000);
            subCalls.add(node);
        }
    }
}
