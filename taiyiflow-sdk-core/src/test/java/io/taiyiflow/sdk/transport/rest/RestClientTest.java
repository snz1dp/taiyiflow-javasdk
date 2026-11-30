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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestClientTest {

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
