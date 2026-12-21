package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.transport.envelope.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CodeModeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ObjectNode tool(String name) {
        return MAPPER.createObjectNode().put("name", name).put("description", name + " 的说明");
    }

    private static ObjectNode servers() {
        ObjectNode servers = MAPPER.createObjectNode();
        ArrayNode local = servers.putArray("local");
        local.add(tool("read_file"));
        local.add(tool("ask_user"));
        local.add(tool("schedule_create"));
        local.add(tool("run_code"));
        ArrayNode docs = servers.putArray("docs");
        docs.add(tool("search"));
        return servers;
    }

    @Test
    void directToolsAreTheConversationControlsAndSchedules() {
        assertTrue(CodeMode.isDirectToolName("run_code"));
        assertTrue(CodeMode.isDirectToolName("ask_user"));
        assertTrue(CodeMode.isDirectToolName("schedule_create"));
        assertFalse(CodeMode.isDirectToolName("read_file"));
        assertFalse(CodeMode.isDirectToolName(null));
    }

    @Test
    void forbiddenToolsIncludeLocalPrefixedControls() {
        assertTrue(CodeMode.isForbiddenTool("ask_user"));
        assertTrue(CodeMode.isForbiddenTool("c_local_ask_user"));
        assertTrue(CodeMode.isForbiddenTool("schedule_create"));
        assertTrue(CodeMode.isForbiddenTool("c_local_schedule_create"));
        assertFalse(CodeMode.isForbiddenTool("c_local_read_file"));
        assertFalse(CodeMode.isForbiddenTool(null));
    }

    @Test
    void filterDirectToolsKeepsOnlyDirectToolsOfTheLocalGroup() {
        ObjectNode filtered = CodeMode.filterDirectTools(servers());
        assertEquals(1, filtered.size());
        List<String> names = CodeMode.tools(filtered.get("local")).stream().map(CodeMode::toolName).toList();
        assertEquals(List.of("ask_user", "schedule_create", "run_code"), names);
        assertTrue(CodeMode.filterDirectTools(null).isEmpty());
    }

    @Test
    void availableToolsListsEveryScriptNameInServerOrder() {
        assertEquals(List.of("c_docs_search", "c_local_read_file", "c_local_ask_user",
                        "c_local_schedule_create", "c_local_run_code"),
                CodeMode.availableTools(servers()));
        assertEquals("c_local_read_file", CodeMode.scriptToolName("local", "read_file"));
        assertEquals("c_docs_search", CodeMode.scriptToolName("docs", "search"));
        assertTrue(CodeMode.availableTools(null).isEmpty());
    }

    @Test
    void wireNameStripsOnlyTheLocalPrefix() {
        assertEquals("read_file", CodeMode.wireName("c_local_read_file"));
        assertEquals("c_docs_search", CodeMode.wireName("c_docs_search"));
        assertEquals("read_file", CodeMode.wireName("read_file"));
        assertNull(CodeMode.wireName(null));
    }

    @Test
    void serverToolsAreRecognizedByPrefix() {
        assertTrue(CodeMode.isServerTool("p_search"));
        assertTrue(CodeMode.isServerTool("s_docs_search"));
        assertFalse(CodeMode.isServerTool("c_local_p_search"));
        assertFalse(CodeMode.isServerTool(null));
    }

    @Test
    void toolDefinitionCarriesTheScriptSchemaAndWaitingFlag() {
        JsonNode definition = CodeMode.toolDefinition();
        assertEquals("run_code", definition.path("name").asText());
        assertTrue(definition.path("waiting_for_response").asBoolean());
        JsonNode schema = definition.path("input_schema");
        assertEquals(List.of("code"), MAPPER.convertValue(schema.path("required"), List.class));
        assertEquals(600, schema.path("properties").path("timeout").path("maximum").asInt());
        assertDoesNotThrow(() -> new ToolDefinition(definition.path("name").asText(),
                definition.path("description").asText(), schema, null,
                MAPPER.createObjectNode().put("waiting_for_response", true)));
    }

    @Test
    void instructionsListScriptClientToolsAndServerTools() {
        ObjectNode client = CodeMode.filterDirectTools(servers());
        client.withArray("local").add(tool("read_file"));
        ObjectNode serverTool = MAPPER.createObjectNode().put("name", "p_search")
                .put("description", "服务端搜索");
        serverTool.putObject("parameters").put("type", "object");

        String text = CodeMode.instructions(false, List.of(serverTool), client);

        assertTrue(text.startsWith("## 代码模式\n"));
        assertTrue(text.contains("ask_user、run_subtask、switch_to_agent 等对话控制工具不能在脚本里调用"));
        assertTrue(text.contains("### 脚本可调的客户端工具"));
        assertTrue(text.contains("- c_local_read_file：read_file 的说明"));
        assertFalse(text.contains("- c_local_ask_user："), "direct tools are not script-callable");
        assertTrue(text.contains("### 可调的服务端工具"));
        assertTrue(text.contains("- p_search：服务端搜索"));
    }

    @Test
    void subtaskInstructionsUseTheScheduleWordingAndNoServerToolsAreStated() {
        String text = CodeMode.instructions(true, List.of(), MAPPER.createObjectNode());
        assertTrue(text.contains("当前可用的定时任务等对话控制工具不能在脚本里调用"));
        assertTrue(text.endsWith("当前没有可调的服务端工具。"));
    }

    @Test
    void appendInstructionsWrapsTextAndAddsALayerToPackages() {
        JsonNode fromText = CodeMode.appendInstructions(MAPPER.getNodeFactory().textNode("base"), "layer");
        assertEquals("base\n\n[Instructions from code-mode (code_mode, priority 14)]\nlayer",
                fromText.path("merged").asText());
        assertEquals(1, fromText.path("layers").size());
        assertEquals("code-mode", fromText.path("layers").get(0).path("file_path").asText());
        assertEquals("code_mode", fromText.path("layers").get(0).path("scope").asText());
        assertEquals(14, fromText.path("layers").get(0).path("priority").asInt());

        JsonNode fromPackage = CodeMode.appendInstructions(fromText, "second");
        assertEquals(2, fromPackage.path("layers").size());
        assertTrue(fromPackage.path("merged").asText().endsWith(
                "\n\n[Instructions from code-mode (code_mode, priority 14)]\nsecond"));

        JsonNode fromNull = CodeMode.appendInstructions(null, "only");
        assertEquals("[Instructions from code-mode (code_mode, priority 14)]\nonly",
                fromNull.path("merged").asText());
    }

    @Test
    void normalizeResultCapsOversizedValuesOnACharacterBoundary() {
        JsonNode small = MAPPER.createObjectNode().put("ok", true);
        assertEquals(small, CodeMode.normalizeResult(small));
        assertEquals(MAPPER.nullNode(), CodeMode.normalizeResult(null));

        String big = "汉".repeat(CodeMode.MAX_RESULT_BYTES / 3 + 10);
        JsonNode capped = CodeMode.normalizeResult(MAPPER.getNodeFactory().textNode(big));
        assertTrue(capped.path("truncated").asBoolean());
        assertEquals(CodeMode.MAX_RESULT_BYTES, capped.path("max_bytes").asInt());
        String text = capped.path("text").asText();
        assertTrue(text.getBytes(StandardCharsets.UTF_8).length <= CodeMode.MAX_RESULT_BYTES);
        assertEquals("汉", text.substring(text.length() - 1), "no half character at the cut");

        JsonNode object = CodeMode.normalizeResult(
                MAPPER.createObjectNode().set("blob", MAPPER.getNodeFactory().textNode(big)));
        assertTrue(object.path("truncated").asBoolean());
    }

    @Test
    void scriptBudgetIsNarrowedToThirtySecondsBelowTheServerRunTimeout() {
        assertEquals(600_000L, CodeMode.computeTimeoutMillis(null, 600_000L));
        assertEquals(120_000L, CodeMode.computeTimeoutMillis(150.0, 600_000L));
        assertEquals(5_000L, CodeMode.computeTimeoutMillis(35.0, 600_000L));
        assertEquals(1_000L, CodeMode.computeTimeoutMillis(20.0, 600_000L), "floor is one second");
        assertEquals(1_000L, CodeMode.computeTimeoutMillis(null, 1L));
    }

    @Test
    void reportArgsAreSummarizedWhenOversized() {
        ObjectNode small = MAPPER.createObjectNode().put("path", "a.txt");
        assertEquals(small, CodeMode.summarizeReportArgs(small));
        ObjectNode big = MAPPER.createObjectNode();
        big.put("content", "x".repeat(CodeMode.REPORT_ARGS_LIMIT + 1));
        JsonNode summary = CodeMode.summarizeReportArgs(big);
        assertEquals(1, summary.size());
        assertEquals(CodeMode.REPORT_ARGS_LIMIT / 2, summary.path("_truncated").asText().length());
    }

    @Test
    void overrideIsvalidatedAndResolvedAgainstTheDefault() {
        assertEquals("on", CodeMode.validateOverride("on"));
        assertEquals("off", CodeMode.validateOverride("off"));
        assertNull(CodeMode.validateOverride(null));
        assertThrows(IllegalArgumentException.class, () -> CodeMode.validateOverride("yes"));
        assertTrue(CodeMode.resolveEnabled(false, "on"));
        assertFalse(CodeMode.resolveEnabled(true, "off"));
        assertTrue(CodeMode.resolveEnabled(true, null));
        assertFalse(CodeMode.resolveEnabled(false, null));
        assertEquals("工具失败", CodeMode.clipError("工具失败"));
        assertEquals(CodeMode.REPORT_ERROR_LIMIT, CodeMode.clipError("e".repeat(5000)).length());
    }
}
