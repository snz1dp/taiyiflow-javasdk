package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.transport.rest.RestClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The three server routes code mode uses: discovery, server tool calls and sub-call reports. */
public class CodeModeToolClient {
    static final String LIST_PATH = "/api/v1/agents/client/tool/list";
    static final String CALL_PATH = "/api/v1/agents/client/tool/call";
    static final String REPORT_PATH = "/api/v1/agents/client/tool/sub-calls";

    private final RestClient rest;

    public CodeModeToolClient(RestClient rest) {
        this.rest = rest;
    }

    /** Discovers the server tools a script may call; each entry is {@code {name, description, parameters}}. */
    public List<JsonNode> listTools(String flowId, String sessionId, String clientType,
                                   List<String> clientTools, List<String> knowledgeScopes,
                                   List<String> knowledgeDocs) throws CodeModeException {
        Map<String, Object> params = new HashMap<>();
        params.put("flow_id", flowId);
        params.put("session_id", sessionId);
        params.put("client_type", clientType);
        params.put("client_tools", clientTools);
        params.put("knowledge_scopes", knowledgeScopes);
        params.put("knowledge_docs", knowledgeDocs);
        JsonNode body;
        try {
            body = rest.get(RestClient.appendQuery(LIST_PATH, params));
        } catch (Exception e) {
            throw new CodeModeException("解析代码模式工具发现响应失败", e);
        }
        if (body == null || !body.isObject()) {
            throw new CodeModeException("解析代码模式工具发现响应失败");
        }
        if (codeOf(body) != 0) {
            throw new CodeModeException("发现代码模式服务端工具失败: " + firstText(body, "服务端返回失败",
                    "message", "detail"));
        }
        List<JsonNode> tools = new ArrayList<>();
        for (JsonNode tool : CodeMode.tools(body.get("tools"))) {
            ObjectNode entry = JsonNodeFactory.instance.objectNode();
            entry.put("name", CodeMode.toolName(tool));
            entry.put("description", CodeMode.text(tool, "description"));
            if (tool.has("parameters")) {
                entry.set("parameters", tool.get("parameters").deepCopy());
            } else {
                entry.putNull("parameters");
            }
            tools.add(entry);
        }
        return tools;
    }

    /** Calls a server tool ({@code p_} / {@code s_}) on behalf of the running script. */
    public JsonNode call(String flowId, String sessionId, String runId, String callId, String subCallId,
                         String name, JsonNode arguments) throws CodeModeException {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("flow_id", flowId);
        body.put("session_id", sessionId);
        body.put("run_id", runId);
        body.put("call_id", callId);
        body.put("sub_call_id", subCallId);
        body.put("name", name);
        body.set("arguments", arguments == null ? JsonNodeFactory.instance.objectNode() : arguments.deepCopy());
        JsonNode response;
        try {
            response = rest.post(CALL_PATH, body);
        } catch (Exception e) {
            throw new CodeModeException("解析代码模式工具调用响应失败", e);
        }
        if (response == null || !response.isObject()) {
            throw new CodeModeException("解析代码模式工具调用响应失败");
        }
        if (codeOf(response) != 0 || (response.has("success") && response.get("success").isBoolean()
                && !response.get("success").asBoolean())) {
            throw new CodeModeException("调用代码模式服务端工具失败: "
                    + firstText(response, "服务端返回失败", "error", "message", "detail"));
        }
        return response.get("result");
    }

    /** Reports the sub-calls of one run_code execution; failures are logged by the caller. */
    public void reportSubCalls(JsonNode report) throws Exception {
        rest.post(REPORT_PATH, report);
    }

    /** Builds the sub-call report payload: {@code {flow_id, session_id, run_id, call_id, sub_calls[]}}. */
    public static ObjectNode reportPayload(String flowId, String sessionId, String runId, String callId,
                                           List<ObjectNode> subCalls) {
        ObjectNode report = JsonNodeFactory.instance.objectNode();
        report.put("flow_id", flowId == null ? "" : flowId);
        report.put("session_id", sessionId);
        report.put("run_id", runId);
        report.put("call_id", callId);
        ArrayNode calls = report.putArray("sub_calls");
        subCalls.forEach(calls::add);
        return report;
    }

    private static int codeOf(JsonNode body) {
        JsonNode code = body.get("code");
        return code != null && code.isIntegralNumber() ? code.asInt() : 0;
    }

    private static String firstText(JsonNode body, String fallback, String... fields) {
        for (String field : fields) {
            JsonNode value = body.get(field);
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return fallback;
    }
}
