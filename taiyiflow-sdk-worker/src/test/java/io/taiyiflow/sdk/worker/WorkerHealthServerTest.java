package io.taiyiflow.sdk.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerHealthServerTest {

    // ── Construction boundary ──

    @Test
    void rejectsNonPositivePort(@TempDir Path workspace) {
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(0, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);

        assertThrows(IllegalArgumentException.class, () -> new WorkerHealthServer(config, worker));
    }

    // ── HealthCheck record boundary ──

    @Test
    void healthCheckDefaultsNullPortToZero() {
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(null, null);
        assertEquals(0, config.port());
        assertEquals("127.0.0.1", config.host());
    }

    @Test
    void healthCheckDefaultsBlankHostToLoopback() {
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(8080, "  ");
        assertEquals(8080, config.port());
        assertEquals("127.0.0.1", config.host());
    }

    @Test
    void healthCheckRejectsNegativePort() {
        assertThrows(IllegalArgumentException.class, () -> new WorkerConfig.HealthCheck(-1, "127.0.0.1"));
    }

    @Test
    void healthCheckRejectsPortAboveRange() {
        assertThrows(IllegalArgumentException.class, () -> new WorkerConfig.HealthCheck(65536, "127.0.0.1"));
    }

    @Test
    void healthCheckAcceptsBoundaryPorts() {
        assertEquals(0, new WorkerConfig.HealthCheck(0, "127.0.0.1").port());
        assertEquals(65535, new WorkerConfig.HealthCheck(65535, "127.0.0.1").port());
    }

    // ── State mapping (drives the real WorkerRuntime state machine) ──

    @Test
    void returnsUnavailableWhenWorkerOffline(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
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
    void returnsOkWhenWorkerOnline(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            runtimeOf(worker).online();
            HttpResponse<String> response = get(port);
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"ok\""));
            assertTrue(response.body().contains("\"state\":\"ONLINE\""));
        } finally {
            server.stop();
        }
    }

    @Test
    void returnsOkWhenWorkerBusy(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            WorkerRuntime runtime = runtimeOf(worker);
            runtime.online();
            // Submit a blocking task so activeTasks > 0 -> BUSY.
            CountDownLatch release = new CountDownLatch(1);
            runtime.submit(() -> {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitState(runtime, WorkerState.BUSY);
            HttpResponse<String> response = get(port);
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"ok\""));
            assertTrue(response.body().contains("\"state\":\"BUSY\""));
            assertTrue(response.body().contains("\"activeTasks\":1"));
            release.countDown();
        } finally {
            server.stop();
        }
    }

    @Test
    void returnsUnavailableWhenWorkerPaused(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            WorkerRuntime runtime = runtimeOf(worker);
            runtime.online();
            runtime.pause();
            HttpResponse<String> response = get(port);
            assertEquals(503, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"unavailable\""));
            assertTrue(response.body().contains("\"state\":\"PAUSED\""));
        } finally {
            server.stop();
        }
    }

    @Test
    void reportsActiveTaskCount(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            WorkerRuntime runtime = runtimeOf(worker);
            runtime.online();
            CountDownLatch release = new CountDownLatch(1);
            runtime.submit(() -> {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitState(runtime, WorkerState.BUSY);
            HttpResponse<String> response = get(port);
            assertTrue(response.body().contains("\"activeTasks\":1"));
            release.countDown();
        } finally {
            server.stop();
        }
    }

    // ── HTTP semantics ──

    @Test
    void returns405ForNonGetMethods(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            HttpClient client = client();
            for (String method : new String[]{"POST", "PUT", "DELETE"}) {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                        .method(method, HttpRequest.BodyPublishers.noBody())
                        .timeout(Duration.ofSeconds(2))
                        .build();
                HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                assertEquals(405, response.statusCode(), method + " must return 405");
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void returns405ForHeadMethod(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<Void> response = client().send(request, HttpResponse.BodyHandlers.discarding());
            assertEquals(405, response.statusCode());
        } finally {
            server.stop();
        }
    }

    @Test
    void returns404ForUnknownPaths(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            // Only paths that do NOT match the /health context return 404.
            // HttpServer matches the longest context prefix: /healthz, /healthcheck,
            // /health/deep and /health/ all match the /health context and return the
            // worker state (503 when OFFLINE). Paths that do not start with /health
            // return 404.
            for (String path : new String[]{"/unknown", "/", "/foo/bar", "/bar"}) {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(404, response.statusCode(), path + " must return 404");
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void subPathsOfHealthContextReturnWorkerState(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            // HttpServer matches the longest context prefix; /health/deep, /health/,
            // /healthz and /healthcheck all match the /health context and return the
            // worker state.
            for (String path : new String[]{"/health/deep", "/health/", "/healthz", "/healthcheck"}) {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(503, response.statusCode(), path + " matches /health context");
                assertTrue(response.body().contains("\"state\":\"OFFLINE\""));
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void setsJsonContentType(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            HttpResponse<String> response = get(port);
            assertNotNull(response.headers().firstValue("Content-Type").orElse(null));
            assertTrue(response.headers().firstValue("Content-Type").orElse("")
                    .startsWith("application/json"));
        } finally {
            server.stop();
        }
    }

    @Test
    void ignoresQueryString(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/health?foo=bar&baz=1"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(503, response.statusCode());
            assertTrue(response.body().contains("\"state\":\"OFFLINE\""));
        } finally {
            server.stop();
        }
    }

    // ── Lifecycle ──

    @Test
    void rejectsConnectionAfterStop(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        // Confirm it responds while running.
        assertEquals(503, get(port).statusCode());
        server.stop();
        // After stop, the port must refuse connections (probe would get a connect failure).
        assertThrows(IOException.class, () -> get(port));
    }

    @Test
    void failsToBindWhenPortAlreadyInUse(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            // A second server on the same port must fail to bind.
            assertThrows(IOException.class,
                    () -> new WorkerHealthServer(new WorkerConfig.HealthCheck(port, "127.0.0.1"), stubWorker(workspace)));
        } finally {
            server.stop();
        }
    }

    // ── Concurrency ──

    @Test
    void handlesConcurrentRequests(@TempDir Path workspace) throws Exception {
        int port = freePort();
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = startServer(port, worker);
        try {
            int threads = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger err = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        HttpResponse<String> response = get(port);
                        if (response.statusCode() == 503) {
                            ok.incrementAndGet();
                        } else {
                            err.incrementAndGet();
                        }
                    } catch (Exception e) {
                        err.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
            assertEquals(threads, ok.get(), "all concurrent requests should succeed");
            assertEquals(0, err.get(), "no concurrent request should fail");
        } finally {
            server.stop();
        }
    }

    // ── Helpers ──

    /** Start a health server bound to the given worker instance. */
    private static WorkerHealthServer startServer(int port, DigitalWorker worker) throws IOException {
        WorkerHealthServer server = new WorkerHealthServer(new WorkerConfig.HealthCheck(port, "127.0.0.1"), worker);
        server.start();
        return server;
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    private static HttpResponse<String> get(int port) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
        return client().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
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

    /** Reflectively extract the package-private runtime from a DigitalWorker instance. */
    private static WorkerRuntime runtimeOf(DigitalWorker worker) throws Exception {
        var field = DigitalWorker.class.getDeclaredField("runtime");
        field.setAccessible(true);
        return (WorkerRuntime) field.get(worker);
    }

    /** Busy-wait until the runtime reaches the expected state (virtual-thread scheduling jitter). */
    private static void awaitState(WorkerRuntime runtime, WorkerState expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (runtime.state() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, runtime.state(), "runtime did not reach " + expected + " in time");
    }
}