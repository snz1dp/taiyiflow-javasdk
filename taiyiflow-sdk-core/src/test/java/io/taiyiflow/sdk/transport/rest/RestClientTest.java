package io.taiyiflow.sdk.transport.rest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestClientTest {

    // ---- XD-B2 (direction A): gateway login-page shape → 401 semantics ----

    private HttpServer loginPageServer(int status, String contentType, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void authenticatedHtmlLoginPageBecomes401CredentialError() throws Exception {
        // XD-B1 evidence: gateway serves 200 text/html login page directly (no 302/Location)
        // when Accept negotiation lands on HTML. Must surface as 401, not a parse failure.
        HttpServer server = loginPageServer(200, "text/html;charset=UTF-8",
                "<!DOCTYPE html><html><head base=\"/xeai\"><title>系统登录</title></head></html>");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "forged-token", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.get("/api/v1/agents/client/principals"));
            assertEquals(401, exception.getStatusCode());
            assertTrue(exception.getMessage().contains("401"));
            assertFalse(exception.getMessage().contains("forged-token"), "must not leak the token");
            assertFalse(String.valueOf(exception.getDetail()).contains("系统登录"),
                    "must not echo login page content");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void postHtmlLoginPageAlsoBecomes401() throws Exception {
        HttpServer server = loginPageServer(200, "text/html", "<html>login</html>");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.post("/api/v1/agents/client/call/result",
                            new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()));
            assertEquals(401, exception.getStatusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unauthenticatedProbeHtmlLoginPageBecomes401() throws Exception {
        HttpServer server = loginPageServer(200, "text/html;charset=UTF-8", "<html>login</html>");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.getUnauthenticated("/config"));
            assertEquals(401, exception.getStatusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jsonResponsesAreNotMistakenForLoginPage() throws Exception {
        // 反证：正常 200 JSON 不受影响；非 2xx 仍按原状态码抛（不被改写为 401）。
        HttpServer ok = loginPageServer(200, "application/json", "{\"ok\":true}");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + ok.getAddress().getPort(), "key", Duration.ofSeconds(5));
            assertTrue(client.get("/api/v1/anything").get("ok").asBoolean());
        } finally {
            ok.stop(0);
        }
        HttpServer error = loginPageServer(503, "text/html", "<html>maintenance</html>");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + error.getAddress().getPort(), "key", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.get("/api/v1/anything"));
            assertEquals(503, exception.getStatusCode(), "non-2xx keeps its own status, not rewritten to 401");
        } finally {
            error.stop(0);
        }
    }

    @Test
    void nonJsonSuccessDetectionMatrix() {
        // 2xx 非 JSON 一律异常，不限于 text/html。
        assertTrue(RestClient.isNonJsonSuccess(200, "text/html;charset=UTF-8", "<html/>"));
        assertTrue(RestClient.isNonJsonSuccess(200, "TEXT/HTML", "<html/>"));
        assertTrue(RestClient.isNonJsonSuccess(200, "text/plain", "login"));
        assertTrue(RestClient.isNonJsonSuccess(200, null, "<html>login</html>"));
        assertFalse(RestClient.isNonJsonSuccess(200, "application/json", "{}"));
        assertFalse(RestClient.isNonJsonSuccess(200, "application/problem+json", "{}"));
        // 反证：空体 2xx（204/空 200）与无类型 JSON 体不得误判。
        assertFalse(RestClient.isNonJsonSuccess(204, null, ""));
        assertFalse(RestClient.isNonJsonSuccess(200, null, null));
        assertFalse(RestClient.isNonJsonSuccess(200, null, "  {\"ok\":true}"));
        assertFalse(RestClient.isNonJsonSuccess(200, null, "[1,2]"));
        // 反证：Content-Type 标错但正文是合法 JSON，不得误判为登录页。
        assertFalse(RestClient.isNonJsonSuccess(200, "text/event-stream", "{\"ok\":true}"));
        assertFalse(RestClient.isNonJsonSuccess(202, "text/plain", "[{\"id\":\"c-1\"}]"));
        // 形似 JSON 但解析失败的正文仍属异常。
        assertTrue(RestClient.isNonJsonSuccess(200, "application/json", "{broken"));
        // 非 2xx 保留自身状态码，不被改写为 401。
        assertFalse(RestClient.isNonJsonSuccess(401, "text/html", "x"));
        assertFalse(RestClient.isNonJsonSuccess(503, "text/html", "x"));
        RestClient.RestException converted = RestClient.loginPageException();
        assertEquals(401, converted.getStatusCode());
        assertFalse(converted.getMessage().contains("Bearer"));
    }

    @Test
    void loginRedirectDetectionMatrix() {
        String base = "http://gw/taiyi/composer";
        String login = "/login/index.html?redirect_url=x&token=abc";
        for (int status : new int[] {301, 302, 303, 307, 308}) {
            assertTrue(RestClient.isLoginRedirect(status, login, base), "login bounce " + status);
        }
        assertFalse(RestClient.isLoginRedirect(200, login, base));
        assertFalse(RestClient.isLoginRedirect(304, login, base), "304 is not a login bounce");
        assertFalse(RestClient.isLoginRedirect(401, login, base));
        assertFalse(RestClient.isLoginRedirect(500, login, base));
        // 反证（真实网关取证 2026-12-11）：后端对合法凭证也发 307 补/去斜杠规范化重定向，
        // 目标仍在 API 面内，绝不能判成凭证失效。
        assertFalse(RestClient.isLoginRedirect(307,
                "http://localhost/api/v1/agents/client/principals", base),
                "trailing-slash canonicalization is not a credential failure");
        assertFalse(RestClient.isLoginRedirect(307,
                "http://localhost/api/v1/agents/download/x.txt/", base));
        assertFalse(RestClient.isLoginRedirect(302, "/api/v1/agents/other", base));
        // 无 Location / 畸形 Location 不臆断为登录跳转。
        assertFalse(RestClient.isLoginRedirect(302, null, base));
        assertFalse(RestClient.isLoginRedirect(302, "  ", base));
        assertFalse(RestClient.isLoginRedirect(302, "://bad url", base));
        // 绝对 URL 与相对 URL 都要能识别。
        assertTrue(RestClient.isLoginRedirect(302, "http://gw/login/index.html", base));
        assertTrue(RestClient.isLoginRedirect(302, "../login/index.html", base));
    }

    @Test
    void customLoginPathPatternsCoverGatewaysWithoutLoginSegment() {
        // 生产网关登录页可能不含 /login（如 /sso/auth、/portal/signin）；默认片段会漏判。
        String base = "http://gw/taiyi/composer";
        String ssoAuth = "/sso/auth?redirect_url=x&token=abc";
        assertFalse(RestClient.isLoginRedirect(302, ssoAuth, base),
                "built-in defaults cannot know a non-/login gateway surface");
        java.util.List<String> declared = java.util.List.of("/sso/auth", "/portal/signin");
        assertTrue(RestClient.isLoginRedirect(302, ssoAuth, base, declared));
        assertTrue(RestClient.isLoginRedirect(302, "/portal/signin", base, declared));
        assertTrue(RestClient.isLoginRedirect(307, "http://gw/sso/auth", base, declared),
                "absolute targets must match too");
        // 声明片段替换默认值，而非叠加：/login 不再命中。
        assertFalse(RestClient.isLoginRedirect(302, "/login/index.html", base, declared),
                "declaring patterns replaces the defaults");
        // 大小写与首尾空白归一化。
        assertTrue(RestClient.isLoginRedirect(302, "/SSO/AUTH", base,
                java.util.List.of("  /SSO/Auth  ")));
        // 反证：声明片段后，API 面内规范化重定向仍不得误判。
        assertFalse(RestClient.isLoginRedirect(307,
                "http://gw/api/v1/agents/client/principals", base, declared));
        assertFalse(RestClient.isLoginRedirect(304, ssoAuth, base, declared), "304 stays excluded");
        assertFalse(RestClient.isLoginRedirect(302, null, base, declared));
        assertFalse(RestClient.isLoginRedirect(302, "://bad url", base, declared));
    }

    @Test
    void blankOrNullLoginPathPatternsFallBackToDefaults() {
        // 反证：空配置不得静默关闭凭证检测。
        String base = "http://gw/taiyi/composer";
        String login = "/login/index.html";
        assertTrue(RestClient.isLoginRedirect(302, login, base, null));
        assertTrue(RestClient.isLoginRedirect(302, login, base, java.util.List.of()));
        assertTrue(RestClient.isLoginRedirect(302, login, base, java.util.List.of("", "  ")));
    }

    @Test
    void configuredLoginPatternsDriveRealRedirectClassification() throws Exception {
        // 端到端：非 /login 网关形态在声明片段后，四个调用面都必须转 401 触发换牌。
        HttpServer server = redirectServer(302, "/sso/auth?token=deadbeefcafe0123456789abcdef");
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            RestClient defaulted = new RestClient(base, "forged-token", Duration.ofSeconds(5));
            assertEquals(302, assertThrows(RestClient.RestException.class,
                    () -> defaulted.get("/api/v1/agents/client/tasks")).getStatusCode(),
                    "without declaration the bounce escapes as a raw 3xx (the reported gap)");

            RestClient configured = new RestClient(base, () -> "forged-token", Duration.ofSeconds(5),
                    java.util.Map.of(), java.util.List.of("/sso/auth"));
            assertEquals(401, assertThrows(RestClient.RestException.class,
                    () -> configured.get("/api/v1/agents/client/tasks")).getStatusCode());
            assertEquals(401, assertThrows(RestClient.RestException.class,
                    () -> configured.delete("/api/v1/agents/client/principals/p-1")).getStatusCode());
            assertEquals(401, assertThrows(RestClient.RestException.class,
                    () -> configured.getBytes("/api/v1/agents/download/a.bin")).getStatusCode());
            assertEquals(401, assertThrows(RestClient.RestException.class,
                    () -> configured.getUnauthenticated("/config")).getStatusCode());
            RestClient.RestException leakProbe = assertThrows(RestClient.RestException.class,
                    () -> configured.get("/api/v1/agents/client/tasks"));
            assertFalse(String.valueOf(leakProbe.getDetail()).contains("deadbeefcafe0123456789abcdef"),
                    "custom patterns must not weaken Location sanitization");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void legitimateApiRedirectIsNotRewrittenToCredentialError() throws Exception {
        // 回归锁定：合法 307 规范化重定向必须保持原状态码，不得转 401、不得触发换牌。
        HttpServer server = redirectServer(307, "http://localhost/api/v1/agents/client/principals");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5));
            RestClient.RestException onGet = assertThrows(RestClient.RestException.class,
                    () -> client.get("/api/v1/agents/client/principals/"));
            assertEquals(307, onGet.getStatusCode(), "legitimate redirect keeps its own status");
            RestClient.RestException onDelete = assertThrows(RestClient.RestException.class,
                    () -> client.delete("/api/v1/agents/client/principals/"));
            assertEquals(307, onDelete.getStatusCode());
            RestClient.RestException onBytes = assertThrows(RestClient.RestException.class,
                    () -> client.getBytes("/api/v1/agents/download/x.txt"));
            assertEquals(307, onBytes.getStatusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectOnAuthenticatedCallBecomes401CredentialError() throws Exception {
        // N-2：JDK HttpClient 默认 NEVER 重定向，302 原样返回；若不改写为 401，
        // WorkerAuth.executeWithRetry 不换牌，persistentToken worker 卡死。
        HttpServer server = redirectServer(302, "/xeai/login");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "forged-token", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.get("/api/v1/agents/client/principals"));
            assertEquals(401, exception.getStatusCode(), "302 must surface as 401 so refresh triggers");
            assertFalse(exception.getMessage().contains("forged-token"), "must not leak the token");
            assertFalse(String.valueOf(exception.getDetail()).contains("/xeai/login"),
                    "must not echo the redirect target");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectOnUnauthenticatedProbeBecomes401() throws Exception {
        HttpServer server = redirectServer(302, "/xeai/login");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.getUnauthenticated("/config"));
            assertEquals(401, exception.getStatusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nonHtmlNonJsonSuccessAlsoBecomes401() throws Exception {
        HttpServer server = loginPageServer(200, "text/plain", "please sign in");
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.get("/api/v1/anything"));
            assertEquals(401, exception.getStatusCode());
        } finally {
            server.stop(0);
        }
    }

    // ---- XD-B2 follow-up (2026-12-11): real gateway 302 shape now exists ----
    // Evidence: GET + Accept */* (or no Authorization) → 302 to /login/index.html whose
    // Location carries a `token=` query parameter. delete/sendBytes were still missing the
    // redirect check, so those paths escaped as raw 302 and skipped the token exchange.

    /** Mirrors the observed gateway Location, including the sensitive token query parameter. */
    private static final String GATEWAY_LOGIN_LOCATION =
            "/login/index.html?support_qrcode=false&redirect_url=http%3A%2F%2Flocalhost%3A80%2Fapi%2Fx"
                    + "&token=deadbeefcafe0123456789abcdef";

    @Test
    void redirectOnDeleteBecomes401CredentialError() throws Exception {
        HttpServer server = redirectServer(302, GATEWAY_LOGIN_LOCATION);
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "forged-token", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.delete("/api/v1/agents/client/principals/p-1"));
            assertEquals(401, exception.getStatusCode(),
                    "delete runs inside executeWithRetry; raw 302 would skip the exchange");
            assertNoCredentialLeak(exception);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectOnByteDownloadBecomes401CredentialError() throws Exception {
        // Evidence 2026-12-11: /agents/download/... + Accept */* also returns the 302 login bounce.
        HttpServer server = redirectServer(302, GATEWAY_LOGIN_LOCATION);
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "forged-token", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.getBytes("/api/v1/agents/download/artifact.bin"));
            assertEquals(401, exception.getStatusCode());
            assertNoCredentialLeak(exception);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void realGatewayRedirectLocationNeverLeaksIntoError() throws Exception {
        // 真实 Location 携带 token= 查询参数，任何回显都构成凭证泄漏。
        HttpServer server = redirectServer(302, GATEWAY_LOGIN_LOCATION);
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "forged-token", Duration.ofSeconds(5));
            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> client.get("/api/v1/agents/client/tasks"));
            assertNoCredentialLeak(exception);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nonRedirectStatusesKeepTheirOwnCodeOnDeleteAndBytes() throws Exception {
        // 反证：304 与 5xx 不得被改写成 401（避免把缓存/故障误判为凭证失效）。
        for (int status : new int[] {304, 503}) {
            HttpServer server = redirectServer(status, GATEWAY_LOGIN_LOCATION);
            try {
                RestClient client = new RestClient(
                        "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5));
                RestClient.RestException onDelete = assertThrows(RestClient.RestException.class,
                        () -> client.delete("/api/v1/anything"));
                assertEquals(status, onDelete.getStatusCode(), "delete keeps " + status);
                RestClient.RestException onBytes = assertThrows(RestClient.RestException.class,
                        () -> client.getBytes("/api/v1/anything"));
                assertEquals(status, onBytes.getStatusCode(), "getBytes keeps " + status);
            } finally {
                server.stop(0);
            }
        }
    }

    private static void assertNoCredentialLeak(RestClient.RestException exception) {
        String rendered = exception.getMessage() + " | " + exception.getDetail();
        assertFalse(rendered.contains("forged-token"), "must not leak the bearer token");
        assertFalse(rendered.contains("deadbeefcafe0123456789abcdef"),
                "must not leak the token query parameter carried by the gateway Location");
        assertFalse(rendered.contains("/login/index.html"), "must not echo the redirect target");
    }

    private static HttpServer redirectServer(int status, String location) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Location", location);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void requestsUseHttp11WithoutH2cUpgrade() throws Exception {
        // uvicorn rejects the JDK HttpClient default h2c upgrade with
        // "Invalid HTTP request received." (400); the SDK must speak plain HTTP/1.1.
        AtomicReference<String> requestHead = new AtomicReference<>();
        CountDownLatch handled = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            Thread worker = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    InputStream in = socket.getInputStream();
                    StringBuilder head = new StringBuilder();
                    int b;
                    while ((b = in.read()) != -1) {
                        head.append((char) b);
                        if (head.toString().endsWith("\r\n\r\n")) {
                            break;
                        }
                    }
                    requestHead.set(head.toString());
                    OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            + "Content-Length: 2\r\nConnection: close\r\n\r\n{}").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Exception ignored) {
                } finally {
                    handled.countDown();
                }
            });
            worker.setDaemon(true);
            worker.start();
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getLocalPort(), "key", Duration.ofSeconds(5));
            client.get("/probe");
            assertTrue(handled.await(5, TimeUnit.SECONDS));
            String head = requestHead.get();
            assertTrue(head.startsWith("GET /probe HTTP/1.1"), head);
            assertTrue(!head.toLowerCase().contains("upgrade: h2c"), head);
            assertTrue(!head.toLowerCase().contains("http2-settings"), head);
        }
    }

    @Test
    void requestTimeoutIsApplied() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch requestReceived = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            requestReceived.countDown();
            try {
                Thread.sleep(500);
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            RestClient client = new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofMillis(50));

            assertThrows(HttpTimeoutException.class, () -> client.get("/slow"));
            assertTrue(requestReceived.await(1, TimeUnit.SECONDS));
        } finally {
            server.stop(0);
        }
    }
}
