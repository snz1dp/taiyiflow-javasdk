package io.taiyiflow.sdk.browser;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowserRuntimeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> ACTIONS = List.of(
            "tabs_context", "tabs_create", "navigate", "set_view_size", "wait_for", "click", "type",
            "hover", "scroll", "select_option", "press_key", "get_element_info", "get_element_ref",
            "screenshot", "read_text", "read_console", "execute_js");

    @Test
    void disabledModeDoesNotCreateRuntimeOrRegisterTools() {
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(), BrowserSettings.disabled());
        assertNull(runtime);
        assertTrue(plugins.getDefinitions().isEmpty());
    }

    @Test
    void registersAllToolsAndSetBrowserTypeIsExplicitlyUnsupported() {
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS).build());
        try {
            assertEquals(ACTIONS.size() + 1, plugins.getDefinitions().size());
            ACTIONS.forEach(action -> assertTrue(plugins.hasHandler("taiyiflow-in-chrome__" + action)));
            assertTrue(plugins.hasHandler("taiyiflow-in-chrome__set_browser_type"));

            ToolResult unsupported = plugins.execute(context("flow-a", "session-a"),
                    new ToolCall("1", "taiyiflow-in-chrome__set_browser_type",
                            MAPPER.createObjectNode().put("os", "android").put("browser", "chrome")));
            assertFalse(unsupported.isSuccess());
            assertTrue(unsupported.getError().contains("not supported (Chromium-only)"), unsupported::getError);
            assertTrue(unsupported.getError().contains("Do not retry"), unsupported::getError);

            ToolResult result = plugins.execute(context("flow-a", "session-a"),
                    new ToolCall("1", "taiyiflow-in-chrome__tabs_context", MAPPER.createObjectNode()));

            assertTrue(result.isSuccess(), result::getError);
            assertEquals(0, result.getResult().path("tabs").size());
            assertEquals("HEADLESS", result.getResult().path("mode").asText());
            assertEquals("chromium", result.getResult().path("browser_type").asText());
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void browserToolsNeverTrustModelSuppliedFlowOrSessionIdentity() {
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS).build());
        try {
            ToolResult result = plugins.execute(ToolExecutionContext.standalone("model-session"),
                    new ToolCall("1", "taiyiflow-in-chrome__tabs_create", MAPPER.createObjectNode()
                            .put("flow_id", "forged-flow").put("session_id", "forged-session")));

            assertFalse(result.isSuccess());
            assertTrue(result.getError().contains("trusted flowId and sessionId"));
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void executeJsHasAnIndependentSwitchEvenWhenOtherBrowserToolsAreEnabled() {
        assertFalse(BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS).build().isExecuteJsEnabled());
        assertTrue(BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS)
                .executeJsEnabled(true).build().isExecuteJsEnabled());
    }

    @Test
    void remoteSettingsRedactQueryAndRejectUserInfoAndHeaderInjection() {
        BrowserSettings settings = BrowserSettings.builder().mode(BrowserSettings.Mode.REMOTE_CDP)
                .remoteEndpointSecret("CDP_URL", ignored -> "wss://browser.example/cdp?token=top-secret")
                .remoteHeaderSecret("Authorization", "CDP_AUTH", ignored -> "Bearer private")
                .build();
        assertEquals("wss://browser.example", settings.redactedRemoteHost());
        assertThrows(IllegalArgumentException.class, () -> BrowserSettings.builder()
                .mode(BrowserSettings.Mode.REMOTE_CDP).remoteEndpoint("wss://user:pass@example.test/cdp").build());
        assertThrows(IllegalArgumentException.class, () -> BrowserSettings.builder()
                .remoteHeader("X-Test", "safe\r\nX-Injected: true"));
    }

    @Test
    void remoteConnectionFailureRedactsEndpointOriginAndHeaderInErrorAndCause() {
        // R5 AD 对照：连接失败错误与 cause 链都不得泄漏 endpoint（含 token query）与 header 密钥；
        // Playwright 错误可能以规范化 origin（无 query）形式内嵌 endpoint，须一并脱敏。
        String token = "cdp-token-" + java.util.UUID.randomUUID();
        String header = "Bearer header-" + java.util.UUID.randomUUID();
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.REMOTE_CDP)
                        // 端口 1 无监听，触发真实 connectOverCDP 失败
                        .remoteEndpoint("http://127.0.0.1:1/devtools?token=" + token)
                        .remoteHeader("Authorization", header)
                        .actionTimeout(Duration.ofSeconds(5)).build());
        try {
            ToolResult result = plugins.execute(context("flow-a", "session-remote-fail"),
                    new ToolCall("1", "taiyiflow-in-chrome__tabs_create",
                            MAPPER.createObjectNode().put("url", "about:blank")));
            assertFalse(result.isSuccess());
            String error = result.getError();
            assertTrue(error.contains("[redacted-endpoint]"), error);
            assertFalse(error.contains(token), error);
            assertFalse(error.contains(header), error);
            assertFalse(error.contains("127.0.0.1:1"), error);
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void remoteConnectionFailureEntersBackoffAndDoesNotSilentlyRetry() {
        // R5 AD 对照：连接失败后 30s backoff 内再次调用必须显式报 backoff，不静默重连。
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.REMOTE_CDP)
                        .remoteEndpoint("http://127.0.0.1:1")
                        .actionTimeout(Duration.ofSeconds(5)).build());
        try {
            ToolResult first = plugins.execute(context("flow-a", "session-backoff"),
                    new ToolCall("1", "taiyiflow-in-chrome__tabs_create",
                            MAPPER.createObjectNode().put("url", "about:blank")));
            assertFalse(first.isSuccess());
            ToolResult second = plugins.execute(context("flow-a", "session-backoff"),
                    new ToolCall("2", "taiyiflow-in-chrome__tabs_create",
                            MAPPER.createObjectNode().put("url", "about:blank")));
            assertFalse(second.isSuccess());
            assertTrue(second.getError().contains("backoff"), second::getError);
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void sessionCloseNotificationIsRegisteredForOwnedPageCleanup() {
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS).build());
        try {
            plugins.notifySessionClose("session-without-pages");
            ToolResult result = plugins.execute(context("flow-a", "session-after-close"),
                    new ToolCall("1", "taiyiflow-in-chrome__tabs_context", MAPPER.createObjectNode()));
            assertTrue(result.isSuccess(), result::getError);
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void screenshotUnderstandingIsNotBoundedByBrowserActionTimeout(@TempDir Path workspace) throws Exception {
        String relative = ".snz1dp/browser/test.png";
        Path screenshot = workspace.resolve(relative);
        Files.createDirectories(screenshot.getParent());
        Files.write(screenshot, new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47});
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> understandingPrompts = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext("/api/v1/config", exchange -> respond(exchange, 200,
                "{\"image_flow_id\":\"image-flow\",\"max_file_size_upload\":1}"));
        // Backend UploadFileResponse serializes camelCase flowId (Pydantic alias).
        server.createContext("/api/v1/agents/upload/business-flow", exchange -> respond(exchange, 200,
                "{\"flowId\":\"business-flow\",\"file_path\":\"/uploads/test.png\"}"));
        server.createContext("/api/v1/run/image-flow", exchange -> {
            understandingPrompts.add(MAPPER.readTree(exchange.getRequestBody()).path("input_value").asText());
            respond(exchange, 202, "{\"task_id\":\"task-image-1\",\"status\":\"pending\"}");
        });
        server.createContext("/api/v1/run/tasks/task-image-1", exchange -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException(exception);
            }
            respond(exchange, 200, "{\"task_id\":\"task-image-1\",\"status\":\"success\",\"result\":{"
                    + "\"session_id\":\"session-a\",\"media_type\":\"text/plain\",\"outputs\":[\"described\"]}}");
        });
        server.start();
        BrowserRuntime runtime = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS)
                .actionTimeout(Duration.ofMillis(1))
                .build(), new RestClient("http://127.0.0.1:" + server.getAddress().getPort(), "key",
                Duration.ofSeconds(2)));
        try {
            ToolExecutionContext context = ToolExecutionContext.builder("business-flow", "session-a")
                    .workspace(workspace).build();
            ObjectNode result = MAPPER.createObjectNode().put("path", relative)
                    .put("viewport_width", 1280).put("viewport_height", 720);
            runtime.addImageUnderstanding(context, result, MAPPER.createObjectNode().put("input", "describe"));

            assertEquals("described", result.path("image_understanding").asText());
            assertEquals(relative, result.path("path").asText());
            assertEquals(1, understandingPrompts.size());
            assertTrue(understandingPrompts.get(0).startsWith("describe"));

            ObjectNode aliased = MAPPER.createObjectNode().put("path", relative)
                    .put("viewport_width", 1280).put("viewport_height", 720);
            runtime.addImageUnderstanding(context, aliased,
                    MAPPER.createObjectNode().put("input_value", "alias-prompt"));
            assertEquals("described", aliased.path("image_understanding").asText());
            assertEquals(2, understandingPrompts.size());
            assertTrue(understandingPrompts.get(1).startsWith("alias-prompt"));

            ObjectNode failed = MAPPER.createObjectNode().put("path", "missing.png")
                    .put("viewport_width", 1280).put("viewport_height", 720);
            runtime.addImageUnderstanding(context, failed, MAPPER.createObjectNode());
            assertEquals("missing.png", failed.path("path").asText());
            assertFalse(failed.path("image_understanding_error").asText().isBlank());
        } finally {
            runtime.close();
            server.stop(0);
        }
    }

    @Test
    void electronParameterAliasesAreAdvertisedAlongsideCanonicalNames() {
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS).build());
        try {
            assertTrue(schemaProperties(plugins, "type").has("append"));
            assertTrue(schemaProperties(plugins, "type").has("press_enter"));
            assertTrue(schemaProperties(plugins, "type").has("clear"));
            assertTrue(schemaProperties(plugins, "type").has("submit"));
            assertTrue(schemaProperties(plugins, "select_option").has("text"));
            assertTrue(schemaProperties(plugins, "select_option").has("label"));
            assertTrue(schemaProperties(plugins, "read_text").has("max_chars"));
            assertTrue(schemaProperties(plugins, "read_text").has("max_characters"));
            assertTrue(schemaProperties(plugins, "screenshot").has("input_value"));
            assertTrue(schemaProperties(plugins, "screenshot").has("input"));
            assertFalse(schemaProperties(plugins, "screenshot").has("path"));
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void screenshotRejectsCustomPathExplicitlyInsteadOfSilentlyIgnoring() {
        PluginManager plugins = new PluginManager();
        BrowserRuntime runtime = BrowserToolProvider.register(plugins, restClient(),
                BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS).build());
        try {
            ToolResult result = plugins.execute(context("flow-a", "session-a"),
                    new ToolCall("1", "taiyiflow-in-chrome__screenshot",
                            MAPPER.createObjectNode().put("path", "/tmp/escape.png")));

            assertFalse(result.isSuccess());
            assertTrue(result.getError().contains("does not accept a custom path"), result::getError);
            assertTrue(result.getError().contains(".snz1dp/browser/"), result::getError);
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    @Test
    void loginGateHintAppendsVerbatimElectronSystemPromptWithFullUrl() throws Exception {
        // AT-B：命中登录门时返回文本 = JSON 结果 + 空行 + 逐字镜像 Electron 的系统提示（URL 完整保留，AT-D5）。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/config", exchange -> respond(exchange, 200, "{}"));
        server.start();
        BrowserRuntime runtime = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS).build(),
                new RestClient("http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(2)));
        try {
            String url = "https://app.example/login?redirect=%2Fhome";
            ObjectNode result = MAPPER.createObjectNode().put("tab_id", "t1").put("url", url);
            com.fasterxml.jackson.databind.JsonNode hinted =
                    runtime.withLoginGateHint(stubTab(url), result);

            assertTrue(hinted.isTextual(), hinted::toString);
            String text = hinted.asText();
            assertTrue(text.startsWith(MAPPER.writeValueAsString(result) + "\n\n"), text);
            assertTrue(text.contains("[系统提示] 当前页面（" + url + "）看起来是登录或授权页面，"
                    + "需要用户本人完成登录、授权或扫码。请不要填写或猜测账号、密码、验证码；"
                    + "如果后续操作依赖登录状态，请调用 request_user_action 工具，"
                    + "说明原因并附上该页面地址，等用户完成后再继续。"), text);
        } finally {
            runtime.close();
            server.stop(0);
        }
    }

    @Test
    void loginGateHintIsSkippedWhenDetectionDisabledOrProbeFails() throws Exception {
        // 反证 1：关闭开关零提示，主结果原样返回。
        BrowserRuntime disabled = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS).loginGateDetection(false).build(), restClient());
        try {
            ObjectNode result = MAPPER.createObjectNode().put("clicked", true);
            assertSame(result, disabled.withLoginGateHint(stubTab("https://app.example/login"), result));
        } finally {
            disabled.close();
        }
        // 反证 2：探测异常（page.url() 抛错）一律按未命中吞掉，不影响主结果。
        // Java 25 下 Mockito 无法 mock Playwright 类，按仓库约定改用手写 stub（覆写 Tab.currentUrl）。
        BrowserRuntime runtime = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS).build(), restClient());
        try {
            BrowserRuntime.Tab broken = new BrowserRuntime.Tab(
                    new BrowserRuntime.SessionPages(null), "tab-broken", null) {
                @Override
                String currentUrl() {
                    throw new IllegalStateException("page gone");
                }
            };
            ObjectNode result = MAPPER.createObjectNode().put("clicked", true);
            assertSame(result, runtime.withLoginGateHint(broken, result));
        } finally {
            runtime.close();
        }
        // 反证 3：非登录页零提示（兜底启发式不含片段）。
        BrowserRuntime plain = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS).build(), restClient());
        try {
            ObjectNode result = MAPPER.createObjectNode().put("clicked", true);
            assertSame(result, plain.withLoginGateHint(stubTab("https://app.example/dashboard"), result));
        } finally {
            plain.close();
        }
    }

    @Test
    void loginGateHintHonorsDeclaredPatternsAndConfigSsoLoginUrl() throws Exception {
        // 声明 patterns 关闭兜底：/login-records 业务路径不误伤（Electron 已修复缺陷的 Java 对照）。
        BrowserRuntime declared = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS).loginPathPatterns(List.of("/sso/auth")).build(), restClient());
        try {
            ObjectNode result = MAPPER.createObjectNode().put("clicked", true);
            assertSame(result, declared.withLoginGateHint(stubTab("https://app.example/login-records"), result));
            assertTrue(declared.withLoginGateHint(stubTab("https://app.example/sso/auth"),
                    MAPPER.createObjectNode().put("clicked", true)).isTextual());
        } finally {
            declared.close();
        }
        // /config xeai_sso_login_url（服务器相对路径按 REST 基址解析）：同 origin+path 命中，且只拉取一次。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger configHits = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/api/v1/config", exchange -> {
            configHits.incrementAndGet();
            respond(exchange, 200, "{\"xeai_sso_login_url\":\"/xeai/login\"}");
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        BrowserRuntime configured = new BrowserRuntime(BrowserSettings.builder()
                .mode(BrowserSettings.Mode.HEADLESS).build(),
                new RestClient(base, "key", Duration.ofSeconds(2)));
        try {
            assertTrue(configured.withLoginGateHint(stubTab(base + "/xeai/login?next=/home"),
                    MAPPER.createObjectNode().put("clicked", true)).isTextual());
            ObjectNode plain = MAPPER.createObjectNode().put("clicked", true);
            assertSame(plain, configured.withLoginGateHint(stubTab(base + "/dashboard"), plain));
            assertEquals(1, configHits.get());
        } finally {
            configured.close();
            server.stop(0);
        }
    }

    private static BrowserRuntime.Tab stubTab(String url) {
        // 手写 stub：不启动真实 Chromium，仅固定探测读取的当前 URL。
        return new BrowserRuntime.Tab(new BrowserRuntime.SessionPages(null), "tab-1", null) {
            @Override
            String currentUrl() {
                return url;
            }
        };
    }

    private static com.fasterxml.jackson.databind.JsonNode schemaProperties(PluginManager plugins, String action) {
        return plugins.getDefinitions().stream()
                .filter(definition -> definition.getName().equals("taiyiflow-in-chrome__" + action))
                .findFirst().orElseThrow()
                .getInputSchema().path("properties");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ToolExecutionContext context(String flow, String session) {
        return ToolExecutionContext.builder(flow, session).build();
    }

    private static RestClient restClient() {
        return new RestClient("http://127.0.0.1:1", "not-used", Duration.ofMillis(100));
    }
}
