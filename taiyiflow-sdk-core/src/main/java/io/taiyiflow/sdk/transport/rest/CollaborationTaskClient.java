package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

public class CollaborationTaskClient {
    private static final String BASE = "/api/v1/agents/client/collaborations";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RestClient rest;

    public CollaborationTaskClient(RestClient rest) {
        this.rest = rest;
    }

    public JsonNode create(ObjectNode payload) throws Exception {
        return rest.post(BASE, payload);
    }

    public JsonNode get(String taskId) throws Exception {
        return rest.get(BASE + "/" + RestClient.pathSegment(taskId));
    }

    public JsonNode cancel(String taskId, String requestId, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode().put("request_id", requestId);
        putVersion(payload, expectedVersion);
        return rest.post(taskPath(taskId) + "/cancel", payload);
    }

    public JsonNode list(Map<String, ?> filters) throws Exception {
        return rest.get(RestClient.appendQuery(BASE, filters));
    }

    public JsonNode running(String taskId, JsonNode progress) throws Exception {
        return running(taskId, progress, null);
    }

    public JsonNode running(String taskId, JsonNode progress, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode().put("status", "running");
        if (progress != null && !progress.isNull()) {
            payload.set("status_payload", objectPayload(progress, "progress"));
        }
        putVersion(payload, expectedVersion);
        return rest.patch(taskPath(taskId), payload);
    }

    /**
     * R5 缺陷修复（D-STATE）：平台任务状态机为 dispatched → acknowledged → running → success，
     * 带 expected_version 时严格校验流转，dispatched 不能直接跳 running（409）。
     * worker 收到派发后须先回报 acknowledged，再回报 running。
     */
    public JsonNode acknowledged(String taskId, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode().put("status", "acknowledged");
        putVersion(payload, expectedVersion);
        return rest.patch(taskPath(taskId), payload);
    }

    /**
     * R5 缺陷修复（D-STATE）：running 状态下的进度回报只更新 status_payload，不带 status 字段。
     * 平台不允许 running → running 流转（409）；不带 status 时跳过流转校验，仅推进 version 与进度。
     */
    public JsonNode progress(String taskId, JsonNode progress, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode();
        if (progress != null && !progress.isNull()) {
            payload.set("status_payload", objectPayload(progress, "progress"));
        }
        putVersion(payload, expectedVersion);
        return rest.patch(taskPath(taskId), payload);
    }

    public JsonNode success(String taskId, Object result) throws Exception {
        return success(taskId, result, null);
    }

    public JsonNode success(String taskId, Object result, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode().put("status", "success");
        payload.set("result_payload", objectPayload(MAPPER.valueToTree(result), "result"));
        putVersion(payload, expectedVersion);
        return rest.patch(taskPath(taskId), payload);
    }

    public JsonNode failure(String taskId, String error) throws Exception {
        return failure(taskId, error, null);
    }

    public JsonNode failure(String taskId, String error, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode()
                .put("status", "failed")
                .put("error_message", error == null || error.isBlank() ? "Task execution failed" : error);
        putVersion(payload, expectedVersion);
        return rest.patch(taskPath(taskId), payload);
    }

    public JsonNode cancelled(String taskId, String cancelRequestId, Long expectedVersion) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode().put("status", "cancelled");
        payload.putObject("status_payload").put("cancel_request_id", cancelRequestId);
        putVersion(payload, expectedVersion);
        return rest.patch(taskPath(taskId), payload);
    }

    /**
     * Task feedback over REST (backend shares its validation with the WS task.ack / status / result /
     * error events): event is ack / status / result / error and fields carries the event payload
     * (status, result, error, status_payload, expected_version) plus the executing client_id and
     * device_id. Unlike PATCH, status=cancelled is accepted. Answers 409 on a transition or version
     * conflict; a task owned by another user or targeted at another terminal is dropped server-side
     * while still answering accepted.
     */
    public JsonNode feedback(String taskId, String event, ObjectNode fields) throws Exception {
        ObjectNode payload = fields.deepCopy();
        payload.put("event", event);
        return rest.post(taskPath(taskId) + "/feedback", payload);
    }

    private static void putVersion(ObjectNode payload, Long expectedVersion) {
        if (expectedVersion != null) {
            payload.put("expected_version", expectedVersion);
        }
    }

    private static String taskPath(String taskId) {
        return BASE + "/" + RestClient.pathSegment(taskId);
    }

    private static ObjectNode objectPayload(JsonNode value, String field) {
        if (value != null && value.isObject()) {
            return (ObjectNode) value;
        }
        return MAPPER.createObjectNode().set(field, value == null ? MAPPER.nullNode() : value);
    }
}
