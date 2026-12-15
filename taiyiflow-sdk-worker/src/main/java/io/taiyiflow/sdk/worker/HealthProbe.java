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

    private HealthProbe() {
    }

    public static void main(String[] args) {
        System.exit(probe(System.getenv("TAIYIFLOW_HEALTH_PORT"), System.getenv("TAIYIFLOW_HEALTH_HOST")));
    }

    /**
     * Probe the local liveness endpoint and return the process exit code.
     *
     * <p>Extracted from {@link #main} so the decision table is unit-testable without spawning a
     * JVM or mutating environment variables.
     *
     * @param portValue raw value of {@code TAIYIFLOW_HEALTH_PORT} (may be null/blank)
     * @param hostValue raw value of {@code TAIYIFLOW_HEALTH_HOST} (may be null/blank)
     * @return 0 when the endpoint is disabled or healthy (HTTP 200), 1 otherwise
     */
    static int probe(String portValue, String hostValue) {
        if (portValue == null || portValue.isBlank() || "0".equals(portValue.trim())) {
            // Endpoint disabled; nothing to probe.
            return 0;
        }
        String effectiveHost = (hostValue == null || hostValue.isBlank()) ? "127.0.0.1" : hostValue.trim();
        String url = "http://" + effectiveHost + ":" + portValue.trim() + "/health";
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
            return response.statusCode() == 200 ? 0 : 1;
        } catch (Exception e) {
            System.err.println("Health probe failed: " + e.getMessage());
            return 1;
        }
    }
}