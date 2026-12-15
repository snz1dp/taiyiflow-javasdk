package io.taiyiflow.sdk.worker;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerHealthServerTest {

    @Test
    void rejectsNonPositivePort(@TempDir Path workspace) {
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(0, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);

        assertThrows(IllegalArgumentException.class, () -> new WorkerHealthServer(config, worker));
    }

    @Test
    void returnsUnavailableWhenWorkerOffline(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        // Stub worker defaults to OFFLINE (never started).
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            HttpResponse<String> response = get(port);
            assertEquals(503, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"unavailable\""));
            assertTrue(response.body().contains("\"state\":\"OFFLINE\""));
        } finally {
            server.stop();
        }
    }

    @Test
    void returns405ForNonGetMethods(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            assertEquals(405, response.statusCode());
        } finally {
            server.stop();
        }
    }

    @Test
    void returns404ForUnknownPaths(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/unknown"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(404, response.statusCode());
        } finally {
            server.stop();
        }
    }

    private static HttpResponse<String> get(int port) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static DigitalWorker stubWorker(Path workspace) {
        return DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:1")
                .auth(io.taiyiflow.sdk.worker.auth.WorkerAuth.apiKey("test-key"))
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .build();
    }
}