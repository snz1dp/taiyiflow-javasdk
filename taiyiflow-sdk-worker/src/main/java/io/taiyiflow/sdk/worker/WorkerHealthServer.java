package io.taiyiflow.sdk.worker;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Local liveness/readiness HTTP endpoint for container probes (worker.yml {@code health-check:}).
 *
 * <p>Mirrors the Python SDK's {@code health_check} section. The server binds to the configured
 * host/port and exposes a single {@code GET /health} endpoint that returns a JSON body describing
 * the worker's current state. Port 0 (the default) disables the server entirely.
 *
 * <p>Semantics:
 * <ul>
 *   <li>{@code 200 OK} — worker is ONLINE or BUSY (accepting/executing tasks).</li>
 *   <li>{@code 503 Service Unavailable} — worker is OFFLINE or PAUSED (not accepting tasks).</li>
 * </ul>
 *
 * <p>The server is started after a successful {@link DigitalWorker#start()} (connection.ready)
 * and stopped during {@link DigitalWorker#stop()}. It uses a single daemon thread and never
 * blocks the worker's task execution.
 */
final class WorkerHealthServer {
    private static final Logger log = LoggerFactory.getLogger(WorkerHealthServer.class);

    private final HttpServer server;
    private final DigitalWorker worker;

    WorkerHealthServer(WorkerConfig.HealthCheck config, DigitalWorker worker) throws IOException {
        this(bindAddress(config), worker);
    }

    /** Port 0 in {@code address} lets the system pick a port, so the bind itself cannot collide. */
    WorkerHealthServer(InetSocketAddress address, DigitalWorker worker) throws IOException {
        this.worker = worker;
        this.server = HttpServer.create(address, 0);
        this.server.createContext("/health", this::handleHealth);
        this.server.setExecutor(Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "worker-health-server");
            thread.setDaemon(true);
            return thread;
        }));
    }

    /** The port the server is bound to. */
    int port() {
        return server.getAddress().getPort();
    }

    private static InetSocketAddress bindAddress(WorkerConfig.HealthCheck config) throws IOException {
        if (config.port() <= 0) {
            throw new IllegalArgumentException("health-check.port must be positive when the server is enabled");
        }
        return new InetSocketAddress(InetAddress.getByName(config.host()), config.port());
    }

    void start() {
        server.start();
        log.info("Worker health server listening on {}:{}", workerHealthConfigHost(), workerHealthConfigPort());
    }

    void stop() {
        server.stop(0);
        log.info("Worker health server stopped");
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        WorkerState state = worker.getState();
        int status = switch (state) {
            case ONLINE, BUSY -> 200;
            case OFFLINE, PAUSED -> 503;
        };
        String body = """
                {"status":"%s","state":"%s","activeTasks":%d}
                """.formatted(status == 200 ? "ok" : "unavailable", state.name(), worker.getActiveTaskCount())
                .trim();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    // Exposed for logging only; the actual bind address is already resolved in the constructor.
    private String workerHealthConfigHost() {
        return server.getAddress().getHostString();
    }

    private int workerHealthConfigPort() {
        return server.getAddress().getPort();
    }
}