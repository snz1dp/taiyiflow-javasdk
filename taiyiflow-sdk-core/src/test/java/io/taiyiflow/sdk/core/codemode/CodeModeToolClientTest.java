package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CodeModeToolClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Records every request and answers with the canned GET / POST bodies. */
    private static final class StubRest extends RestClient {
        private final JsonNode getBody;
        private final JsonNode postBody;
        private final List<String> paths = new ArrayList<>();
        private final List<JsonNode> bodies = new ArrayList<>();

        StubRest(JsonNode getBody, JsonNode postBody) {
            super("http://127.0.0.1:1", "key", Duration.ofSeconds(1));
            this.getBody = getBody;
            this.postBody = postBody;
        }

        @Override
        public JsonNode get(String path) {
            paths.add("GET " + path);
            return getBody;
        }

        @Override
        public JsonNode post(String path, JsonNode body) {
            paths.add("POST " + path);
            bodies.add(body);
            return postBody;
        }
    }

    @Test
    void listToolsSendsRepeatedClientToolsAndNormalizesEntries() throws Exception {
        ObjectNode body = MAPPER.createObjectNode().put("code", 0);
        ObjectNode tool = body.putArray("tools").addObject();
        tool.put("name", "p_search").put("description", "搜索");
        tool.putObject("parameters").put("type", "object");
        body.withArray("tools").add("not an object");
        StubRest rest = new StubRest(body, null);

        List<JsonNode> tools = new CodeModeToolClient(rest).listTools("flow-1", "session-1", "electron",
                List.of("c_local_read_file", "c_local_run_code"), List.of("scope-a"),
                List.of("doc-1", "doc-2"));

        String query = rest.paths.get(0);
        assertTrue(query.startsWith("GET /api/v1/agents/client/tool/list?"), query);
        assertTrue(query.contains("flow_id=flow-1"));
        assertTrue(query.contains("client_type=electron"));
        assertTrue(query.contains("client_tools=c_local_read_file&client_tools=c_local_run_code"));
        assertTrue(query.contains("knowledge_docs=doc-1&knowledge_docs=doc-2"), "repeated params, not a list");
        assertTrue(query.contains("knowledge_scopes=scope-a"));

        assertEquals(1, tools.size());
        assertEquals("p_search", tools.get(0).path("name").asText());
        assertEquals("搜索", tools.get(0).path("description").asText());
        assertEquals("object", tools.get(0).path("parameters").path("type").asText());
    }

    @Test
    void listToolsOmitsMissingKnowledgeParameters() throws Exception {
        StubRest rest = new StubRest(MAPPER.createObjectNode().put("code", 0), null);
        new CodeModeToolClient(rest).listTools("flow-1", "session-1", "electron", List.of(), null, null);
        String query = rest.paths.get(0);
        assertFalse(query.contains("knowledge_scopes"));
        assertFalse(query.contains("knowledge_docs"));
    }

    @Test
    void listToolsSurfacesServerFailuresAndBadPayloads() {
        ObjectNode failed = MAPPER.createObjectNode().put("code", 500).put("detail", "boom");
        CodeModeException error = assertThrows(CodeModeException.class,
                () -> new CodeModeToolClient(new StubRest(failed, null)).listTools(
                        "f", "s", "electron", List.of(), null, null));
        assertEquals("发现代码模式服务端工具失败: boom", error.getMessage());

        CodeModeException noMessage = assertThrows(CodeModeException.class,
                () -> new CodeModeToolClient(new StubRest(MAPPER.createObjectNode().put("code", 1), null))
                        .listTools("f", "s", "electron", List.of(), null, null));
        assertEquals("发现代码模式服务端工具失败: 服务端返回失败", noMessage.getMessage());

        CodeModeException notObject = assertThrows(CodeModeException.class,
                () -> new CodeModeToolClient(new StubRest(MAPPER.createArrayNode(), null))
                        .listTools("f", "s", "electron", List.of(), null, null));
        assertEquals("解析代码模式工具发现响应失败", notObject.getMessage());
    }

    @Test
    void callPostsTheSubCallEnvelopeAndReturnsTheResult() throws Exception {
        ObjectNode response = MAPPER.createObjectNode().put("code", 0).put("success", true);
        response.putObject("result").put("hits", 3);
        StubRest rest = new StubRest(null, response);

        JsonNode result = new CodeModeToolClient(rest).call("flow-1", "session-1", "run-1", "call-1",
                "sub-1", "p_search", MAPPER.createObjectNode().put("q", "x"));

        assertEquals(3, result.path("hits").asInt());
        assertEquals("POST /api/v1/agents/client/tool/call", rest.paths.get(0));
        JsonNode body = rest.bodies.get(0);
        assertEquals("sub-1", body.path("sub_call_id").asText());
        assertEquals("call-1", body.path("call_id").asText());
        assertEquals("run-1", body.path("run_id").asText());
        assertEquals("p_search", body.path("name").asText());
        assertEquals("x", body.path("arguments").path("q").asText());
    }

    @Test
    void callDefaultsToAnEmptyArgumentsObject() throws Exception {
        StubRest rest = new StubRest(null, MAPPER.createObjectNode().put("code", 0));
        new CodeModeToolClient(rest).call("f", "s", "r", "c", "s", "p_x", null);
        assertTrue(rest.bodies.get(0).path("arguments").isObject());
    }

    @Test
    void callSurfacesServerFailures() {
        ObjectNode failed = MAPPER.createObjectNode().put("code", 0).put("success", false).put("error", "denied");
        CodeModeException error = assertThrows(CodeModeException.class,
                () -> new CodeModeToolClient(new StubRest(null, failed))
                        .call("f", "s", "r", "c", "s", "p_x", null));
        assertEquals("调用代码模式服务端工具失败: denied", error.getMessage());

        CodeModeException nonZero = assertThrows(CodeModeException.class,
                () -> new CodeModeToolClient(new StubRest(null, MAPPER.createObjectNode().put("code", 404)))
                        .call("f", "s", "r", "c", "s", "p_x", null));
        assertEquals("调用代码模式服务端工具失败: 服务端返回失败", nonZero.getMessage());
    }

    @Test
    void reportPostsThePayloadToTheSubCallsRoute() throws Exception {
        StubRest rest = new StubRest(null, MAPPER.createObjectNode().put("code", 0));
        ObjectNode payload = CodeModeToolClient.reportPayload("flow-1", "session-1", "run-1", "call-1",
                List.of(MAPPER.createObjectNode().put("sub_call_id", "1").put("name", "read_file")));
        new CodeModeToolClient(rest).reportSubCalls(payload);
        assertEquals("POST /api/v1/agents/client/tool/sub-calls", rest.paths.get(0));
        assertEquals(payload, rest.bodies.get(0));
        assertEquals("call-1", payload.path("call_id").asText());
        assertEquals("read_file", payload.path("sub_calls").get(0).path("name").asText());
        assertEquals("", CodeModeToolClient.reportPayload(null, "s", "r", "c", List.of())
                .path("flow_id").asText(), "a null flow id is sent as an empty string");
    }
}
