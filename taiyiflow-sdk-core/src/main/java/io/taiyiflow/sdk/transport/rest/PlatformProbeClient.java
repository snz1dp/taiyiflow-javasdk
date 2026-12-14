package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Container liveness/readiness probes and server version.
 *
 * <p>All endpoints require authentication: the gateway intercepts anonymous access
 * to {@code /health} and {@code /api/health_check} with a 302/401 redirect
 * (confirmed by integration testing 2026-12-14).
 */
public class PlatformProbeClient {
    private final RestClient rest;

    public PlatformProbeClient(RestClient rest) {
        this.rest = rest;
    }

    /** Liveness: {@code {"status":"ok"}}. */
    public JsonNode health() throws Exception {
        return rest.get("/health");
    }

    /** Readiness with subsystem detail: {@code {status, storage, chat, db}}; HTTP 500 on failure. */
    public JsonNode healthCheck() throws Exception {
        return rest.get("/api/health_check");
    }

    /** Server version/license summary: {@code {version, main_version, package, support, end}}. */
    public JsonNode version() throws Exception {
        return rest.get("/api/v1/version");
    }
}