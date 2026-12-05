package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PN-D (P-4 first slice): todo dispatch + notification-policy contracts, field-for-field
 * against taiyiflow-dev api/v1/agent_principal_client.py (ClientTodoCreate:143,
 * ReachabilityUpdate via services/agent_principal/service.py validate_reachability:598).
 */
class PrincipalClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Route(int status, String body) { }

    private record Captured(String method, String path, String body) { }

    @Test
    void todoCreateSendsOnlyBackendFieldsWithDefaultsAbsent() throws Exception {
        List<Captured> captured = new CopyOnWriteArrayList<>();
        HttpServer server = server(Map.of(
                "/api/v1/agents/client/principals/todos",
                new Route(201, "{\"id\":\"task-9\",\"task_kind\":\"todo\",\"status\":\"pending\","
                        + "\"principal_id\":\"p-target\",\"version\":1}")), captured);
        try {
            PrincipalClient client = new PrincipalClient(rest(server));

            // Minimal form: backend defaults request_mode=agent, delivery_policy=queue_until_online.
            JsonNode task = client.createTodo(PrincipalClient.TodoCreate.of("p-target", "整理周报"));
            assertEquals("task-9", task.path("id").asText());
            assertEquals("POST", captured.get(0).method());
            assertEquals("/api/v1/agents/client/principals/todos", captured.get(0).path());
            JsonNode minimal = MAPPER.readTree(captured.get(0).body());
            assertEquals("p-target", minimal.path("target_principal_id").asText());
            assertEquals("整理周报", minimal.path("prompt").asText());
            assertFalse(minimal.has("flow_id"));
            assertFalse(minimal.has("request_mode"));
            assertFalse(minimal.has("expires_in_seconds"));
            assertFalse(minimal.has("delivery_policy"));
            assertFalse(minimal.has("idempotency_key"));
            // The source principal is fixed by the backend (resolve_human_principal); the SDK
            // must never send one.
            assertFalse(minimal.has("principal_id"));
            assertFalse(minimal.has("source_principal_id"));

            // Full form: every optional field forwarded verbatim under its backend name.
            client.createTodo(new PrincipalClient.TodoCreate("p-target", "整理周报", "flow-1", "plan",
                    3600, PrincipalClient.DELIVERY_FAIL_IF_OFFLINE, "idem-1"));
            JsonNode full = MAPPER.readTree(captured.get(1).body());
            assertEquals("flow-1", full.path("flow_id").asText());
            assertEquals("plan", full.path("request_mode").asText());
            assertEquals(3600, full.path("expires_in_seconds").asInt());
            assertEquals("fail_if_offline", full.path("delivery_policy").asText());
            assertEquals("idem-1", full.path("idempotency_key").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void todoCreateValidatesLocallyBeforeAnyHttpCall() throws Exception {
        List<Captured> captured = new CopyOnWriteArrayList<>();
        HttpServer server = server(Map.of(), captured);
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> PrincipalClient.TodoCreate.of(" ", "p"));
            assertThrows(IllegalArgumentException.class,
                    () -> PrincipalClient.TodoCreate.of("p-target", " "));
            assertThrows(IllegalArgumentException.class,
                    () -> new PrincipalClient.TodoCreate("p", "p", null, null, null, "later", null));
            assertThrows(IllegalArgumentException.class,
                    () -> new PrincipalClient.TodoCreate("p", "p", null, null, 0, null, null));
            assertThrows(IllegalArgumentException.class,
                    () -> new PrincipalClient.TodoCreate("p", "p", null, null, 86401, null, null));
            assertTrue(captured.isEmpty(), "invalid requests must not reach the platform");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void todoErrorSemanticsPassBackendDetailThrough() throws Exception {
        List<Captured> captured = new CopyOnWriteArrayList<>();
        HttpServer server = server(Map.of(
                "/api/v1/agents/client/principals/todos",
                new Route(409, "{\"detail\":\"幂等键冲突：相同 idempotency_key 的请求内容不一致\"}")), captured);
        try {
            PrincipalClient client = new PrincipalClient(rest(server));
            RestClient.RestException conflict = assertThrows(RestClient.RestException.class,
                    () -> client.createTodo(PrincipalClient.TodoCreate.of("p", "p")));
            assertEquals(409, conflict.getStatusCode());
            assertEquals("幂等键冲突：相同 idempotency_key 的请求内容不一致", conflict.getDetailCode());
        } finally {
            server.stop(0);
        }

        HttpServer denied = server(Map.of(
                "/api/v1/agents/client/principals/todos",
                new Route(403, "{\"detail\":\"后台数字助理仅其所有者本人可以派发任务。\"}")), captured);
        try {
            PrincipalClient client = new PrincipalClient(rest(denied));
            RestClient.RestException forbidden = assertThrows(RestClient.RestException.class,
                    () -> client.createTodo(PrincipalClient.TodoCreate.of("p", "p")));
            assertEquals(403, forbidden.getStatusCode());
            assertTrue(forbidden.getDetailCode().contains("所有者本人"));
        } finally {
            denied.stop(0);
        }

        HttpServer offline = server(Map.of(
                "/api/v1/agents/client/principals/todos",
                new Route(400, "{\"detail\":\"目标协同主体从未接入，无法排队投递。\"}")), captured);
        try {
            PrincipalClient client = new PrincipalClient(rest(offline));
            RestClient.RestException bad = assertThrows(RestClient.RestException.class,
                    () -> client.createTodo(PrincipalClient.TodoCreate.of("p", "p")));
            assertEquals(400, bad.getStatusCode());
        } finally {
            offline.stop(0);
        }
    }

    @Test
    void notificationPolicyGetAndPutContracts() throws Exception {
        List<Captured> captured = new CopyOnWriteArrayList<>();
        HttpServer server = server(Map.of(
                "/api/v1/agents/client/principals/p-1/notification-policy",
                new Route(200, "{\"principal_id\":\"p-1\",\"reachability\":{\"channels\":[\"desktop_ws\"],"
                        + "\"preferred_channel\":\"auto\",\"quiet_hours\":null,\"max_notice_per_hour\":20}}")),
                captured);
        try {
            PrincipalClient client = new PrincipalClient(rest(server));

            JsonNode policy = client.getNotificationPolicy("p-1");
            assertEquals("p-1", policy.path("principal_id").asText());
            assertEquals("desktop_ws", policy.path("reachability").path("channels").get(0).asText());
            assertEquals("GET", captured.get(0).method());

            client.updateNotificationPolicy("p-1", new PrincipalClient.NotificationPolicy(
                    List.of("desktop_ws", "inbox"), "inbox", "23:00-07:00", 30));
            assertEquals("PUT", captured.get(1).method());
            JsonNode body = MAPPER.readTree(captured.get(1).body());
            assertEquals(2, body.path("channels").size());
            assertEquals("inbox", body.path("preferred_channel").asText());
            assertEquals("23:00-07:00", body.path("quiet_hours").asText());
            assertEquals(30, body.path("max_notice_per_hour").asInt());

            // Defaults mirror validate_reachability: preferred auto, quiet_hours explicit null,
            // max_notice_per_hour 20.
            client.updateNotificationPolicy("p-1", new PrincipalClient.NotificationPolicy(
                    List.of("voice"), null, null, null));
            JsonNode defaults = MAPPER.readTree(captured.get(2).body());
            assertEquals("auto", defaults.path("preferred_channel").asText());
            assertTrue(defaults.has("quiet_hours"));
            assertTrue(defaults.get("quiet_hours").isNull());
            assertEquals(20, defaults.path("max_notice_per_hour").asInt());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void notificationPolicyValidationMirrorsBackendRules() {
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of(), null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("sms"), null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("voice"), "sms", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("voice"), null, "23:00~07:00", null));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("voice"), null, "24:00-07:00", null));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("voice"), null, "23:60-07:00", null));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("voice"), null, null, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PrincipalClient.NotificationPolicy(List.of("voice"), null, null, 61));
    }

    @Test
    void policyPathEncodesPrincipalIdAndRejectsBlank() throws Exception {
        List<Captured> captured = new CopyOnWriteArrayList<>();
        HttpServer server = server(Map.of(
                "/api/v1/agents/client/principals/p 1/notification-policy",
                new Route(200, "{\"principal_id\":\"p 1\",\"reachability\":{}}")), captured);
        try {
            PrincipalClient client = new PrincipalClient(rest(server));
            client.getNotificationPolicy("p 1");
            assertEquals("/api/v1/agents/client/principals/p%201/notification-policy",
                    captured.get(0).path());
            assertThrows(IllegalArgumentException.class, () -> client.getNotificationPolicy(" "));
            assertEquals(1, captured.size());
        } finally {
            server.stop(0);
        }
    }

    // ---- fixtures (EcosystemClientsTest organisation) ----

    private static RestClient rest(HttpServer server) {
        return new RestClient("http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(2));
    }

    private static HttpServer server(Map<String, Route> routes, List<Captured> captured) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), body));
            Route route = routes.get(exchange.getRequestURI().getPath());
            if (route == null) {
                respond(exchange, 404, "{\"detail\":\"not found\"}");
            } else {
                respond(exchange, route.status(), route.body());
            }
        });
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}