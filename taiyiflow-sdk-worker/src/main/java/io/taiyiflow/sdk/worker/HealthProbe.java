package io.taiyiflow.sdk.worker;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Container liveness probe for the Docker HEALTHCHECK instruction.
 *
 * <p>Reads {@code TAIYIFLOW_HEALTH_PORT} and {@code TAIYIFLOW_HEALTH_HOST} from the environment
 * (same variables as worker.yml {@code health-check:}), issues a GET to {@code /health}, and
 * exits 0 on HTTP 200 or 1 otherwise. When the port is unset or 0, the probe exits 0 immediately
 * (endpoint disabled — the container platform should use a process-level liveness check instead).
 *
 * <p>This class is bundled in the worker fat jar so the JRE runtime image (which has no curl or
 * wget) can probe the endpoint without additional tooling.
 */
public final class HealthProbe {

    public static void main(String[] args) {
        String port = System.getenv("TAIYIFLOW_HEALTH_PORT");
        String host = System.getenv("TAIYIFLOW_HEALTH_HOST");
        if (port == null || port.isBlank() || "0".equals(port.trim())) {
            // Endpoint disabled; nothing to probe.
            System.exit(0);
        }
        String effectiveHost = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        String url = "http://" + effectiveHost + ":" + port.trim() + "/health";
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            System.exit(response.statusCode() == 200 ? 0 : 1);
        } catch (Exception e) {
            System.err.println("Health probe failed: " + e.getMessage());
            System.exit(1);
        }
    }
}