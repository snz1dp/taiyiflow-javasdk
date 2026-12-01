package io.taiyiflow.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.transport.rest.SubmitItem;
import io.taiyiflow.sdk.transport.rest.SubmitRequest;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Service-channel address routing: externalToolResults() must hit the derived
 * (or explicitly configured) service base URL — gateway jwt /taiyi/backend/api —
 * while the user channel keeps using baseUrl (/taiyi/composer).
 */
class ServiceBaseUrlTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SUBMIT_RESPONSE = "{\"checkpoint_id\":\"cp-1\",\"run_id\":\"run-1\","
            + "\"session_id\":\"session-1\",\"status\":\"ready\",\"changed\":true,\"ready\":true,"
            + "\"waiting_call_ids\":[],\"uncertain_call_ids\":[]}";

    private static TaiyiAgent agent(String baseUrl, String serviceBaseUrl) {
        TaiyiAgent.Builder builder = TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .apiKey("user-sso-token")
                .externalCredential(() -> "gateway-jwt")
                .flowId("flow-1");
        if (serviceBaseUrl != null) {
            builder.serviceBaseUrl(serviceBaseUrl);
        }
        return builder.build();
    }

    @Test
    void derivesServiceBaseUrlFromComposerTail() {
        TaiyiAgent agent = agent("http://gw/taiyi/composer", null);
        try {
            assertEquals("http://gw/taiyi/composer", agent.getBaseUrl());
            assertEquals("http://gw/taiyi/backend", agent.getServiceBaseUrl());
        } finally {
            agent.shutdown();
        }
    }

    @Test
    void explicitServiceBaseUrlWins() {
        TaiyiAgent agent = agent("http://gw/taiyi/composer", "https://svc.example.com/taiyi/backend");
        try {
            assertEquals("https://svc.example.com/taiyi/backend", agent.getServiceBaseUrl());
        } finally {
            agent.shutdown();
        }
    }

    @Test
    void directBackendBaseUrlIsReusedForBothChannels() {
        TaiyiAgent agent = agent("http://localhost:7860", null);
        try {
            assertEquals("http://localhost:7860", agent.getServiceBaseUrl());
        } finally {
            agent.shutdown();
        }
    }

    @Test
    void externalToolResultsHitsServiceChannelWithGatewayJwt() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> tokenHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Gateway strip-path contract: /taiyi/backend/api/... arrives as /api/...
        server.createContext("/api/v1/external/agent-loop/tool-results", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            tokenHeader.set(exchange.getRequestHeaders().getFirst("X-Taiyi-Result-Token"));
            byte[] body = SUBMIT_RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        // User channel points at a composer prefix on a dead port; the external
        // client must not touch it. Service channel is explicit on the live server.
        TaiyiAgent agent = agent("http://127.0.0.1:1/taiyi/composer", origin);
        try {
            var result = agent.externalToolResults().submitWithResultToken(
                    new SubmitRequest("sub-1", List.of(
                            SubmitItem.byCorrelationId("corr-1", true,
                                    MAPPER.createObjectNode().put("ok", true), null))),
                    "one-time-secret");
            assertEquals(true, result.ready());
            assertEquals("/api/v1/external/agent-loop/tool-results", path.get());
            assertEquals("Bearer gateway-jwt", auth.get());
            assertEquals("one-time-secret", tokenHeader.get());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void derivedServiceBaseUrlIsUsedWhenNotConfigured() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/taiyi/backend/api/v1/external/agent-loop/tool-results", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = SUBMIT_RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        // No strip-path here: the raw gateway prefix must appear in the request URI.
        TaiyiAgent agent = agent(origin + "/taiyi/composer", null);
        try {
            assertEquals(origin + "/taiyi/backend", agent.getServiceBaseUrl());
            var result = agent.externalToolResults().submitAsServiceAccount(
                    new SubmitRequest("sub-1", List.of(
                            SubmitItem.byCorrelationId("corr-1", true, null, null))));
            assertEquals(true, result.ready());
            assertEquals("Bearer gateway-jwt", auth.get());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }
}