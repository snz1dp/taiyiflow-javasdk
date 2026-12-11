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
    void loginHtmlDetectionMatrix() {
        assertTrue(RestClient.isLoginHtml(200, "text/html;charset=UTF-8"));
        assertTrue(RestClient.isLoginHtml(200, "TEXT/HTML"));
        assertFalse(RestClient.isLoginHtml(200, "application/json"));
        assertFalse(RestClient.isLoginHtml(200, null));
        assertFalse(RestClient.isLoginHtml(302, "text/html"), "302 keeps its own error path");
        assertFalse(RestClient.isLoginHtml(401, "text/html"));
        assertFalse(RestClient.isLoginHtml(503, "text/html"));
        RestClient.RestException converted = RestClient.loginPageException();
        assertEquals(401, converted.getStatusCode());
        assertFalse(converted.getMessage().contains("Bearer"));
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
