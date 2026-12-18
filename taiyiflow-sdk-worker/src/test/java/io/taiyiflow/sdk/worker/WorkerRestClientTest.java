package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.transport.rest.CollaborationTaskClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkerRestClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TASKS_PATH = "/api/v1/agents/client/collaborations";
    private static final String TASK_PATH = TASKS_PATH + "/task-1";

    private final List<RequestRecord> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void createServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void taskDispatchProgressResultAndCancelUsePlatformRestContract() throws Exception {
        server.createContext(TASKS_PATH, exchange -> {
            JsonNode body = record(exchange);
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            ObjectNode response = MAPPER.createObjectNode().put("id", "task-1");
            int status = 200;
            if ("POST".equals(method) && TASKS_PATH.equals(path)) {
                response.put("status", "dispatched").put("version", 1);
            } else if ("PATCH".equals(method) && TASK_PATH.equals(path)) {
                response.put("status", body.required("status").asText())
                        .put("version", body.required("expected_version").asLong() + 1);
            } else if ("POST".equals(method) && (TASK_PATH + "/cancel").equals(path)) {
                response.put("status", "cancel_requested").put("version", 3);
            } else {
                status = 404;
            }
            respond(exchange, status, response);
        });
        server.start();
        CollaborationTaskClient client = client(Duration.ofSeconds(2));
        ObjectNode dispatch = MAPPER.createObjectNode()
                .put("task_kind", "dialogue_subtask")
                .put("delivery_policy", "remote");
        dispatch.putObject("command_payload").put("flow_id", "flow-1").put("input_value", "inspect");

        assertEquals("task-1", client.create(dispatch).required("id").asText());
        client.running("task-1", MAPPER.createObjectNode().put("percent", 40), 1L);
        client.success("task-1", Map.of("text", "done"), 2L);
        client.cancel("task-1", "cancel-1", 2L);

        assertEquals(List.of(
                "POST " + TASKS_PATH,
                "PATCH " + TASK_PATH,
                "PATCH " + TASK_PATH,
                "POST " + TASK_PATH + "/cancel"), requests.stream().map(RequestRecord::request).toList());
        for (RequestRecord request : requests) {
            assertEquals("Bearer worker-key", request.authorization());
            assertEquals("worker-user", request.credentialUser());
        }
        assertEquals(dispatch, requests.get(0).body());
        JsonNode running = requests.get(1).body();
        assertEquals("running", running.required("status").asText());
        assertEquals(40, running.required("status_payload").required("percent").asInt());
        assertEquals(1, running.required("expected_version").asLong());
        JsonNode success = requests.get(2).body();
        assertEquals("success", success.required("status").asText());
        assertEquals("done", success.required("result_payload").required("text").asText());
        assertEquals(2, success.required("expected_version").asLong());
        JsonNode cancel = requests.get(3).body();
        assertEquals("cancel-1", cancel.required("request_id").asText());
        assertEquals(2, cancel.required("expected_version").asLong());
    }

    @Test
    void missingTaskPropagates404WithoutRetry() throws Exception {
        server.createContext(TASKS_PATH, exchange -> {
            record(exchange);
            respond(exchange, 404, MAPPER.createObjectNode()
                    .putObject("detail").put("code", "task_not_found"));
        });
        server.start();

        RestClient.RestException error = assertThrows(RestClient.RestException.class,
                () -> client(Duration.ofSeconds(2)).get("missing"));

        assertEquals(404, error.getStatusCode());
        assertEquals("task_not_found", error.getDetailCode());
        assertEquals(1, requests.size());
    }

    @Test
    void forbiddenDispatchPropagates403WithoutLocalFallback() throws Exception {
        server.createContext(TASKS_PATH, exchange -> {
            record(exchange);
            respond(exchange, 403, MAPPER.createObjectNode()
                    .putObject("detail").put("code", "license_expired"));
        });
        server.start();

        RestClient.RestException error = assertThrows(RestClient.RestException.class,
                () -> client(Duration.ofSeconds(2)).create(MAPPER.createObjectNode()
                        .put("task_kind", "dialogue_subtask")));

        assertEquals(403, error.getStatusCode());
        assertEquals("license_expired", error.getDetailCode());
        assertEquals(1, requests.size());
    }

    @Test
    void cancellationTimeoutIsNotRetried() throws Exception {
        CountDownLatch releaseResponse = new CountDownLatch(1);
        server.createContext(TASKS_PATH, exchange -> {
            record(exchange);
            try {
                releaseResponse.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            assertThrows(HttpTimeoutException.class, () -> client(Duration.ofMillis(100))
                    .cancel("task-1", "cancel-timeout", 4L));
        } finally {
            releaseResponse.countDown();
        }

        assertEquals(1, requests.size());
        assertEquals("cancel-timeout", requests.get(0).body().required("request_id").asText());
    }

    @Test
    void privateKeyAuthReSignsOnceAfterATransient401() throws Exception {
        server.createContext(TASK_PATH, exchange -> {
            record(exchange);
            respond(exchange, requests.size() == 1 ? 401 : 200, MAPPER.createObjectNode().put("id", "task-1"));
        });
        server.start();
        WorkerAuth auth = WorkerAuth.rs256PrivateKey("app-token-1", privateKeyPem());
        tickPerCall(auth);

        assertEquals("task-1", client(auth, Duration.ofSeconds(2)).get("task-1").required("id").asText());

        assertEquals(2, requests.size());
        assertNotEquals(requests.get(0).authorization(), requests.get(1).authorization());
        assertEquals(requests.get(1).authorization(), "Bearer " + auth.accessToken());
        // 重试过一次并没有再重签
        assertEquals(1, auth.generation());
    }

    @Test
    void privateKeyAuthFailsAfterASecond401WithoutSigningAgain() throws Exception {
        server.createContext(TASK_PATH, exchange -> {
            record(exchange);
            respond(exchange, 401, MAPPER.createObjectNode().putObject("detail").put("code", "invalid_token"));
        });
        server.start();
        WorkerAuth auth = WorkerAuth.rs256PrivateKey("app-token-1", privateKeyPem());
        tickPerCall(auth);

        RestClient.RestException error = assertThrows(RestClient.RestException.class,
                () -> client(auth, Duration.ofSeconds(2)).get("task-1"));

        assertEquals(401, error.getStatusCode());
        assertEquals(2, requests.size());
        assertNotEquals(requests.get(0).authorization(), requests.get(1).authorization());
        assertEquals(1, auth.generation());
    }

    private CollaborationTaskClient client(Duration timeout) {
        return client(WorkerAuth.apiKey("worker-key"), timeout);
    }

    private CollaborationTaskClient client(WorkerAuth auth, Duration timeout) {
        WorkerRestClient rest = new WorkerRestClient(baseUrl, auth, timeout,
                Map.of("X-Credential-User", "worker-user"));
        return new CollaborationTaskClient(rest);
    }

    /** Every clock read moves one second forward, so a re-signed token differs from the stale one. */
    private static void tickPerCall(WorkerAuth auth) throws Exception {
        java.lang.reflect.Field clock = auth.getClass().getDeclaredField("clock");
        clock.setAccessible(true);
        java.util.concurrent.atomic.AtomicLong seconds =
                new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis() / 1000);
        clock.set(auth, (java.util.function.LongSupplier) seconds::incrementAndGet);
    }

    private static String privateKeyPem() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(generator.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----";
    }

    private JsonNode record(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        JsonNode body = bytes.length == 0 ? null : MAPPER.readTree(bytes);
        requests.add(new RequestRecord(
                exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath(),
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("X-Credential-User"), body));
        return body;
    }

    private static void respond(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private record RequestRecord(String request, String authorization, String credentialUser, JsonNode body) {
    }
}
