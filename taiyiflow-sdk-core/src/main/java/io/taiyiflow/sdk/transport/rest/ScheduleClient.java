package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

public class ScheduleClient {
    private static final String BASE = "/api/v1/agents/client/schedules";
    private final RestClient rest;

    public ScheduleClient(RestClient rest) {
        this.rest = rest;
    }

    public JsonNode list(Map<String, ?> filters) throws Exception {
        return rest.get(RestClient.appendQuery(BASE, filters));
    }

    public JsonNode create(JsonNode schedule) throws Exception {
        return rest.post(BASE, schedule);
    }

    public JsonNode get(String scheduleId) throws Exception {
        return rest.get(schedulePath(scheduleId));
    }

    public JsonNode update(String scheduleId, JsonNode schedule) throws Exception {
        return rest.patch(schedulePath(scheduleId), schedule);
    }

    public void delete(String scheduleId) throws Exception {
        rest.delete(schedulePath(scheduleId));
    }

    public JsonNode enable(String scheduleId, Map<String, ?> route) throws Exception {
        return rest.post(RestClient.appendQuery(schedulePath(scheduleId) + "/enable", route), null);
    }

    public JsonNode disable(String scheduleId, Map<String, ?> route) throws Exception {
        return rest.post(RestClient.appendQuery(schedulePath(scheduleId) + "/disable", route), null);
    }

    public JsonNode runs(String scheduleId, int offset, int limit) throws Exception {
        return rest.get(RestClient.appendQuery(schedulePath(scheduleId) + "/runs",
                Map.of("offset", offset, "limit", limit)));
    }

    public JsonNode getRun(String runRecordId) throws Exception {
        return rest.get(BASE + "/runs/" + RestClient.pathSegment(runRecordId));
    }

    public JsonNode report(String runRecordId, JsonNode report) throws Exception {
        return rest.post(BASE + "/runs/" + RestClient.pathSegment(runRecordId) + "/report", report);
    }

    /**
     * SC-B: 取消单次 schedule run（以 run_record_id 为锚点，D1 定案）。
     * 后端归属校验（owner_user_id）→ 404/409 语义；已终态记录拒绝迟到取消（幂等保护）。
     *
     * @param runRecordId 执行记录 ID（取消锚点）
     * @param requestId   可选取消请求 ID（缺省由后端生成 uuid4）
     * @return 取消受理后的记录快照（200）或错误响应
     * @throws RestClient.RestException 404（记录不存在）/ 409（已终态）
     */
    public JsonNode cancelRun(String runRecordId, String requestId) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode payload = 
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (requestId != null && !requestId.isBlank()) {
            payload.put("request_id", requestId);
        }
        return rest.post(BASE + "/runs/" + RestClient.pathSegment(runRecordId) + "/cancel", payload);
    }

    /**
     * SC-B: 取消单次 schedule run（无显式 requestId，后端生成 uuid4）。
     */
    public JsonNode cancelRun(String runRecordId) throws Exception {
        return cancelRun(runRecordId, null);
    }

    private static String schedulePath(String scheduleId) {
        return BASE + "/" + RestClient.pathSegment(scheduleId);
    }
}
