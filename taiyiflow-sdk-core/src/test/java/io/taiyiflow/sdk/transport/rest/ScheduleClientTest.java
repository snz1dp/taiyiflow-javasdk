package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SC-B: ScheduleClient.cancelRun 协议对照单测。
 * 契约（后端 feature/schedule-cancel 阶段 2，api/v1/agent_client.py）：
 * POST /api/v1/agents/client/schedules/runs/{run_record_id}/cancel
 * body: {"request_id": str}（可选，缺省后端生成 uuid4）
 * 响应：200 记录快照 / 404 不存在 / 409 已终态。
 */
class ScheduleClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void cancelRunPostsRequestIdAndParsesSnapshot() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/agents/client/schedules/runs/run-1/cancel", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ObjectNode response = MAPPER.createObjectNode()
                    .put("id", "run-1")
                    .put("status", "running")
                    .put("cancel_request_id", "cancel-42")
                    .put("cancel_requested_at", "2026-12-08T10:00:00+00:00");
            byte[] body = MAPPER.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ScheduleClient client = new ScheduleClient(new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5)));

            JsonNode result = client.cancelRun("run-1", "cancel-42");

            assertEquals(List.of("POST /api/v1/agents/client/schedules/runs/run-1/cancel"), requests);
            JsonNode sent = MAPPER.readTree(bodies.get(0));
            assertEquals("cancel-42", sent.path("request_id").asText());
            assertEquals("run-1", result.path("id").asText());
            assertEquals("cancel-42", result.path("cancel_request_id").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelRunWithoutRequestIdOmitsFieldForServerUuid() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/agents/client/schedules/runs/run-2/cancel", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode().put("id", "run-2").put("status", "running"));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ScheduleClient client = new ScheduleClient(new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5)));

            client.cancelRun("run-2");
            client.cancelRun("run-2", "  ");

            assertEquals(2, bodies.size());
            for (String body : bodies) {
                JsonNode sent = MAPPER.readTree(body);
                assertFalse(sent.has("request_id"), "blank requestId must be omitted, got: " + body);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelRunSurfaces409ForTerminalRecord() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/agents/client/schedules/runs/run-3/cancel", exchange -> {
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode().put("detail", "记录已终态，拒绝取消"));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(409, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ScheduleClient client = new ScheduleClient(new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5)));

            RestClient.RestException conflict = assertThrows(RestClient.RestException.class,
                    () -> client.cancelRun("run-3", "cancel-late"));
            assertEquals(409, conflict.getStatusCode());
            assertTrue(conflict.getMessage().contains("409"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelRunEscapesRunRecordIdPathSegment() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/agents/client/schedules/runs/", exchange -> {
            requests.add(exchange.getRequestURI().getRawPath());
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode().put("id", "x"));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ScheduleClient client = new ScheduleClient(new RestClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "key", Duration.ofSeconds(5)));

            client.cancelRun("run/../../admin", null);

            assertEquals(1, requests.size());
            // pathSegment 必须转义 "/" 与 "."，防止路径穿越到其它端点
            assertTrue(requests.get(0).startsWith("/api/v1/agents/client/schedules/runs/"), requests.get(0));
            assertFalse(requests.get(0).contains("../"), "path traversal must be escaped: " + requests.get(0));
        } finally {
            server.stop(0);
        }
    }
}
