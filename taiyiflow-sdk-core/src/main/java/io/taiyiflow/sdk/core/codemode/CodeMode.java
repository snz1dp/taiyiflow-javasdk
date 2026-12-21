package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Code mode (代码编排): the {@code run_code} tool contract shared with the other SDKs.
 *
 * <p>Code mode is client-side only: the model writes one JavaScript function body and the
 * SDK runs it; every {@code call(name, args)} inside the script is dispatched back through
 * the SDK's tool chain. This class holds the wire-level pieces (tool definition, supply
 * filtering, instruction layer, result caps); the script engine lives in
 * {@link CodeModeScriptRunner}.</p>
 */
public final class CodeMode {
    public static final String RUN_CODE_TOOL_NAME = "run_code";
    public static final String LOCAL_TOOL_SERVER = "local";
    public static final int MAX_CALLS = 200;
    public static final int MAX_PARALLEL_CALLS = 3;
    public static final int DEFAULT_TIMEOUT_SECONDS = 600;
    public static final int MAX_SCRIPT_BYTES = 128 * 1024;
    public static final int MAX_RESULT_BYTES = 64 * 1024;
    public static final int REPORT_ARGS_LIMIT = 4000;
    public static final int REPORT_ERROR_LIMIT = 2000;
    public static final int LAYER_PRIORITY = 14;

    private static final Set<String> CONTROL_TOOLS = Set.of(
            "run_code", "ask_user", "run_subtask", "switch_to_agent", "request_user_action");
    private static final String LAYER_HEADER = "[Instructions from code-mode (code_mode, priority 14)]\n";

    static final String RUN_CODE_DESCRIPTION =
            "执行一段 JavaScript 脚本编排客户端与服务端工具。脚本内使用 await call(name, args)，"
            + "可用 Promise.all 并行；文件助手 read/glob/grep/write/edit 与 Shell 助手 $ 均为异步。"
            + "最多 200 次调用、同时最多 3 个工具调用，默认 10 分钟超时。";

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private CodeMode() {
    }

    public static boolean isDirectToolName(String name) {
        return name != null && (CONTROL_TOOLS.contains(name) || name.startsWith("schedule_"));
    }

    /** The tool definition advertised to the model when code mode is on. */
    public static ObjectNode toolDefinition() {
        ObjectNode schema = JSON.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("code").put("type", "string")
                .put("description", "脚本函数体，使用 return 返回必要结果。");
        properties.putObject("timeout").put("type", "integer").put("minimum", 1).put("maximum", 600)
                .put("description", "可选超时秒数，默认 600。");
        schema.set("required", JSON.arrayNode().add("code"));
        schema.put("additionalProperties", false);

        ObjectNode definition = JSON.objectNode();
        definition.put("name", RUN_CODE_TOOL_NAME);
        definition.put("description", RUN_CODE_DESCRIPTION);
        definition.put("waiting_for_response", true);
        definition.set("input_schema", schema);
        return definition;
    }

    /**
     * Keeps only the direct-call tools of the local group: run_code and the conversation
     * control tools. Everything else moves behind run_code.
     */
    public static ObjectNode filterDirectTools(ObjectNode clientMcpServers) {
        ObjectNode filtered = JSON.objectNode();
        if (clientMcpServers == null) {
            return filtered;
        }
        for (JsonNode tool : tools(clientMcpServers.get(LOCAL_TOOL_SERVER))) {
            String name = toolName(tool);
            if (isDirectToolName(name)) {
                filtered.withArray(LOCAL_TOOL_SERVER).add(tool.deepCopy());
            }
        }
        return filtered;
    }

    /** Script-callable name of a tool: {@code c_local_{tool}} or {@code c_{server}_{tool}}. */
    public static String scriptToolName(String server, String tool) {
        if (LOCAL_TOOL_SERVER.equals(server)) {
            return "c_local_" + tool;
        }
        return "c_" + server + "_" + tool;
    }

    /** Every script-callable tool name of the supply; server names in lexical order. */
    public static List<String> availableTools(ObjectNode clientMcpServers) {
        List<String> names = new ArrayList<>();
        if (clientMcpServers == null) {
            return names;
        }
        for (Map.Entry<String, JsonNode> entry : sortedServers(clientMcpServers)) {
            for (JsonNode tool : tools(entry.getValue())) {
                String name = toolName(tool);
                if (!name.isEmpty()) {
                    names.add(scriptToolName(entry.getKey(), name));
                }
            }
        }
        return names;
    }

