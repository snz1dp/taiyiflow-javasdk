package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CodeModePluginTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static CodeModeToolClient unusedClient() {
        return new CodeModeToolClient(null) {
            @Override
            public JsonNode call(String flowId, String sessionId, String runId, String callId,
                                String subCallId, String name, JsonNode arguments) {
                throw new UnsupportedOperationException("unexpected server call: " + name);
            }
        };
    }

    private static CodeModeToolClient recordingClient(List<String> serverCalls) {
        return new CodeModeToolClient(null) {
            @Override
            public JsonNode call(String flowId, String sessionId, String runId, String callId,
                                String subCallId, String name, JsonNode arguments) {
                serverCalls.add(name);
                return MAPPER.createObjectNode().put("server", name);
            }
        };
    }

    private static ToolExecutionContext context(List<String> dispatched) {
        return ToolExecutionContext.builder("flow-1", "session-1")
                .runId("run-1")
                .subCallDispatcher(sub -> {
                    dispatched.add(sub.getName());
                    return ToolResult.success(sub.getId(),
                            MAPPER.createObjectNode().put("tool", sub.getName()));
                })
                .build();
    }

    private static ToolCall runCode(String code) {
        return new ToolCall("call-1", "run_code", MAPPER.createObjectNode().put("code", code));
    }

    @Test
    void runCodeDispatchesScriptCallsThroughSubCallDispatcher() {
        List<String> dispatched = new ArrayList<>();
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolResult result = plugin.runCode(runCode("""
                const a = await call("c_local_read_file", { path: "x.txt" });
                return a.tool;
                """), context(dispatched));
        assertTrue(result.isSuccess(), result.getError());
        assertEquals("read_file", result.getResult().asText());
        assertEquals(List.of("read_file"), dispatched);
    }

    @Test
    void runCodeWithoutSubCallDispatcherFails() {
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolExecutionContext bare = ToolExecutionContext.builder("flow-1", "session-1").runId("run-1").build();
        ToolResult result = plugin.runCode(runCode("return 1;"), bare);
        assertFalse(result.isSuccess());
        assertEquals("当前配置未启用代码模式", result.getError());
    }

    @Test
    void runCodeRejectsEmptyAndOversizedScripts() {
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolExecutionContext context = context(new ArrayList<>());
        assertEquals("run_code 缺少 code", plugin.runCode(runCode("  "), context).getError());
        String big = "x".repeat(CodeMode.MAX_SCRIPT_BYTES + 1);
        assertTrue(plugin.runCode(runCode(big), context).getError().contains("字节限制"));
    }

    @Test
    void forbiddenToolIsRejectedWithoutDispatch() {
        List<String> dispatched = new ArrayList<>();
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolResult result = plugin.runCode(runCode("""
                let message = "";
                try { await call("c_local_ask_user", {}); } catch (e) { message = e.message; }
                return message;
                """), context(dispatched));
        assertTrue(result.isSuccess(), result.getError());
        assertTrue(result.getResult().asText().contains("禁止调用对话控制工具"));
        assertTrue(dispatched.isEmpty());
    }

    @Test
    void callCapIsEnforced() {
        List<String> dispatched = new ArrayList<>();
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolResult result = plugin.runCode(runCode("""
                let message = "";
                for (let i = 0; i < 201; i++) {
                    try { await call("c_local_read_file", { path: "a" }); }
                    catch (e) { message = e.message; break; }
                }
                return message;
                """), context(dispatched));
        assertTrue(result.isSuccess(), result.getError());
        assertTrue(result.getResult().asText().contains("次限制"), result.getResult().asText());
    }

    @Test
    void subCallFailureSurfacesAsScriptError() {
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolExecutionContext failing = ToolExecutionContext.builder("flow-1", "session-1").runId("run-1")
                .subCallDispatcher(sub -> ToolResult.error(sub.getId(), "disk full")).build();
        ToolResult result = plugin.runCode(runCode("await call(\"c_local_read_file\", { path: \"a\" }); return 1;"),
                failing);
        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("disk full"), result.getError());
    }

    @Test
    void serverToolsAreRoutedToTheRestClient() throws Exception {
        List<String> dispatched = new ArrayList<>();
        List<String> serverCalls = new ArrayList<>();
        ToolResult result = new CodeModePlugin(recordingClient(serverCalls), () -> Map.of()).runCode(runCode("""
                const r = await call("p_search", { q: "x" });
                return r.server;
                """), context(dispatched));
        assertTrue(result.isSuccess(), result.getError());
        assertEquals("p_search", result.getResult().asText());
        assertEquals(List.of("p_search"), serverCalls);
        assertTrue(dispatched.isEmpty());
    }

    /** Server client double: records calls and reports, answers every server tool with its name. */
    private static final class RecordingClient extends CodeModeToolClient {
        final List<JsonNode> reports = new ArrayList<>();
        final List<String> events;

        RecordingClient() {
            this(new ArrayList<>());
        }

        RecordingClient(List<String> events) {
            super(null);
            this.events = events;
        }

        @Override
        public JsonNode call(String flowId, String sessionId, String runId, String callId,
                             String subCallId, String name, JsonNode arguments) {
            events.add("server:" + name);
            if ("p_boom".equals(name)) {
                throw new IllegalStateException("服务端工具故障");
            }
            return MAPPER.createObjectNode().put("server", name);
        }

        @Override
        public void reportSubCalls(JsonNode report) {
            reports.add(report);
            events.add("report");
        }
    }

    @Test
    void resultIsCappedAtMaxResultBytes() {
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolResult result = plugin.runCode(runCode("return \"y\".repeat(70000);"),
                context(new ArrayList<>()));
        assertTrue(result.isSuccess());
        assertTrue(result.getResult().path("truncated").asBoolean());
        assertEquals(CodeMode.MAX_RESULT_BYTES, result.getResult().path("max_bytes").asInt());
    }

    @Test
    void subCallsAreReportedOnceBeforeTheResultWithFailuresIncluded() {
        List<String> events = new ArrayList<>();
        RecordingClient client = new RecordingClient(events);
        ToolExecutionContext context = ToolExecutionContext.builder("flow-1", "session-1").runId("run-1")
                .subCallDispatcher(sub -> {
                    events.add("local:" + sub.getName());
                    if ("write_file".equals(sub.getName())) {
                        return ToolResult.error(sub.getId(), "disk full");
                    }
                    return ToolResult.success(sub.getId(), MAPPER.createObjectNode());
                })
                .build();
        ToolResult outcome = new CodeModePlugin(client, () -> Map.of()).runCode(runCode("""
                await call("c_local_read_file", { path: "a", nested: { list: [1, 2] } });
                try { await call("c_local_write_file", { path: "b" }); } catch (e) {}
                try { await call("c_local_ask_user", {}); } catch (e) {}
                await call("p_search", { q: "x" });
                try { await call("p_boom", {}); } catch (e) {}
                return "done";
                """), context);

        assertTrue(outcome.isSuccess(), outcome.getError());
        assertEquals("done", outcome.getResult().asText());
        assertEquals(1, client.reports.size(), "one report per run");
        assertEquals(List.of("local:read_file", "local:write_file", "server:p_search", "server:p_boom", "report"),
                events);

        JsonNode report = client.reports.get(0);
        assertEquals("flow-1", report.path("flow_id").asText());
        assertEquals("session-1", report.path("session_id").asText());
        assertEquals("run-1", report.path("run_id").asText());
        assertEquals("call-1", report.path("call_id").asText());
        List<String> reported = new ArrayList<>();
        report.path("sub_calls").forEach(item -> reported.add(item.path("name").asText() + ":"
                + item.path("status").asText()));
        assertEquals(List.of("c_local_read_file:success", "c_local_write_file:error", "c_local_ask_user:error"),
                reported, "server tools are not reported, rejected local calls are, under the script name");
        JsonNode failed = report.path("sub_calls").get(1);
        assertEquals("disk full", failed.path("error").asText());
        assertEquals("b", failed.path("arguments").path("path").asText());
        assertEquals("代码模式脚本禁止调用对话控制工具: c_local_ask_user",
                report.path("sub_calls").get(2).path("error").asText());
        assertTrue(failed.path("duration_ms").asLong() >= 0);
        assertFalse(failed.path("sub_call_id").asText().isBlank());
    }

    @Test
    void reportIsStillSentWhenTheScriptFails() {
        RecordingClient client = new RecordingClient();
        ToolResult result = new CodeModePlugin(client, () -> Map.of()).runCode(runCode(
                "await call(\"c_local_read_file\", { path: \"a\" }); throw new Error(\"boom\");"),
                context(new ArrayList<>()));
        assertFalse(result.isSuccess());
        assertEquals("代码模式脚本执行失败： boom", result.getError());
        assertEquals(1, client.reports.size());
        assertEquals("success", client.reports.get(0).path("sub_calls").get(0).path("status").asText());
    }

    @Test
    void nothingIsReportedWhenTheScriptMadeNoLocalCalls() {
        RecordingClient client = new RecordingClient();
        ToolResult result = new CodeModePlugin(client, () -> Map.of()).runCode(runCode("return 1;"),
                context(new ArrayList<>()));
        assertTrue(result.isSuccess());
        assertTrue(client.reports.isEmpty());
    }

    @Test
    void scriptArgumentIsAcceptedAsAnAliasOfCode() {
        ToolCall call = new ToolCall("call-1", "run_code", MAPPER.createObjectNode().put("script", "return 7;"));
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolResult result = plugin.runCode(call, context(new ArrayList<>()));
        assertTrue(result.isSuccess(), result.getError());
        assertEquals(7, result.getResult().asInt());
    }

    @Test
    void scriptCallsRunAtMostThreeAtATime() {
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        ToolExecutionContext context = ToolExecutionContext.builder("flow-1", "session-1").runId("run-1")
                .subCallDispatcher(sub -> {
                    int now = concurrent.incrementAndGet();
                    peak.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(60);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    concurrent.decrementAndGet();
                    return ToolResult.success(sub.getId(), MAPPER.createObjectNode());
                })
                .build();
        ToolResult result = new CodeModePlugin(unusedClient(), () -> Map.of()).runCode(runCode("""
                const out = await Promise.all([1, 2, 3, 4, 5, 6].map((i) => call("c_local_read_file", { i })));
                return out.length;
                """), context);
        assertTrue(result.isSuccess(), result.getError());
        assertEquals(6, result.getResult().asInt());
        assertEquals(CodeMode.MAX_PARALLEL_CALLS, peak.get());
    }

    @Test
    void serverRunTimeoutNarrowsTheScriptBudget() {
        ToolCall call = new ToolCall("call-1", "run_code", MAPPER.createObjectNode().put("code",
                "await new Promise((resolve) => setTimeout(resolve, 4000)); return 1;"));
        call.setTimeoutSeconds(20.0);
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(), () -> Map.of());
        ToolResult result = plugin.runCode(call, context(new ArrayList<>()));
        assertFalse(result.isSuccess());
        assertEquals("代码模式脚本执行超时", result.getError());
    }

    @Test
    void cancellationAbortsTheScript() {
        ToolExecutionContext.CancellationSource source = new ToolExecutionContext.CancellationSource();
        ToolExecutionContext context = ToolExecutionContext.builder("flow-1", "session-1").runId("run-1")
                .cancellation(source).subCallDispatcher(sub -> ToolResult.success(sub.getId(),
                        MAPPER.createObjectNode())).build();
        Thread canceller = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            source.cancel();
        });
        canceller.start();
        ToolResult result = new CodeModePlugin(unusedClient(), () -> Map.of())
                .runCode(runCode("await new Promise(() => {}); return 1;"), context);
        assertFalse(result.isSuccess());
        assertEquals("代码模式脚本已取消", result.getError());
    }

    @Test
    void unknownClientToolsAndServerPrefixesAreRejectedBeforeDispatch() {
        List<String> dispatched = new ArrayList<>();
        CodeModePlugin plugin = new CodeModePlugin(unusedClient(),
                () -> Map.of("docs", List.of(MAPPER.createObjectNode().put("name", "search"))));
        ToolResult result = plugin.runCode(runCode("""
                const out = {};
                try { await call("c_docs_search", {}); out.docs = "ok"; } catch (e) { out.docs = e.message; }
                try { await call("c_docs_missing", {}); } catch (e) { out.unknown = e.message; }
                try { await call("c_local_read-file", {}); } catch (e) { out.invalid = e.message; }
                try { await call("", {}); } catch (e) { out.empty = e.message; }
                return out;
                """), context(dispatched));
        assertTrue(result.isSuccess(), result.getError());
        assertEquals("ok", result.getResult().path("docs").asText());
        assertEquals("未知的代码模式客户端工具: c_docs_missing", result.getResult().path("unknown").asText());
        assertEquals("本机工具名无效: c_local_read-file", result.getResult().path("invalid").asText());
        assertEquals("call 缺少工具名", result.getResult().path("empty").asText());
        assertEquals(List.of("c_docs_search"), dispatched, "c_{server}_{tool} dispatches under its client form");
    }
}
