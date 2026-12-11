package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.transport.rest.PrincipalClient;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PN-D: DigitalWorker todo dispatch surface — account-credential dispatch registers the
 * source-side taskId for PN-A reconciler tier b (memory-only terminal cache, zero platform
 * writes); tyac- principal-credential form is rejected locally with guidance and issues
 * zero HTTP requests (backend whitelist boundary C-2, no bypass).
 */
class DigitalWorkerTodoDispatchTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TODOS_PATH = "/api/v1/agents/client/principals/todos";
    private static final String NOTICES_PATH = "/api/v1/agents/client/principals/notices";

    private HttpServer server;
    private String baseUrl;
    private final List<RequestRecord> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new RequestRecord(method, path, body));
            String response;
            int status = 200;
            if ("POST".equals(method) && TODOS_PATH.equals(path)) {
                status = 201;
                response = "{\"id\":\"todo-task-1\",\"task_kind\":\"todo\",\"status\":\"pending\","
                        + "\"principal_id\":\"p-target\",\"version\":1}";
            } else if ("POST".equals(method) && NOTICES_PATH.equals(path)) {
                status = 201;
                response = "{\"notification_id\":\"n-1\",\"sender_principal_id\":\"p-source\","
                        + "\"target_principal_id\":\"p-target\",\"intent\":\"info\","
                        + "\"delivery_policy\":\"deliver_until_expired\",\"deliveries\":[]}";
            } else if ("GET".equals(method) && path.startsWith("/api/v1/agents/client/collaborations/")) {
                response = "{\"id\":\"todo-task-1\",\"status\":\"success\",\"version\":5}";
            } else {
                response = "{}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void dispatchRegistersTaskIdAndTaskResultUpdatesLocalTerminalCacheOnly(@TempDir Path workspace)
            throws Exception {
        DigitalWorker worker = worker(workspace, WorkerAuth.apiKey("key"));
        try {
            assertNull(worker.dispatchedTodoStatus("todo-task-1"));
            JsonNode task = worker.dispatchTodo(PrincipalClient.TodoCreate.of("p-target", "整理周报"));
            assertEquals("todo-task-1", task.path("id").asText());
            assertEquals(1, requests.size());
            assertEquals("POST", requests.get(0).method);
            assertEquals(TODOS_PATH, requests.get(0).path);
            JsonNode sent = MAPPER.readTree(requests.get(0).body);
            assertEquals("p-target", sent.path("target_principal_id").asText());
            // Dispatch is pending: no terminal status until a task_result notification arrives.
            assertNull(worker.dispatchedTodoStatus("todo-task-1"));

            // PN-A tier b: the notification payload is the platform terminal authority; the
            // local cache updates with zero platform calls (no GET, no PATCH, no replay).
            worker.onNotification(delivery("d-1", "todo-task-1", "success"));
            assertEquals("success", worker.dispatchedTodoStatus("todo-task-1"));
            assertEquals(1, requests.size(), "tier b must not query or write the platform");

            // Re-delivery of the same terminal status is idempotent; a different terminal
            // status (platform authority) replaces the cached observation.
            worker.onNotification(delivery("d-2", "todo-task-1", "success"));
            assertEquals(1, requests.size());
            worker.onNotification(delivery("d-3", "todo-task-1", "cancelled"));
            assertEquals("cancelled", worker.dispatchedTodoStatus("todo-task-1"));
            assertEquals(1, requests.size());

            // Tier c unchanged: an unknown taskId triggers no platform call and no cache entry.
            worker.onNotification(delivery("d-4", "unknown-task", "success"));
            assertNull(worker.dispatchedTodoStatus("unknown-task"));
            assertEquals(1, requests.size());
        } finally {
            worker.stop();
        }
    }

    @Test
    void principalCredentialFormIsRejectedLocallyWithZeroHttpRequests(@TempDir Path workspace)
            throws Exception {
        DigitalWorker worker = worker(workspace,
                WorkerAuth.apiKey("key").withPrincipalCredential("tyac-test-credential"));
        try {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> worker.principals());
            assertTrue(error.getMessage().contains("whitelist"));
            assertTrue(error.getMessage().contains("account credential"));
            IllegalStateException dispatchError = assertThrows(IllegalStateException.class,
                    () -> worker.dispatchTodo(PrincipalClient.TodoCreate.of("p-target", "p")));
            assertTrue(dispatchError.getMessage().contains("tyac-"));
            // PN-D2: notice sending shares the same C-2 boundary — local rejection, zero HTTP.
            IllegalStateException noticeError = assertThrows(IllegalStateException.class,
                    () -> worker.sendNotice(PrincipalClient.NoticeCreate.of("p-target", "t")));
            assertTrue(noticeError.getMessage().contains("tyac-"));
            // Counter-proof: nothing reached the platform — no bypass, no alternate channel.
            assertTrue(requests.isEmpty());
        } finally {
            worker.stop();
        }
    }

    @Test
    void sendNoticeGoesThroughAccountCredentialWithNoLocalRegistration(@TempDir Path workspace)
            throws Exception {
        DigitalWorker worker = worker(workspace, WorkerAuth.apiKey("key"));
        try {
            JsonNode notice = worker.sendNotice(PrincipalClient.NoticeCreate.of("p-target", "记得整理周报"));
            assertEquals("n-1", notice.path("notification_id").asText());
            assertEquals("p-source", notice.path("sender_principal_id").asText());
            assertEquals(1, requests.size());
            assertEquals("POST", requests.get(0).method);
            assertEquals(NOTICES_PATH, requests.get(0).path);
            JsonNode sent = MAPPER.readTree(requests.get(0).body);
            assertEquals("p-target", sent.path("target_principal_id").asText());
            assertEquals("记得整理周报", sent.path("text").asText());
            // A notice has no task lifecycle: nothing enters the todo dispatch registry and
            // no reconciliation state is created (contrast dispatchTodo).
            assertNull(worker.dispatchedTodoStatus("n-1"));
        } finally {
            worker.stop();
        }
    }

    @Test
    void accountCredentialPolicyReadWriteGoesThroughWorkerAuth(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = worker(workspace, WorkerAuth.apiKey("key"));
        try {
            worker.principals().updateNotificationPolicy("p-1",
                    new PrincipalClient.NotificationPolicy(List.of("desktop_ws"), null, null, null));
            assertEquals(1, requests.size());
            assertEquals("PUT", requests.get(0).method);
            assertEquals("/api/v1/agents/client/principals/p-1/notification-policy", requests.get(0).path);
        } finally {
            worker.stop();
        }
    }

    // ---- fixtures ----

    private DigitalWorker worker(Path workspace, WorkerAuth auth) {
        return DigitalWorker.builder()
                .baseUrl(baseUrl)
                .auth(auth)
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { })
                .build();
    }

    private static JsonNode delivery(String deliveryId, String taskId, String status) throws Exception {
        return MAPPER.readTree("{\"notification_id\":\"n-" + deliveryId + "\",\"delivery_id\":\"" + deliveryId
                + "\",\"sender_principal_id\":\"p-exec\",\"sender_kind\":\"assistant\",\"intent\":\"task_result\""
                + ",\"payload\":{\"task_id\":\"" + taskId + "\",\"task_kind\":\"todo\",\"status\":\"" + status
                + "\",\"correlation_id\":\"corr-1\"}}");
    }

    private record RequestRecord(String method, String path, String body) {
    }
}