    /** Server groups in lexical order. */
    public static List<Map.Entry<String, JsonNode>> sortedServers(ObjectNode clientMcpServers) {
        TreeMap<String, JsonNode> sorted = new TreeMap<>();
        if (clientMcpServers != null) {
            clientMcpServers.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), entry.getValue()));
        }
        return new ArrayList<>(sorted.entrySet());
    }

    static List<JsonNode> tools(JsonNode group) {
        List<JsonNode> result = new ArrayList<>();
        if (group != null && group.isArray()) {
            for (JsonNode tool : group) {
                if (tool != null && tool.isObject()) {
                    result.add(tool);
                }
            }
        }
        return result;
    }

    static String toolName(JsonNode tool) {
        JsonNode name = tool.get("name");
        return name != null && name.isTextual() ? name.asText().trim() : "";
    }

    /** Maps {@code c_local_x} to {@code x} and leaves the other client forms unchanged. */
    public static String wireName(String scriptName) {
        if (scriptName != null && scriptName.startsWith("c_local_")) {
            return scriptName.substring("c_local_".length());
        }
        return scriptName;
    }

    static boolean isServerTool(String name) {
        return name != null && (name.startsWith("p_") || name.startsWith("s_"));
    }

    static boolean isForbiddenTool(String name) {
        if (name == null) {
            return false;
        }
        return isDirectToolName(name) || isDirectToolName(wireName(name)) || name.startsWith("c_local_schedule_");
    }

    public static String instructions(boolean subtask, List<JsonNode> serverTools, ObjectNode clientMcpServers) {
        String controlRule = subtask
                ? "- 目标达成即 return；当前可用的定时任务等对话控制工具不能在脚本里调用，需要时直接调用。"
                : "- 目标达成即 return；ask_user、run_subtask、switch_to_agent 等对话控制工具不能在脚本里调用，"
                + "需要时直接调用。";
        List<String> lines = new ArrayList<>();
        lines.add("## 代码模式");
        lines.add("本会话已启用代码模式。执行类工具必须通过 run_code 编写 JavaScript 脚本调用；"
                + "模型直调目录仅保留 run_code 与当前可用的对话控制工具。");
        lines.add("- 脚本内通过 call(name, args) 调用工具，客户端工具使用下方目录的完整名，本机工具也可以使用原名。");
        lines.add("- 所有工具与文件助手（call、read、glob、grep、write、edit）都是异步的，"
                + "必须 await 才能拿到结果；不 await 得到的是 Promise 对象。");
        lines.add("- 服务端工具同样用 call 调用（p_ 开头为服务端内置工具，s_ 开头为服务端 MCP 工具），"
                + "它们不在直接调用的工具列表里，清单见下。");
        lines.add("- 用 return 返回完成任务所需的内容（字符串或对象），不要把整份文件内容或大段原始输出作为结果。");
        lines.add("- 执行 shell 命令用 $ 模板字符串：await $`ls -la`.text()，$ 后面直接跟反引号，"
                + "不要写成 $. 再跟反引号（语法错误）；await $`cmd` 直接得到文本字符串，"
                + "链式方法（.text()/.json()/.lines()/.nothrow()）要跟在后面再 await，不要先 await 再调方法；"
                + "预期会失败的命令用 .nothrow() 或 try/catch，否则非零退出会抛异常中断脚本。");
        lines.add("- 单次工具调用被拒绝或出错会抛出异常，不影响脚本其余部分；需要继续时用 try/catch，"
                + "不要因为一次失败就放弃整个任务。");
        lines.add(controlRule);

        List<String> clientLines = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : sortedServers(clientMcpServers)) {
            for (JsonNode tool : tools(entry.getValue())) {
                String name = toolName(tool);
                if (LOCAL_TOOL_SERVER.equals(entry.getKey()) && isDirectToolName(name)) {
                    continue;
                }
                clientLines.add("- " + scriptToolName(entry.getKey(), name) + "："
                        + text(tool, "description") + schemaSuffix(toolSchema(tool)));
            }
        }
        if (!clientLines.isEmpty()) {
            lines.add("");
            lines.add("### 脚本可调的客户端工具");
            lines.addAll(clientLines);
        }
        if (serverTools != null && !serverTools.isEmpty()) {
            lines.add("");
            lines.add("### 可调的服务端工具");
            for (JsonNode tool : serverTools) {
                lines.add("- " + text(tool, "name") + "：" + text(tool, "description")
                        + schemaSuffix(tool.get("parameters")));
            }
        } else {
            lines.add("");
            lines.add("当前没有可调的服务端工具。");
        }
        return String.join("\n", lines);
    }

    /**
     * Adds the code-mode layer to a client_instructions value (plain text or package). The
     * input is never modified.
     */
    public static JsonNode appendInstructions(JsonNode existing, String content) {
        ObjectNode layer = JSON.objectNode();
        layer.put("scope", "code_mode");
        layer.put("file_path", "code-mode");
        layer.put("content", content);
        layer.put("priority", LAYER_PRIORITY);

        ArrayNode layers = JSON.arrayNode();
        String base = "";
        if (existing != null && existing.isObject()) {
            JsonNode existingLayers = existing.get("layers");
            if (existingLayers != null && existingLayers.isArray()) {
                layers.addAll((ArrayNode) existingLayers.deepCopy());
            }
            JsonNode merged = existing.get("merged");
            if (merged != null && merged.isTextual() && !merged.asText().isBlank()) {
                base = merged.asText();
            }
        } else if (existing != null && existing.isTextual()) {
            base = existing.asText().strip();
        }
        layers.add(layer);

        String header = LAYER_HEADER + content;
        ObjectNode pkg = JSON.objectNode();
        pkg.set("layers", layers);
        pkg.put("merged", base.isEmpty() ? header : base + "\n\n" + header);
        return pkg;
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : "";
    }

    private static JsonNode toolSchema(JsonNode tool) {
        JsonNode schema = tool.get("input_schema");
        if (schema == null) {
            schema = tool.get("inputSchema");
        }
        return schema != null ? schema : tool.get("parameters");
    }

    private static String schemaSuffix(JsonNode parameters) {
        if (parameters == null || !(parameters.isObject() || parameters.isArray())) {
            return "";
        }
        String encoded = parameters.toString();
        if (encoded.isEmpty() || "[]".equals(encoded) || "{}".equals(encoded) || "null".equals(encoded)) {
            return "";
        }
        return "（参数：" + encoded + "）";
    }

    /** Caps the serialized value; an oversized value becomes {@code {text, truncated, max_bytes}}. */
    public static JsonNode normalizeResult(JsonNode value) {
        if (value == null) {
            return JSON.nullNode();
        }
        String encoded = value.toString();
        JsonNode parsed = value;
        byte[] raw = encoded.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= MAX_RESULT_BYTES) {
            return parsed;
        }
        String text = parsed.isTextual() ? parsed.asText() : encoded;
        byte[] textRaw = text.getBytes(StandardCharsets.UTF_8);
        if (textRaw.length > MAX_RESULT_BYTES) {
            int end = MAX_RESULT_BYTES;
            while (end > 0 && (textRaw[end] & 0xC0) == 0x80) {
                end--;
            }
            text = new String(textRaw, 0, end, StandardCharsets.UTF_8);
        }
        ObjectNode truncated = JSON.objectNode();
        truncated.put("text", text);
        truncated.put("truncated", true);
        truncated.put("max_bytes", MAX_RESULT_BYTES);
        return truncated;
    }

    /** The script budget: the requested limit, narrowed to 30 s below the server run timeout. */
    public static long computeTimeoutMillis(Double serverTimeoutSeconds, long configuredMillis) {
        double fromServer = serverTimeoutSeconds != null
                ? Math.max(1000.0, serverTimeoutSeconds * 1000.0 - 30_000.0) : Double.POSITIVE_INFINITY;
        return (long) Math.max(1000.0, Math.min((double) configuredMillis, fromServer));
    }

    static JsonNode summarizeReportArgs(JsonNode args) {
        String encoded = args.toString();
        if (encoded.length() <= REPORT_ARGS_LIMIT) {
            return args.deepCopy();
        }
        ObjectNode truncated = JSON.objectNode();
        truncated.put("_truncated", encoded.substring(0, REPORT_ARGS_LIMIT / 2));
        return truncated;
    }

    static String clipError(String error) {
        if (error == null) {
            return null;
        }
        String clipped = error.length() > REPORT_ERROR_LIMIT ? error.substring(0, REPORT_ERROR_LIMIT) : error;
        return clipped.isEmpty() ? null : clipped;
    }

    /** Session-level override of the agent-level default: {@code "on"}, {@code "off"} or null. */
    public static String validateOverride(String value) {
        if (value == null || "on".equals(value) || "off".equals(value)) {
            return value;
        }
        throw new IllegalArgumentException("code_mode_override must be \"on\", \"off\" or null");
    }

    public static boolean resolveEnabled(boolean defaultEnabled, String override) {
        if ("on".equals(override)) {
            return true;
        }
        if ("off".equals(override)) {
            return false;
        }
        return defaultEnabled;
    }
}
