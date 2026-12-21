package io.taiyiflow.sdk.core.codemode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs a code mode script (a JavaScript function body) in an embedded GraalJS engine.
 *
 * <p>The script receives {@code __host.call(name, args)} (a {@link ProxyExecutable} that
 * answers with a Java {@link CompletableFuture}; GraalJS adopts it as a Promise). Sub-calls
 * run on a caller-supplied executor (sized to {@link CodeMode#MAX_PARALLEL_CALLS}) so
 * {@code Promise.all} parallelizes the same way as in the other SDKs. The script result is
 * awaited on the engine thread by pumping the GraalJS event loop with
 * {@link Context#safepoint()}.</p>
 */
public final class CodeModeScriptRunner {
    static final ObjectMapper MAPPER = new ObjectMapper();

    /** The host side of one script run: answers {@code call(name, args)}. */
    @FunctionalInterface
    public interface Host {
        /**
         * @return the tool result as a JSON-convertible value (JsonNode, Map, List, String, ...)
         * @throws Exception any failure is surfaced to the script as a rejected promise
         */
        Object call(String name, Map<String, Object> args) throws Exception;
    }

    private static final String PRELUDE = loadPrelude();

    private CodeModeScriptRunner() {
    }

    private static String loadPrelude() {
        try (InputStream in = CodeModeScriptRunner.class.getResourceAsStream("/code-mode/prelude.js")) {
            if (in == null) {
                throw new IllegalStateException("code-mode/prelude.js is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read code-mode/prelude.js", e);
        }
    }

    /**
     * Runs the script body.
     *
     * @param code          the model's function body
     * @param host          answers every {@code call(name, args)} of the script
     * @param worker        executes sub-calls; callers size it to {@link CodeMode#MAX_PARALLEL_CALLS}
     * @param deadlineNanos {@link System#nanoTime()} after which the run is abandoned
     * @param cancelled     polled while the script runs; a set flag cancels the run
     * @return the script's return value as a Jackson tree (null for {@code undefined})
     * @throws CodeModeException protocol or script failure (message is model-facing)
     */
    public static JsonNode run(String code, Host host, ExecutorService worker, long deadlineNanos,
                              java.util.function.BooleanSupplier cancelled) throws CodeModeException {
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(worker, "worker");
        Engine engine;
        try {
            engine = Engine.newBuilder("js").option("engine.WarnInterpreterOnly", "false").build();
        } catch (Exception e) {
            throw new CodeModeException("代码模式脚本引擎启动失败", e);
        }
        AtomicBoolean abandoned = new AtomicBoolean(false);
        java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "code-mode-timer");
            thread.setDaemon(true);
            return thread;
        });
        try (Context context = Context.newBuilder("js").engine(engine).allowAllAccess(true).build()) {
            // The JS side creates the Promise and hands back {resolve, reject} proxies; the
            // worker completes them, and safepoint() runs the continuation on the engine thread.
            // Pending sub-call completions. The worker threads only enqueue; the engine thread
            // drains the queue in the polling loop below, so every JS callback runs on the
            // engine thread (GraalJS requires single-threaded access).
            java.util.concurrent.BlockingQueue<Runnable> completions = new java.util.concurrent.LinkedBlockingQueue<>();
            Value bindings = context.getBindings("js");
            Value newPromise = context.eval("js", "(() => () => { let resolve, reject; const promise = new Promise((res, rej) => { resolve = res; reject = rej; }); return { promise, resolve, reject }; })()");
            bindings.putMember("__hostCall", (java.util.function.BiFunction<Object, Object, Object>) (rawName, rawArgs) -> {
                String name = String.valueOf(rawName);
                Map<String, Object> args = toJavaMap(toJavaObject(rawArgs));
                Value pair = newPromise.execute();
                Value resolve = pair.getMember("resolve");
                Value reject = pair.getMember("reject");
                worker.execute(() -> {
                    if (abandoned.get()) {
                        return;
                    }
                    try {
                        String json = toJson(host.call(name, args));
                        completions.add(() -> resolve.execute(json));
                    } catch (Throwable e) {
                        String message = scriptMessage(e);
                        completions.add(() -> reject.execute(newError(context, message)));
                    }
                });
                return pair.getMember("promise");
            });
            bindings.putMember("__platform", platform());

            // Node globals GraalJS lacks (setTimeout, TextEncoder, ...), so a script behaves
            // the same as under the Node runner of the other SDKs. Timers only enqueue; the
            // callback runs on the engine thread from the polling loop.
            java.util.Map<Integer, java.util.concurrent.ScheduledFuture<?>> timers = new java.util.concurrent.ConcurrentHashMap<>();
            java.util.concurrent.atomic.AtomicInteger timerIds = new java.util.concurrent.atomic.AtomicInteger();
            bindings.putMember("__setTimer", (ProxyExecutable) arguments -> {
                Value callback = arguments[0];
                long delay = Math.max(0L, arguments[1].fitsInInt() ? arguments[1].asInt() : (long) arguments[1].asDouble());
                boolean repeat = arguments[2].asBoolean();
                Value[] extra = new Value[(int) arguments[3].getArraySize()];
                for (int i = 0; i < extra.length; i++) {
                    extra[i] = arguments[3].getArrayElement(i);
                }
                int id = timerIds.incrementAndGet();
                Runnable fire = () -> completions.add(() -> callback.execute(extra));
                java.util.concurrent.ScheduledFuture<?> future = repeat
                        ? timer.scheduleAtFixedRate(fire, delay, Math.max(1L, delay), java.util.concurrent.TimeUnit.MILLISECONDS)
                        : timer.schedule(fire, delay, java.util.concurrent.TimeUnit.MILLISECONDS);
                timers.put(id, future);
                return id;
            });
            bindings.putMember("__clearTimer", (ProxyExecutable) arguments -> {
                Value id = arguments[0];
                if (id.fitsInInt()) {
                    java.util.concurrent.ScheduledFuture<?> future = timers.remove(id.asInt());
                    if (future != null) {
                        future.cancel(false);
                    }
                }
                return null;
            });
            bindings.putMember("__queueMicrotask", (ProxyExecutable) arguments -> {
                Value callback = arguments[0];
                completions.add(callback::execute);
                return null;
            });
            context.eval("js", HOST_SHIM);

            // The script promise settles into a Java future; the engine thread keeps pumping the
            // event loop (safepoint) so sub-call promises and `then` callbacks can run.
            CompletableFuture<Object> settled = new CompletableFuture<>();
            bindings.putMember("__resolve", (ProxyExecutable) arguments -> {
                settled.complete(arguments[0].isNull() ? null : arguments[0].asString());
                return null;
            });
            bindings.putMember("__reject", (ProxyExecutable) arguments -> {
                Value error = arguments[0];
                String message;
                try {
                    error.throwException();
                    message = String.valueOf(error);
                } catch (Exception e) {
                    message = scriptMessage(e);
                }
                if (error.hasMembers() && error.getMember("message") != null
                        && error.getMember("message").isString()) {
                    message = error.getMember("message").asString();
                }
                settled.completeExceptionally(new ScriptFailure(message));
                return null;
            });
            context.eval("js", "globalThis.__done = { resolve: (v) => __resolve(v), reject: (e) => __reject(e) };");
            try {
                context.eval("js", "(async function (__host) {\n" + PRELUDE + "\n" + code
                        + "\n})({ call: __hostCall }).then((value) => __done.resolve("
                        + "value === undefined ? null : JSON.stringify(value)),"
                        + " (error) => __done.reject(error));");
            } catch (Exception e) {
                throw new CodeModeException("代码模式脚本执行失败： " + scriptMessage(e), e);
            }
            String encoded;
            try {
                while (!settled.isDone()) {
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        throw new CodeModeException("代码模式脚本已取消");
                    }
                    if (System.nanoTime() - deadlineNanos >= 0) {
                        throw new CodeModeException("代码模式脚本执行超时");
                    }
                    Runnable completion;
                    while ((completion = completions.poll()) != null) {
                        completion.run();
                    }
                    context.safepoint();
                    Thread.sleep(5);
                }
                encoded = (String) settled.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CodeModeException("代码模式脚本已取消", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof ScriptFailure failure) {
                    throw new CodeModeException("代码模式脚本执行失败： " + failure.getMessage(), failure);
                }
                throw new CodeModeException("代码模式脚本执行失败： " + scriptMessage(cause), cause);
            }
            try {
                return encoded == null ? null : MAPPER.readTree(encoded);
            } catch (IOException e) {
                throw new CodeModeException("代码模式返回值无法序列化", e);
            }
        } finally {
            abandoned.set(true);
            timer.shutdownNow();
        }
    }

    /**
     * The Node globals the prelude and scripts rely on that GraalJS does not provide. Pure
     * JS implementations of TextEncoder/TextDecoder/atob/btoa; structuredClone is a JSON
     * round trip (plain data only). Network access (fetch) is deliberately not provided:
     * scripts call tools instead.
     */
    private static final String HOST_SHIM = """
            globalThis.setTimeout = (callback, ms, ...args) => __setTimer(callback, Number(ms) || 0, false, args);
            globalThis.setInterval = (callback, ms, ...args) => __setTimer(callback, Math.max(1, Number(ms) || 1), true, args);
            globalThis.setImmediate = (callback, ...args) => __setTimer(callback, 0, false, args);
            globalThis.clearTimeout = (id) => __clearTimer(id);
            globalThis.clearInterval = (id) => __clearTimer(id);
            globalThis.queueMicrotask = (callback) => __queueMicrotask(callback);
            globalThis.structuredClone = (value) => JSON.parse(JSON.stringify(value));
            globalThis.btoa = (text) => {
              const bytes = new TextEncoder().encode(String(text));
              const table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
              let out = "";
              for (let i = 0; i < bytes.length; i += 3) {
                const a = bytes[i], b = bytes[i + 1], c = bytes[i + 2];
                out += table[a >> 2] + table[((a & 3) << 4) | ((b ?? 0) >> 4)]
                  + (b === undefined ? "=" : table[((b & 15) << 2) | ((c ?? 0) >> 6)])
                  + (c === undefined ? "=" : table[c & 63]);
              }
              return out;
            };
            globalThis.atob = (encoded) => {
              const table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
              const text = String(encoded).replace(/=+$/, "");
              const bytes = [];
              let buffer = 0, bits = 0;
              for (const ch of text) {
                buffer = (buffer << 6) | table.indexOf(ch);
                bits += 6;
                if (bits >= 8) {
                  bits -= 8;
                  bytes.push((buffer >> bits) & 255);
                }
              }
              return new TextDecoder().decode(new Uint8Array(bytes));
            };
            globalThis.TextEncoder = class TextEncoder {
              encode(text) {
                const out = [];
                for (const ch of String(text)) {
                  const cp = ch.codePointAt(0);
                  if (cp < 0x80) out.push(cp);
                  else if (cp < 0x800) out.push(0xC0 | (cp >> 6), 0x80 | (cp & 63));
                  else if (cp < 0x10000) out.push(0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63));
                  else out.push(0xF0 | (cp >> 18), 0x80 | ((cp >> 12) & 63), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63));
                }
                return new Uint8Array(out);
              }
            };
            globalThis.TextDecoder = class TextDecoder {
              decode(bytes) {
                const input = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
                let out = "";
                for (let i = 0; i < input.length;) {
                  const b0 = input[i++];
                  let cp;
                  if (b0 < 0x80) cp = b0;
                  else if ((b0 & 0xE0) === 0xC0) cp = ((b0 & 31) << 6) | (input[i++] & 63);
                  else if ((b0 & 0xF0) === 0xE0) cp = ((b0 & 15) << 12) | ((input[i++] & 63) << 6) | (input[i++] & 63);
                  else cp = ((b0 & 7) << 18) | ((input[i++] & 63) << 12) | ((input[i++] & 63) << 6) | (input[i++] & 63);
                  out += String.fromCodePoint(cp);
                }
                return out;
              }
            };
            """;


    /** Serializes a host value (JsonNode, Map, List, String, ...) to JSON text. */
    public static String toJson(Object value) throws Exception {
        if (value instanceof JsonNode node) {
            return node.toString();
        }
        return MAPPER.writeValueAsString(value);
    }

    static Map<String, Object> toJavaMap(Value value) {
        Map<String, Object> result = new HashMap<>();
        if (value == null || !value.hasMembers()) {
            return result;
        }
        for (String key : value.getMemberKeys()) {
            result.put(key, toJava(value.getMember(key)));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> toJavaMap(Object value) {
        Object converted = toJavaObject(value);
        if (converted instanceof Map<?, ?> map) {
            Map<String, Object> result = new HashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return result;
        }
        return new HashMap<>();
    }

    /**
     * Converts a host-side argument value: GraalJS hands JS objects to Java functions as
     * {@code Map}/{@code List} proxies rather than {@link Value}s, so nested values are
     * converted through the Java collection view.
     */
    static Object toJavaObject(Object value) {
        if (value instanceof Value v) {
            return toJava(v);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new HashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), toJavaObject(entry.getValue()));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) {
                result.add(toJavaObject(item));
            }
            return result;
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof String
                || value == null) {
            return value;
        }
        return String.valueOf(value);
    }

    /** Deep-converts a GraalJS value into JSON-compatible Java values. */
    static Object toJava(Value value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.fitsInInt()) {
            return value.asInt();
        }
        if (value.isNumber()) {
            return value.asDouble();
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.hasArrayElements()) {
            List<Object> list = new ArrayList<>();
            long size = value.getArraySize();
            for (long i = 0; i < size; i++) {
                list.add(toJava(value.getArrayElement(i)));
            }
            return list;
        }
        if (value.hasMembers()) {
            return toJavaMap(value);
        }
        return value.toString();
    }

    private static Value newError(Context context, String message) {
        Value constructor = context.eval("js", "Error");
        return constructor.newInstance(message);
    }

    private static String scriptMessage(Throwable error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            return "win32";
        }
        if (os.contains("mac")) {
            return "darwin";
        }
        return "linux";
    }

    /** Script-level failure carrying the model-facing message. */
    static final class ScriptFailure extends Exception {
        ScriptFailure(String message) {
            super(message);
        }
    }
}
