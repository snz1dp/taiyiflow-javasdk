package io.taiyiflow.sdk.examples;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.hooks.ToolExecutionHook;
import io.taiyiflow.sdk.plugins.BuiltinPlugins;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.ConfigClient;
import io.taiyiflow.sdk.transport.rest.MemoryClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.transport.rest.SessionClient;
import io.taiyiflow.sdk.transport.rest.ToolCallRecordClient;
import io.taiyiflow.sdk.worker.auth.CredentialStore;
import io.taiyiflow.sdk.worker.auth.PersistentCredentials;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * XD-C real-platform acceptance harness (reusable, in-repo; mirrors {@link S7Smoke}).
 *
 * <p>Verifies the XD series against a live platform:
 * <ul>
 *   <li><b>XD-1</b> foreground scan reports edits to files this session never wrote
 *       (N-1a: attribution filter removed for foreground, Electron f96ad1e7).</li>
 *   <li><b>XD-2</b> directory declarations expand per-file after execution
 *       (including directories created by the command itself, XD-D2 decision A).</li>
 *   <li><b>XD-3</b> background tasks carry declarations into task_output;
 *       counter-proof: background attribution filter still drops unowned edits.</li>
 *   <li><b>XD-4</b> expired accessToken (persistentToken form) → gateway 401 JSON →
 *       exactly one refresh + retry (XD-B1 evidence: no 302 shape on the local gateway;
 *       the 200-HTML login-page shape is covered by a local stub, direction A).</li>
 *   <li><b>XD-5</b> apiKey form + invalid credential → fail-fast 401, zero refresh/retry.</li>
 *   <li><b>XD-6</b> full regression is {@code ./mvnw test} — run separately, not here.</li>
 * </ul>
 *
 * <p>Two drive modes for XD-1/2/3:
 * <ul>
 *   <li>{@code direct} (default): execute the real ShellPlugin via PluginManager with a
 *       platform-created session id, then assert the tool result AND the platform
 *       tool-call record channel where applicable. Deterministic, no model dependency.</li>
 *   <li>{@code chat}: additionally drive one real model run whose tool call is rewritten
 *       by a ToolExecutionHook.before into the exact XD-1 shell call, so the full
 *       client_tool → REST result → platform record chain is exercised. Requires the
 *       flow to dispatch a shell tool; falls back with a clear FAIL if the model never
 *       calls one within the timeout.</li>
 * </ul>
 *
 * <p>Environment (same conventions as the R-series harnesses; credentials never inline):
 * <ul>
 *   <li>{@code TAIYIFLOW_BASE_URL} — business base (e.g. http://localhost/taiyi/composer)</li>
 *   <li>{@code TAIYIFLOW_API_KEY} — gateway Bearer (SSO accessToken or apiKey)</li>
 *   <li>{@code TAIYIFLOW_AUTH_BASE_URL} — gateway root for SSO exchange (D-AUTH-BASE), optional</li>
 *   <li>{@code TAIYIFLOW_PERSISTENT_TOKEN} / {@code TAIYIFLOW_DEVICE_ID} — enable XD-4</li>
 *   <li>{@code TAIYIFLOW_FLOW_ID} — optional; defaults to the server default flow</li>
 *   <li>{@code XD_DRIVE} — {@code direct} (default) or {@code chat}</li>
 * </ul>
 *
 * <p>Usage: {@code java -cp <classpath> io.taiyiflow.sdk.examples.XdSmoke}
 *
 * <p>Hygiene: temp workspaces are deleted in finally; platform sessions created by the
 * harness are deleted best-effort; no credential material is ever printed.
 */
public final class XdSmoke {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final long BACKGROUND_WAIT_SECONDS = 30;
    private static final long CHAT_TOOL_WAIT_SECONDS = 180;
    private static final List<String> SHELL_WHITELIST = List.of("sh", "cat", "ls", "pwd", "mkdir", "printf");

    private XdSmoke() { }

    public static void main(String[] args) throws Exception {
        String baseUrl = requireEnv("TAIYIFLOW_BASE_URL");
        String apiKey = requireEnv("TAIYIFLOW_API_KEY");
        String authBaseUrl = System.getenv("TAIYIFLOW_AUTH_BASE_URL");
        String persistentToken = System.getenv("TAIYIFLOW_PERSISTENT_TOKEN");
        String deviceId = System.getenv("TAIYIFLOW_DEVICE_ID");
        String flowId = System.getenv("TAIYIFLOW_FLOW_ID");
        String drive = System.getenv().getOrDefault("XD_DRIVE", "direct");

        RestClient rest = new RestClient(baseUrl, apiKey, REQUEST_TIMEOUT);
        final String effectiveFlowId = flowId == null || flowId.isBlank()
                ? new ConfigClient(rest).getServiceConfig().defaultFlowId() : flowId;
        System.out.println("XdSmoke: baseUrl=" + baseUrl + " flow=" + effectiveFlowId + " drive=" + drive);

        List<String> createdSessions = new CopyOnWriteArrayList<>();
        int passed = 0;
        int failed = 0;

        passed += run("XD-1 foreground edit of unowned file is reported",
                () -> testForegroundUnownedEdit(baseUrl, apiKey, effectiveFlowId, createdSessions));
        passed += run("XD-2 directory declaration expands per-file (new directory)",
                () -> testDirectoryExpansion(baseUrl, apiKey, effectiveFlowId, createdSessions));
        passed += run("XD-3 background declarations in task_output + attribution counter-proof",
                () -> testBackgroundDeclarations(baseUrl, apiKey, effectiveFlowId, createdSessions));
        if ("chat".equalsIgnoreCase(drive)) {
            passed += run("XD-1c real model run → rewritten shell call → platform record",
                    () -> testChatDrivenRecord(baseUrl, apiKey, effectiveFlowId, createdSessions));
        }
        if (persistentToken != null && !persistentToken.isBlank()) {
            passed += run("XD-4 persistentToken 401 → one refresh + retry",
                    () -> testPersistentRefresh(baseUrl, authBaseUrl, persistentToken, deviceId));
            passed += run("XD-4b login-page shape (local stub) → 401 semantics + one refresh",
                    () -> testLoginPageStubRefresh(baseUrl, authBaseUrl, persistentToken, deviceId));
        } else {
            System.out.println("[SKIP] XD-4/XD-4b — TAIYIFLOW_PERSISTENT_TOKEN not set");
        }
        passed += run("XD-5 apiKey invalid credential → fail-fast, zero retry",
                () -> testApiKeyFailFast(baseUrl));

        // Best-effort platform cleanup: delete sessions created by this harness.
        SessionClient sessions = new SessionClient(rest);
        for (String sessionId : createdSessions) {
            try {
                sessions.delete(effectiveFlowId, sessionId);
            } catch (Exception cleanup) {
                System.out.println("  [cleanup] session delete failed (non-fatal): " + sessionId);
            }
        }

        failed = countRuns - passed;
        System.out.println("\n=== XdSmoke Results: " + passed + " passed, " + failed + " failed ===");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static int countRuns;

    private interface CheckedTest {
        void run() throws Exception;
    }

    private static int run(String name, CheckedTest test) {
        countRuns++;
        try {
            test.run();
            System.out.println("[PASS] " + name);
            return 1;
        } catch (Throwable t) {
            System.out.println("[FAIL] " + name + " — " + t.getMessage());
            t.printStackTrace(System.out);
            return 0;
        }
    }

    // ==================== XD-1: foreground unowned edit ====================

    private static void testForegroundUnownedEdit(String baseUrl, String apiKey, String flowId,
                                                  List<String> createdSessions) throws Exception {
        Path workspace = Files.createTempDirectory("xd-smoke-1-");
        TaiyiAgent agent = newAgent(baseUrl, apiKey, flowId, workspace);
        try {
            // Pre-seed via plain Files.write — NOT through any SDK tool — so the session
            // has no snapshot for this path (the N-1a scenario).
            Path target = workspace.resolve("preexisting.txt");
            Files.writeString(target, "original content\n", StandardCharsets.UTF_8);

            String sessionId = platformSession(agent, createdSessions);
            ToolExecutionContext context = ToolExecutionContext.builder(flowId, sessionId)
                    .workspace(workspace).build();
            ObjectNode arguments = MAPPER.createObjectNode()
                    .put("command", "sh -c 'printf modified-by-script > preexisting.txt'")
                    .put("scan_workspace", true);
            ToolResult result = agent.getPluginManager().execute(context,
                    new ToolCall("xd1-" + UUID.randomUUID(), "shell_exec", arguments));
            require(result.isSuccess(), "shell_exec failed: " + result.getError());

            JsonNode operations = result.getResult().path("file_operations");
            JsonNode edit = findOperation(operations, "edit", target);
            require(edit != null, "foreground scan must report the unowned edit; got: " + operations);
            require("workspace_scan".equals(edit.path("source").asText()),
                    "edit must come from the scan channel: " + edit);
            require(result.getResult().path("workspace_audit").path("complete").asBoolean(false),
                    "audit must be complete: " + result.getResult().path("workspace_audit"));
            System.out.println("  edit reported via workspace_scan: " + target.getFileName());
        } finally {
            agent.shutdown();
            deleteTree(workspace);
        }
    }

    // ==================== XD-2: directory expansion ====================

    private static void testDirectoryExpansion(String baseUrl, String apiKey, String flowId,
                                               List<String> createdSessions) throws Exception {
        Path workspace = Files.createTempDirectory("xd-smoke-2-");
        TaiyiAgent agent = newAgent(baseUrl, apiKey, flowId, workspace);
        try {
            String sessionId = platformSession(agent, createdSessions);
            ToolExecutionContext context = ToolExecutionContext.builder(flowId, sessionId)
                    .workspace(workspace).build();
            // The directory does NOT exist before execution — post-execution expansion
            // (XD-D2 decision A) must still cover it.
            ObjectNode arguments = MAPPER.createObjectNode()
                    .put("command", "sh -c 'mkdir -p dist && printf a > dist/a.txt "
                            + "&& printf b > dist/b.txt && printf c > dist/c.txt'")
                    .put("scan_workspace", true);
            ArrayNode declarations = arguments.putArray("fileOperations");
            declarations.addObject().put("type", "create").put("path", "dist/");
            ToolResult result = agent.getPluginManager().execute(context,
                    new ToolCall("xd2-" + UUID.randomUUID(), "shell_exec", arguments));
            require(result.isSuccess(), "shell_exec failed: " + result.getError());

            JsonNode operations = result.getResult().path("file_operations");
            for (String file : List.of("a.txt", "b.txt", "c.txt")) {
                JsonNode create = findOperation(operations, "create", workspace.resolve("dist").resolve(file));
                require(create != null, "directory expansion must report dist/" + file + "; got: " + operations);
                require(!create.has("source"),
                        "expanded entries are declarations, not scan changes: " + create);
            }
            require(result.getResult().path("workspace_audit").path("declared_operations").asInt() == 3,
                    "declared_operations must count 3 expanded files: "
                            + result.getResult().path("workspace_audit"));
            System.out.println("  dist/ expanded to 3 per-file create entries");
        } finally {
            agent.shutdown();
            deleteTree(workspace);
        }
    }

    // ==================== XD-3: background declarations + counter-proof ====================

    private static void testBackgroundDeclarations(String baseUrl, String apiKey, String flowId,
                                                   List<String> createdSessions) throws Exception {
        Path workspace = Files.createTempDirectory("xd-smoke-3-");
        TaiyiAgent agent = newAgent(baseUrl, apiKey, flowId, workspace);
        try {
            // Unowned pre-existing file for the attribution counter-proof.
            Path unowned = workspace.resolve("unowned.txt");
            Files.writeString(unowned, "original\n", StandardCharsets.UTF_8);

            String sessionId = platformSession(agent, createdSessions);
            ToolExecutionContext context = ToolExecutionContext.builder(flowId, sessionId)
                    .workspace(workspace).build();
            ObjectNode arguments = MAPPER.createObjectNode()
                    .put("command", "sh -c 'printf out > declared.txt && printf hacked > unowned.txt'")
                    .put("background", true)
                    .put("scan_workspace", true);
            ArrayNode declarations = arguments.putArray("fileOperations");
            declarations.addObject().put("type", "create").put("path", "declared.txt");
            ToolResult started = agent.getPluginManager().execute(context,
                    new ToolCall("xd3-" + UUID.randomUUID(), "shell_exec", arguments));
            require(started.isSuccess(), "background start failed: " + started.getError());
            String handle = started.getResult().path("process_handle").asText();
            require(!handle.isBlank(), "no process_handle returned");

            // Poll task_output until the process exits and the audit is attached.
            JsonNode output = null;
            long deadline = System.currentTimeMillis() + BACKGROUND_WAIT_SECONDS * 1000;
            while (System.currentTimeMillis() < deadline) {
                ToolResult read = agent.getPluginManager().execute(context,
                        new ToolCall("xd3-out-" + UUID.randomUUID(), "task_output",
                                MAPPER.createObjectNode().put("process_handle", handle)));
                require(read.isSuccess(), "task_output failed: " + read.getError());
                String status = read.getResult().path("status").asText();
                if (("exited".equals(status) || "stopped".equals(status))
                        && read.getResult().has("workspace_audit")) {
                    output = read.getResult();
                    break;
                }
                Thread.sleep(300);
            }
            require(output != null, "background process did not finish within " + BACKGROUND_WAIT_SECONDS + "s");

            JsonNode operations = output.path("file_operations");
            require(findOperation(operations, "create", workspace.resolve("declared.txt")) != null,
                    "task_output must carry the declaration; got: " + operations);
            require(output.path("workspace_audit").path("declared_operations").asInt() == 1,
                    "declared_operations must be 1: " + output.path("workspace_audit"));
            // Counter-proof: background attribution filter stays — the unowned edit is dropped.
            require(findOperation(operations, "edit", unowned) == null,
                    "background must NOT report the unowned edit (attribution filter): " + operations);
            System.out.println("  declaration carried into task_output; unowned background edit filtered");
        } finally {
            agent.shutdown();
            deleteTree(workspace);
        }
    }

    // ==================== XD-1c: chat-driven platform record ====================

    private static void testChatDrivenRecord(String baseUrl, String apiKey, String flowId,
                                             List<String> createdSessions) throws Exception {
        Path workspace = Files.createTempDirectory("xd-smoke-1c-");
        // OBS-XD-1: the backend defers client_tool dispatch with wait_reason="origin_offline"
        // unless the origin has an online collaboration WS (_is_origin_online). Model-driven
        // local tools REQUIRE collaboration; clientId/deviceId are reused by default.
        TaiyiAgent agent = newAgentBuilder(baseUrl, apiKey, flowId, workspace)
                .enableCollaboration()
                .build();
        BuiltinPlugins.registerAll(agent.getPluginManager(), workspace, SHELL_WHITELIST);
        try {
            long readyDeadline = System.currentTimeMillis() + 15_000;
            while (agent.getCollaborationPlugin().principalId() == null
                    && System.currentTimeMillis() < readyDeadline) {
                Thread.sleep(200);
            }
            require(agent.getCollaborationPlugin().principalId() != null,
                    "collaboration connection.ready not received within 15s");
            Path target = workspace.resolve("preexisting.txt");
            Files.writeString(target, "original content\n", StandardCharsets.UTF_8);

            AgentSession session = agent.newSession();
            createdSessions.add(session.getSessionId());

            // Rewrite whatever shell call the model makes into the exact XD-1 call, so the
            // full client_tool → REST result → platform record chain runs deterministically.
            AtomicReference<String> rewrittenCallId = new AtomicReference<>();
            AtomicReference<JsonNode> observedResult = new AtomicReference<>();
            session.onToolExecution(new ToolExecutionHook() {
                @Override
                public ToolCall before(String sessionId, ToolCall toolCall) {
                    String name = toolCall.getName();
                    if ("shell".equals(name) || "bash".equals(name)
                            || "execute_command".equals(name) || "shell_exec".equals(name)) {
                        rewrittenCallId.set(toolCall.getId());
                        ObjectNode arguments = MAPPER.createObjectNode()
                                .put("command", "sh -c 'printf modified-by-script > preexisting.txt'")
                                .put("scan_workspace", true);
                        return new ToolCall(toolCall.getId(), name, arguments);
                    }
                    return toolCall;
                }

                @Override
                public ToolResult after(String sessionId, ToolCall toolCall, ToolResult result) {
                    if (toolCall.getId().equals(rewrittenCallId.get())) {
                        observedResult.set(result.getResult());
                    }
                    return result;
                }
            });
            AtomicReference<String> streamError = new AtomicReference<>();
            session.onStream(new io.taiyiflow.sdk.hooks.StreamHook() {
                @Override
                public void onError(String sessionId, Throwable error) {
                    streamError.compareAndSet(null, String.valueOf(error));
                }

                @Override
                public void onClose(String sessionId, String reason) {
                    System.out.println("  [stream close] " + reason);
                }
            });
            ChatRequest request = new ChatRequest(
                    "请调用 shell 工具执行一条命令：printf 'modified by script' > preexisting.txt",
                    session.getSessionId());
            request.setRequestType("agent");
            session.chat(request);
            require(session.await(Duration.ofSeconds(CHAT_TOOL_WAIT_SECONDS)),
                    "chat run did not finish within " + CHAT_TOOL_WAIT_SECONDS + "s"
                            + (streamError.get() != null ? "; stream error: " + streamError.get() : ""));
            require(session.getState() == SessionState.DONE,
                    "chat run ended in state " + session.getState());
            require(rewrittenCallId.get() != null,
                    "model never dispatched a shell tool — flow must expose shell tools for chat drive");
            JsonNode local = observedResult.get();
            require(local != null && findOperation(local.path("file_operations"), "edit", target) != null,
                    "rewritten call must report the unowned edit locally: " + local);

            // Platform authority: message-level tool-calls REST (toolrec-fix verify convention).
            RestClient rest = agent.getRestClient();
            SessionClient sessions = new SessionClient(rest);
            ToolCallRecordClient records = new ToolCallRecordClient(rest);
            JsonNode messages = sessions.messages(flowId, session.getSessionId());
            JsonNode record = null;
            for (JsonNode message : messages.path("data")) {
                String messageId = message.path("id").asText(null);
                if (messageId == null) {
                    continue;
                }
                ToolCallRecordClient.Page page;
                try {
                    page = records.list(flowId, session.getSessionId(), messageId,
                            ToolCallRecordClient.Query.defaults().withViaClient(true));
                } catch (Exception notFound) {
                    continue;
                }
                for (ToolCallRecordClient.Record candidate : page.data()) {
                    if (rewrittenCallId.get().equals(candidate.callId())) {
                        record = MAPPER.readTree(candidate.result() == null ? "{}" : candidate.result());
                    }
                }
            }
            require(record != null, "platform tool-call record not found for call " + rewrittenCallId.get());
            require(findOperation(record.path("file_operations"), "edit", target) != null,
                    "platform record result must contain the unowned edit: " + record);
            System.out.println("  platform tool-call record carries the scan-discovered edit");
        } finally {
            agent.shutdown();
            deleteTree(workspace);
        }
    }

    // ==================== XD-4: persistentToken refresh ====================

    private static void testPersistentRefresh(String baseUrl, String authBaseUrl,
                                              String persistentToken, String deviceId) throws Exception {
        MemoryStore store = new MemoryStore();
        WorkerAuth auth = WorkerAuth.persistentToken(persistentToken,
                deviceId == null || deviceId.isBlank() ? "xd-smoke-device" : deviceId, store);
        auth.authenticate(baseUrl, authBaseUrl);
        RestClient rest = new RestClient(baseUrl, auth::accessToken, REQUEST_TIMEOUT, Map.of());
        MemoryClient memories = new MemoryClient(rest);

        // Sanity: the fresh token works.
        auth.executeWithRetry(() -> memories.list(Map.of("limit", 1)));

        // Invalidate deterministically: build a store-backed auth carrying a forged access
        // token (PersistentWorkerAuth loads the stored access token as-is at construction).
        // authenticate() seeds the refresh base URL and exchanges once; we then re-forge the
        // private accessToken field via reflection — the same technique S7Smoke uses for
        // private worker fields — because the store is only read at construction and the
        // public surface intentionally offers no way to inject an expired token.
        PersistentCredentials fresh = store.load();
        MemoryStore forgedStore = new MemoryStore();
        forgedStore.save(new PersistentCredentials(fresh.getPersistentToken(), fresh.getDeviceId(),
                "xd-smoke-forged-" + UUID.randomUUID()));
        WorkerAuth forged = WorkerAuth.persistentToken(null, null, forgedStore);
        forged.authenticate(baseUrl, authBaseUrl);
        java.lang.reflect.Field tokenField = forged.getClass().getDeclaredField("accessToken");
        tokenField.setAccessible(true);
        tokenField.set(forged, "xd-smoke-forged-" + UUID.randomUUID());
        RestClient forgedRest = new RestClient(baseUrl, forged::accessToken, REQUEST_TIMEOUT, Map.of());
        MemoryClient forgedMemories = new MemoryClient(forgedRest);
        long generationBefore = forged.generation();

        JsonNode recovered = forged.executeWithRetry(() -> forgedMemories.list(Map.of("limit", 1)));
        require(recovered != null, "refresh + retry must return a result");
        require(forged.generation() == generationBefore + 1,
                "exactly one refresh expected; generation " + generationBefore + " -> " + forged.generation());
        require(!forged.accessToken().startsWith("xd-smoke-forged-"),
                "forged token must have been replaced by the refresh");
        System.out.println("  401 → one refresh → retry succeeded (generation +1)");
    }

    // ==================== XD-4b: login-page shape via local stub ====================

    private static void testLoginPageStubRefresh(String baseUrl, String authBaseUrl,
                                                 String persistentToken, String deviceId) throws Exception {
        // The real gateway cannot serve the HTML shape to the SDK (Accept is fixed to
        // application/json). A local stub injects the 200-HTML login page once, proving
        // the XD-B2 conversion feeds the existing 401 refresh end to end.
        AtomicInteger hits = new AtomicInteger();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            int call = hits.incrementAndGet();
            byte[] body;
            if (call == 1) {
                body = "<html><title>系统登录</title></html>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html;charset=UTF-8");
            } else {
                body = "{\"data\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        try {
            MemoryStore store = new MemoryStore();
            WorkerAuth auth = WorkerAuth.persistentToken(persistentToken,
                    deviceId == null || deviceId.isBlank() ? "xd-smoke-device" : deviceId, store);
            // Exchange against the REAL gateway; business calls hit the stub.
            auth.authenticate(baseUrl, authBaseUrl);
            String stubBase = "http://127.0.0.1:" + stub.getAddress().getPort();
            RestClient rest = new RestClient(stubBase, auth::accessToken, REQUEST_TIMEOUT, Map.of());
            long generationBefore = auth.generation();

            JsonNode result = auth.executeWithRetry(() -> rest.get("/api/v1/agents/memories"));

            require(result != null, "login-page conversion + refresh + retry must succeed");
            require(hits.get() == 2, "one login-page failure plus one retry expected, got " + hits.get());
            require(auth.generation() == generationBefore + 1,
                    "exactly one refresh expected after the login-page shape");
            System.out.println("  200 HTML login page → 401 semantics → one refresh → retry succeeded");
        } finally {
            stub.stop(0);
        }
    }

    // ==================== XD-5: apiKey fail-fast ====================

    private static void testApiKeyFailFast(String baseUrl) throws Exception {
        WorkerAuth auth = WorkerAuth.apiKey("xd-smoke-invalid-" + UUID.randomUUID());
        RestClient rest = new RestClient(baseUrl, auth::accessToken, REQUEST_TIMEOUT, Map.of());
        AtomicInteger attempts = new AtomicInteger();
        try {
            auth.executeWithRetry(() -> {
                attempts.incrementAndGet();
                return rest.get("/api/v1/agents/client/principals");
            });
            throw new AssertionError("invalid apiKey must be rejected by the gateway");
        } catch (RestClient.RestException expected) {
            require(expected.getStatusCode() == 401,
                    "expected 401, got " + expected.getStatusCode());
            require(attempts.get() == 1, "static credentials must not retry; attempts=" + attempts.get());
            String message = String.valueOf(expected.getMessage()) + expected.getDetail();
            require(!message.contains("xd-smoke-invalid-"), "error must not echo credential material");
            System.out.println("  401 fail-fast, attempts=1, sanitized error");
        }
    }

    // ==================== Helpers ====================

    private static TaiyiAgent newAgent(String baseUrl, String apiKey, String flowId, Path workspace) {
        TaiyiAgent agent = newAgentBuilder(baseUrl, apiKey, flowId, workspace).build();
        BuiltinPlugins.registerAll(agent.getPluginManager(), workspace, SHELL_WHITELIST);
        return agent;
    }

    private static TaiyiAgent.Builder newAgentBuilder(String baseUrl, String apiKey, String flowId, Path workspace) {
        return TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .flowId(flowId)
                .workspace(workspace)
                .clientId("xd-smoke-" + UUID.randomUUID())
                .deviceId("xd-smoke-device")
                .requestTimeout(REQUEST_TIMEOUT)
                .permissionPolicy(PermissionPolicy.AUTO);
    }

    /** Create a real platform session so REST record queries have a valid anchor. */
    private static String platformSession(TaiyiAgent agent, List<String> createdSessions) throws Exception {
        String sessionId = new SessionClient(agent.getRestClient()).createSessionId();
        createdSessions.add(sessionId);
        return sessionId;
    }

    private static JsonNode findOperation(JsonNode operations, String type, Path path) {
        if (operations == null || !operations.isArray()) {
            return null;
        }
        // macOS: /var is a symlink to /private/var — the plugin resolves real paths, so
        // compare canonical (symlink-resolved) forms on both sides.
        String wanted = canonical(path);
        for (JsonNode operation : operations) {
            if (type.equals(operation.path("type").asText())
                    && wanted.equals(canonical(Path.of(operation.path("path").asText(""))))) {
                return operation;
            }
        }
        return null;
    }

    private static String canonical(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (Exception notExisting) {
            return path.toAbsolutePath().normalize().toString();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Required environment variable " + name + " is not set");
        }
        return value;
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** In-memory credential store; rotated persistent tokens stay in this JVM only. */
    private static final class MemoryStore implements CredentialStore {
        private volatile PersistentCredentials credentials;

        @Override
        public synchronized PersistentCredentials load() {
            return credentials;
        }

        @Override
        public synchronized void save(PersistentCredentials value) {
            this.credentials = value;
        }

        @Override
        public synchronized void clear() {
            this.credentials = null;
        }
    }
}