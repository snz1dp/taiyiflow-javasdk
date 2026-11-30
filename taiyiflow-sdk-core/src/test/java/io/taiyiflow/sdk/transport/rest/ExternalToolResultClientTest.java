package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire-contract comparison against backend api/v1/external_tool_results.py:
 * POST /api/v1/external/agent-loop/tool-results with either X-Taiyi-Result-Token
 * (sha256 compared server-side) or service-account Bearer + gateway x-app-id.
 * Decision D3: independent client, per-call token, shared SubmitRequest/SubmitResult.
 */
class ExternalToolResultClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SUBMIT_RESPONSE = "{\"checkpoint_id\":\"cp-1\",\"run_id\":\"run-1\","
            + "\"session_id\":\"session-1\",\"status\":\"ready\",\"changed\":true,\"ready\":true,"
            + "\"waiting_call_ids\":[],\"uncertain_call_ids\":[]}";

    @Test
    void resultTokenChannelSendsTokenHeaderAndGatewayJwt() throws Exception {
        AtomicReference<String> tokenHeader = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/external/agent-loop/tool-results", exchange -> {
            tokenHeader.set(exchange.getRequestHeaders().getFirst("X-Taiyi-Result-Token"));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, SUBMIT_RESPONSE);
        });
        server.start();
        try {
            ExternalToolResultClient client = new ExternalToolResultClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    () -> "service-account-key", Duration.ofSeconds(5));
            SubmitResult result = client.submitWithResultToken(
                    new SubmitRequest("sub-1", List.of(
                            SubmitItem.byCorrelationId("corr-1", true,
                                    MAPPER.createObjectNode().put("ok", true), null))),
                    "one-time-secret");

            assertTrue(result.ready());
            assertEquals("one-time-secret", tokenHeader.get());
            // Gateway backend JWT route (BUILD.yaml jwt: /taiyi/backend/api) requires
            // a Bearer JWT on every request; the backend ignores it when the result
            // token header is present.
            assertEquals("Bearer service-account-key", auth.get());
            JsonNode wire = MAPPER.readTree(body.get());
            assertEquals("sub-1", wire.get("submission_id").asText());
            assertEquals("corr-1", wire.get("tool_results").get(0).get("correlation_id").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wrongTokenSurfacesResultTokenInvalidWithoutLeakingSecret() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/external/agent-loop/tool-results", exchange ->
                respond(exchange, 401, "{\"detail\":{\"code\":\"result_token_invalid\","
                        + "\"message\":\"结果令牌无效 one-time-secret\"}}"));
        server.start();
        try {
            ExternalToolResultClient client = new ExternalToolResultClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    () -> "gateway-jwt", Duration.ofSeconds(5));
            SuspendedToolCallException failure = assertThrows(SuspendedToolCallException.class,
                    () -> client.submitWithResultToken(
                            new SubmitRequest("sub-1", List.of(
                                    SubmitItem.byCorrelationId("corr-1", true, null, null))),
                            "one-time-secret"));
            assertEquals("result_token_invalid", failure.getCode());
            assertEquals(401, failure.getHttpStatus());
            assertFalse(failure.getMessage().contains("one-time-secret"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void serviceAccountChannelSendsBearerWithoutTokenHeader() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> tokenHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/external/agent-loop/tool-results", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            tokenHeader.set(exchange.getRequestHeaders().getFirst("X-Taiyi-Result-Token"));
            respond(exchange, 200, SUBMIT_RESPONSE);
        });
        server.start();
        try {
            ExternalToolResultClient client = new ExternalToolResultClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    () -> "service-account-key", Duration.ofSeconds(5));
            SubmitResult result = client.submitAsServiceAccount(
                    new SubmitRequest("sub-2", List.of(
                            SubmitItem.success("call-1", "run-1", null))));
            assertTrue(result.changed());
            assertEquals("Bearer service-account-key", auth.get());
            assertNull(tokenHeader.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void serviceAccountChannelRequiresConfiguredCredential() {
        ExternalToolResultClient client = new ExternalToolResultClient(
                "http://127.0.0.1:1", null, Duration.ofSeconds(1));
        assertThrows(IllegalStateException.class, () -> client.submitAsServiceAccount(
                new SubmitRequest("sub-1", List.of(SubmitItem.success("call-1", "run-1", null)))));
    }

    @Test
    void resultTokenChannelRequiresConfiguredGatewayJwt() {
        ExternalToolResultClient client = new ExternalToolResultClient(
                "http://127.0.0.1:1", null, Duration.ofSeconds(1));
        SubmitRequest request = new SubmitRequest("sub-1",
                List.of(SubmitItem.byCorrelationId("corr-1", true, null, null)));
        assertThrows(IllegalStateException.class, () -> client.submitWithResultToken(request, "token"));
        ExternalToolResultClient blank = new ExternalToolResultClient(
                "http://127.0.0.1:1", () -> " ", Duration.ofSeconds(1));
        assertThrows(IllegalStateException.class, () -> blank.submitWithResultToken(request, "token"));
    }

    @Test
    void localValidationRejectsBlankTokenAndNullRequest() {
        ExternalToolResultClient client = new ExternalToolResultClient(
                "http://127.0.0.1:1", null, Duration.ofSeconds(1));
        SubmitRequest request = new SubmitRequest("sub-1",
                List.of(SubmitItem.success("call-1", "run-1", null)));
        assertThrows(IllegalArgumentException.class, () -> client.submitWithResultToken(request, " "));
        assertThrows(IllegalArgumentException.class, () -> client.submitWithResultToken(request, null));
        assertThrows(IllegalArgumentException.class, () -> client.submitWithResultToken(null, "token"));
        assertThrows(IllegalArgumentException.class, () -> client.submitAsServiceAccount(null));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}