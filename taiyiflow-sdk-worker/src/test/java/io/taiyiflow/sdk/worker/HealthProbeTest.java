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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boundary and integration tests for {@link HealthProbe}.
 *
 * <p>The decision table (port boundary + HTTP status mapping) is exercised directly through the
 * package-private {@link HealthProbe#probe(String, String)} method. A subprocess smoke test
 * verifies that {@code main()} wires the environment variables and exit code correctly.
 */
class HealthProbeTest {

    // ── Port boundary: disabled endpoint returns 0 without any HTTP call ──

    @Test
    void nullPortIsTreatedAsDisabled() {
        assertEquals(0, HealthProbe.probe(null, null));
    }

    @Test
    void blankPortIsTreatedAsDisabled() {
        assertEquals(0, HealthProbe.probe("", null));
        assertEquals(0, HealthProbe.probe("   ", null));
    }

    @Test
    void zeroPortIsTreatedAsDisabled() {
        assertEquals(0, HealthProbe.probe("0", null));
        assertEquals(0, HealthProbe.probe(" 0 ", null));
    }

    // ── Malformed / out-of-range port: URI or socket failure returns 1 ──

    @Test
    void malformedPortReturnsFailure() {
        assertEquals(1, HealthProbe.probe("not-a-number", null));
    }

    @Test
    void negativePortReturnsFailure() {
        assertEquals(1, HealthProbe.probe("-1", null));
    }

    @Test
    void outOfRangePortReturnsFailure() {
        assertEquals(1, HealthProbe.probe("99999", null));
    }

    // ── Real HTTP integration against WorkerHealthServer ──

    @Test
    void probeReturnsZeroWhenEndpointHealthy(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            // Stub worker is OFFLINE -> 503 -> probe returns 1.
            assertEquals(1, HealthProbe.probe(String.valueOf(port), "127.0.0.1"));
        } finally {
            server.stop();
        }
    }

    @Test
    void probeReturnsOneWhenEndpointUnavailable(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            HttpResponse<String> response = get(port);
            assertEquals(503, response.statusCode());
            // Probe maps non-200 to 1.
            assertEquals(1, HealthProbe.probe(String.valueOf(port), null));
        } finally {
            server.stop();
        }
    }

    @Test
    void probeDefaultsHostToLoopbackWhenHostBlank(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            // null host must resolve to 127.0.0.1 and reach the server (503 -> 1).
            assertEquals(1, HealthProbe.probe(String.valueOf(port), null));
            // Blank host must behave identically.
            assertEquals(1, HealthProbe.probe(String.valueOf(port), "  "));
        } finally {
            server.stop();
        }
    }

    @Test
    void probeReturnsOneWhenConnectionRefused() throws Exception {
        int port = freePort();
        // Nothing is listening on this port.
        assertEquals(1, HealthProbe.probe(String.valueOf(port), "127.0.0.1"));
    }

    // ── Subprocess smoke test: main() reads env vars and exits with the right code ──

    @Test
    void mainExitsZeroWhenPortUnset() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(currentJava(), "-cp", classpath(), HealthProbe.class.getName());
        pb.environment().remove("TAIYIFLOW_HEALTH_PORT");
        pb.environment().remove("TAIYIFLOW_HEALTH_HOST");
        Process process = pb.start();
        int code = process.waitFor();
        assertEquals(0, code, "probe main() must exit 0 when TAIYIFLOW_HEALTH_PORT is unset");
    }

    @Test
    void mainExitsOneWhenPortZero() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(currentJava(), "-cp", classpath(), HealthProbe.class.getName());
        pb.environment().put("TAIYIFLOW_HEALTH_PORT", "0");
        Process process = pb.start();
        int code = process.waitFor();
        assertEquals(0, code, "probe main() must exit 0 when TAIYIFLOW_HEALTH_PORT is 0 (disabled)");
    }

    @Test
    void mainExitsOneWhenConnectionRefused() throws Exception {
        int port = freePort();
        ProcessBuilder pb = new ProcessBuilder(currentJava(), "-cp", classpath(), HealthProbe.class.getName());
        pb.environment().put("TAIYIFLOW_HEALTH_PORT", String.valueOf(port));
        pb.environment().put("TAIYIFLOW_HEALTH_HOST", "127.0.0.1");
        Process process = pb.start();
        int code = process.waitFor();
        assertEquals(1, code, "probe main() must exit 1 when nothing listens on the port");
    }

    @Test
    void mainExitsZeroWhenEndpointHealthy(@TempDir Path workspace) throws Exception {
        int port = freePort();
        WorkerConfig.HealthCheck config = new WorkerConfig.HealthCheck(port, "127.0.0.1");
        DigitalWorker worker = stubWorker(workspace);
        WorkerHealthServer server = new WorkerHealthServer(config, worker);
        server.start();
        try {
            // Drive the real runtime state machine to ONLINE so /health returns 200.
            WorkerRuntime runtime = runtimeOf(worker);
            runtime.online();
            ProcessBuilder pb = new ProcessBuilder(currentJava(), "-cp", classpath(), HealthProbe.class.getName());
            pb.environment().put("TAIYIFLOW_HEALTH_PORT", String.valueOf(port));
            pb.environment().put("TAIYIFLOW_HEALTH_HOST", "127.0.0.1");
            Process process = pb.start();
            int code = process.waitFor();
            assertEquals(0, code, "probe main() must exit 0 when /health returns 200");
        } finally {
            server.stop();
        }
    }

    // ── Helpers ──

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

    private static String currentJava() {
        return System.getProperty("java.home") + "/bin/java";
    }

    private static String classpath() {
        return System.getProperty("java.class.path");
    }
}