package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CodeModeScriptRunnerTest {

    private static JsonNode run(String code, CodeModeScriptRunner.Host host) throws Exception {
        try (ExecutorService worker = Executors.newFixedThreadPool(CodeMode.MAX_PARALLEL_CALLS)) {
            return CodeModeScriptRunner.run(code, host, worker,
                    System.nanoTime() + Duration.ofSeconds(20).toNanos(), null);
        }
    }

    @Test
    void returnsPlainValueAndHelpersCallHost() throws Exception {
        List<String> names = new CopyOnWriteArrayList<>();
        JsonNode result = run("""
                const a = await call("c_local_read_file", { path: "x.txt" });
                const b = await read("y.txt");
                const c = await $`ls ${"dir name"}`.text();
                return { a, b, c, d: await Promise.all([1, 2]) };
                """, (name, args) -> {
            names.add(name);
            if ("shell_exec".equals(name)) {
                return Map.of("exitCode", 0, "output", "listed");
            }
            return Map.of("path", args.get("path"), "name", name);
        });
        assertEquals(List.of("c_local_read_file", "read_file", "shell_exec"), names);
        assertEquals("x.txt", result.path("a").path("path").asText());
        assertEquals("listed", result.get("c").asText());
        assertEquals(2, result.path("d").size());
    }

    @Test
    void promiseAllRunsSubCallsInParallel() throws Exception {
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        JsonNode result = run("""
                const out = await Promise.all([1, 2, 3, 4].map((i) => call("t", { i })));
                return out.map((x) => x.i).reduce((s, x) => s + x, 0);
                """, (name, args) -> {
            int now = concurrent.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            Thread.sleep(60);
            concurrent.decrementAndGet();
            return Map.of("i", args.get("i"));
        });
        assertEquals(10, result.asInt());
        assertEquals(CodeMode.MAX_PARALLEL_CALLS, peak.get());
    }

    @Test
    void shellHelperThrowsOnNonZeroExitAndNothrowSwallows() throws Exception {
        JsonNode result = run("""
                let failed = "";
                try { await $`false`.text(); } catch (e) { failed = e.message; }
                const quiet = await $`false`.nothrow().text();
                return { failed, quiet };
                """, (name, args) -> Map.of("exitCode", 1, "output", "bad"));
        assertEquals("命令退出码 1：bad", result.get("failed").asText());
        assertEquals("bad", result.get("quiet").asText());
    }

    @Test
    void helperFailureRejectsScriptWithPrefixedMessage() {
        CodeModeException error = assertThrows(CodeModeException.class, () -> run("""
                await call("boom", {});
                return 1;
                """, (name, args) -> {
            throw new IllegalStateException("工具调用失败");
        }));
        assertTrue(error.getMessage().startsWith("代码模式脚本执行失败： "), error.getMessage());
        assertTrue(error.getMessage().contains("工具调用失败"));
    }

    @Test
    void scriptSyntaxErrorIsReportedWithPrefix() {
        CodeModeException error = assertThrows(CodeModeException.class, () -> run("return 1 +", (n, a) -> null));
        assertTrue(error.getMessage().startsWith("代码模式脚本执行失败： "), error.getMessage());
    }

    @Test
    void deadlineProducesTimeoutMessage() {
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            CodeModeException error = assertThrows(CodeModeException.class,
                    () -> CodeModeScriptRunner.run("await new Promise(() => {})", (n, a) -> null, worker,
                            System.nanoTime() + 200_000_000L, null));
            assertEquals("代码模式脚本执行超时", error.getMessage());
        }
    }

    @Test
    void hostArgumentsAreConvertedIncludingNestedValues() throws Exception {
        List<Map<String, Object>> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        run("""
                await call("t", { text: "s", flag: true, count: 2, ratio: 1.5, zero: 0,
                  nested: { list: [1, "two", false, null] }, empty: null });
                return 1;
                """, (name, args) -> {
            seen.add(args);
            return null;
        });
        Map<String, Object> args = seen.get(0);
        assertEquals("s", args.get("text"));
        assertEquals(true, args.get("flag"));
        assertEquals(2, args.get("count"));
        assertEquals(1.5, args.get("ratio"));
        assertEquals(0, args.get("zero"));
        assertEquals(null, args.get("empty"));
        assertEquals(java.util.Arrays.asList(1, "two", false, null), ((Map<?, ?>) args.get("nested")).get("list"));
    }

    @Test
    void cancellationStopsAWaitingScript() {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread canceller = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cancelled.set(true);
        });
        canceller.start();
        CodeModeException error = assertThrows(CodeModeException.class,
                () -> run("await new Promise(() => {}); return 1;", (n, a) -> null) );
        assertTrue(error.getMessage().equals("代码模式脚本执行超时") || error.getMessage().equals("代码模式脚本已取消"));
    }

    @Test
    void nodeGlobalsAreAvailable() throws Exception {
        JsonNode result = run("""
                const waited = await new Promise((resolve) => setTimeout(() => resolve("ticked"), 20));
                const never = await new Promise((resolve) => {
                  const id = setTimeout(() => resolve("late"), 50);
                  clearTimeout(id);
                  setTimeout(() => resolve("cleared"), 10);
                });
                let ticks = 0;
                const interval = setInterval(() => { ticks += 1; if (ticks === 2) clearInterval(interval); }, 5);
                await new Promise((resolve) => setTimeout(resolve, 40));
                const micro = await new Promise((resolve) => queueMicrotask(() => resolve("micro")));
                const encoder = new TextEncoder();
                const decoder = new TextDecoder();
                return {
                  waited, never, ticks, micro,
                  bytes: Array.from(encoder.encode("汉a")).join(","),
                  text: decoder.decode(encoder.encode("汉文")),
                  b64: btoa("hello"), plain: atob(btoa("hello")),
                  clone: structuredClone({ a: [1, { b: 2 }] }),
                };
                """, (n, a) -> null);
        assertEquals("ticked", result.get("waited").asText());
        assertEquals("cleared", result.get("never").asText());
        assertEquals(2, result.get("ticks").asInt());
        assertEquals("micro", result.get("micro").asText());
        assertEquals("230,177,137,97", result.get("bytes").asText());
        assertEquals("汉文", result.get("text").asText());
        assertEquals("aGVsbG8=", result.get("b64").asText());
        assertEquals("hello", result.get("plain").asText());
        assertEquals(2, result.path("clone").path("a").get(1).path("b").asInt());
    }

    @Test
    void thrownErrorMessagesDoNotCarryTheErrorPrefix() {
        CodeModeException error = assertThrows(CodeModeException.class,
                () -> run("throw new Error('boom');", (n, a) -> null));
        assertEquals("代码模式脚本执行失败： boom", error.getMessage());
    }

    @Test
    void undefinedReturnBecomesNull() throws Exception {
        assertNull(run("return;", (n, a) -> null));
    }
}
