package io.taiyiflow.sdk.plugins.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.core.subtask.SubtaskCapabilitySnapshot;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.transport.rest.ScheduleClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.taiyiflow.sdk.plugins.ToolDefinitions.tool;

public final class ScheduleTools {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /**
     * Top-level fields accepted by backend ClientScheduleTaskCreate/Update. Extension options
     * (session_mode/timeout_seconds/mcp_server_ids/skill_names) have no backend columns and are
     * persisted through metadata_payload only (S-1). action_kind/notice_payload are top-level
     * backend columns for notice/voice_broadcast schedules (S-14, PN-D); principal_id comes
     * from the trusted ScheduleRoute, never from tool arguments.
     */
    private static final Set<String> CREATE_FIELDS = Set.of("name", "description", "schedule_type", "run_at",
            "delay_seconds", "interval_seconds", "cron_expr", "prompt", "request_mode", "working_directory",
            "session_id", "group_id", "timezone", "effective_start_at", "effective_end_at",
            "action_kind", "notice_payload");
    /** Extension option keys persisted inside metadata_payload, aligned with Electron SCHEDULE_OPTION_KEYS. */
    private static final List<String> OPTION_KEYS = List.of("timeout_seconds", "session_mode",
            "mcp_server_ids", "skill_names");
    private static final String SCHEDULE_PROPERTIES = "\"name\":{\"type\":\"string\"},"
            + "\"description\":{\"type\":\"string\"},\"schedule_type\":{\"type\":\"string\",\"enum\":[\"once\",\"interval\",\"cron\"]},"
            + "\"run_at\":{\"type\":\"string\"},\"delay_seconds\":{\"type\":\"integer\",\"minimum\":1},"
            + "\"interval_seconds\":{\"type\":\"integer\",\"minimum\":60},"
            + "\"cron_expr\":{\"type\":\"string\"},\"prompt\":{\"type\":\"string\"},"
            + "\"request_mode\":{\"type\":\"string\",\"enum\":[\"agent\",\"ask\",\"plan\",\"command\"]},"
            + "\"working_directory\":{\"type\":\"string\"},\"session_mode\":{\"type\":\"string\",\"enum\":[\"always_new\",\"new_once\",\"existing\"]},"
            + "\"session_id\":{\"type\":\"string\"},\"group_id\":{\"type\":\"string\"},\"timezone\":{\"type\":\"string\"},"
            + "\"effective_start_at\":{\"type\":\"string\"},\"effective_end_at\":{\"type\":\"string\"},"
            + "\"timeout_seconds\":{\"type\":\"integer\",\"minimum\":1},"
            + "\"mcp_server_ids\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
            + "\"skill_names\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
            + "\"reasoning\":{\"type\":\"boolean\"},\"model\":{\"type\":\"string\"},"
            + "\"action_kind\":{\"type\":\"string\",\"enum\":[\"agent_prompt\",\"notice\",\"voice_broadcast\"]},"
            + "\"notice_payload\":{\"type\":\"object\"}";
    private final ScheduleClient schedules;
    private final ScheduleRoute route;

    private ScheduleTools(RestClient restClient, ScheduleRoute route) {
        this.schedules = new ScheduleClient(restClient);
        this.route = route;
    }

    /**
     * Register without a trusted route. Create/update are rejected until a route is supplied
     * (decision D2): the platform would otherwise dispatch tasks to the user's desktop client.
     */
    public static void register(PluginManager plugins, RestClient restClient) {
        register(plugins, restClient, null);
    }

    /** Register with the trusted routing identity of the executing client (S-4). */
    public static void register(PluginManager plugins, RestClient restClient, ScheduleRoute route) {
        ScheduleTools tools = new ScheduleTools(restClient, route);
        plugins.register(tool("schedule_list", "List platform schedules visible to the current user.",
                "{\"is_template\":{\"type\":\"boolean\"}}"), handler(tools::list));
        plugins.register(tool("schedule_create", "Create a platform schedule.",
                "{" + SCHEDULE_PROPERTIES + "}", "name", "schedule_type", "prompt"), handler(tools::create));
        plugins.register(tool("schedule_update", "Update selected fields of a platform schedule.",
                "{\"schedule_id\":{\"type\":\"string\"}," + SCHEDULE_PROPERTIES + "}", "schedule_id"),
                handler(tools::update));
        plugins.register(tool("schedule_delete", "Delete a platform schedule.",
                "{\"schedule_id\":{\"type\":\"string\"}}", "schedule_id"), handler(tools::delete));
        plugins.register(tool("schedule_toggle", "Enable or disable a platform schedule.",
                "{\"schedule_id\":{\"type\":\"string\"},\"disabled\":{\"type\":\"boolean\"}}",
                "schedule_id", "disabled"), handler(tools::toggle));
        plugins.register(tool("schedule_runs", "List platform execution records for a schedule.",
                "{\"schedule_id\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100}}",
                "schedule_id"), handler(tools::runs));
    }

    private JsonNode list(ToolExecutionContext context, JsonNode arguments) throws Exception {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("offset", 0);
        filters.put("limit", 100);
        filters.put("is_template", arguments.path("is_template").asBoolean(false));
        filters.put("flow_id", flowId(context));
        if (route != null) {
            if (route.clientId() != null) filters.put("client_id", route.clientId());
            if (route.deviceId() != null) filters.put("device_id", route.deviceId());
        }
        return schedules.list(filters);
    }

    private JsonNode create(ToolExecutionContext context, JsonNode arguments) throws Exception {
        // S-14 (PN-D): notice / voice_broadcast schedules carry action_kind + notice_payload as
        // top-level backend columns; prompt defaults to the notice text (backend requires it).
        String actionKind = actionKindOf(arguments, "agent_prompt");
        ObjectNode effective = arguments.isObject()
                ? (ObjectNode) arguments.deepCopy() : MAPPER.createObjectNode();
        if (!"agent_prompt".equals(actionKind)) {
            ObjectNode notice = normalizeNoticePayload(arguments.get("notice_payload"), actionKind);
            effective.set("notice_payload", notice);
            effective.put("action_kind", actionKind);
            if (effective.path("prompt").asText("").isBlank()) {
                effective.put("prompt", notice.path("text").asText());
            }
        } else {
            effective.remove("notice_payload");
        }
        validateSchedule(effective, true);
        validateExistingSession(effective);
        requireRoute();
        ObjectNode payload = copyFields(effective, CREATE_FIELDS);
        // S-6: drop schedule parameters that belong to other schedule types before the backend
        // "exactly one of delay_seconds/run_at/interval_seconds/cron_expr" check (Electron
        // cleanScheduleParams). Nulling instead of removing mirrors Electron and keeps the
        // backend validator counting them as unset.
        cleanScheduleParams(payload);
        // S-5: default the working directory to the current session workspace so LLM-created
        // tasks do not run with an empty execution directory (Electron create fallback).
        // The context workspace is already absolute+normalized; never fall back to another
        // session's directory.
        if (payload.path("working_directory").asText("").isBlank() && context.getWorkspace() != null) {
            payload.put("working_directory", context.getWorkspace().toString());
        }
        payload.put("flow_id", flowId(context));
        applyRoute(payload);
        // S-2: reasoning/model must be persisted with the task; what the UI selects at trigger
        // time is irrelevant. Explicit tool arguments override the session capability snapshot.
        ObjectNode metadata = MAPPER.createObjectNode();
        SubtaskCapabilitySnapshot capabilities = context.getCapabilities();
        boolean reasoning;
        if (arguments.has("reasoning")) {
            if (!arguments.get("reasoning").isBoolean()) {
                throw new IllegalArgumentException("reasoning must be a boolean");
            }
            reasoning = arguments.get("reasoning").booleanValue();
        } else {
            reasoning = capabilities != null && Boolean.TRUE.equals(capabilities.getReasoning());
        }
        metadata.put("reasoning", reasoning);
        String model;
        if (arguments.has("model")) {
            if (!arguments.get("model").isTextual()) {
                throw new IllegalArgumentException("model must be a string");
            }
            model = arguments.get("model").asText();
        } else {
            model = capabilities == null ? null : capabilities.getModel();
        }
        if (model != null && !model.isBlank()) metadata.put("model", model);
        // S-1: extension options are only persisted through metadata_payload; backend silently
        // drops unknown top-level fields.
        mergeOptions(metadata, arguments);
        payload.set("metadata_payload", metadata);
        return schedules.create(payload);
    }

    private JsonNode update(ToolExecutionContext context, JsonNode arguments) throws Exception {
        String id = requiredText(arguments, "schedule_id");
        requireRoute();
        ObjectNode payload = copyFields(arguments, CREATE_FIELDS);
        // S-14: validate action_kind transitions against the saved task and normalize notice
        // payloads; the backend rejects a notice task without a payload and an agent_prompt
        // task carrying one.
        if (arguments.has("action_kind") || arguments.has("notice_payload")) {
            JsonNode existingTask = schedules.get(id);
            String savedKind = existingTask == null ? "agent_prompt"
                    : existingTask.path("action_kind").asText("agent_prompt");
            String finalKind = actionKindOf(arguments, savedKind);
            if ("agent_prompt".equals(finalKind)) {
                if (arguments.has("notice_payload") && !arguments.get("notice_payload").isNull()) {
                    throw new IllegalArgumentException(
                            "notice_payload is only valid for notice/voice_broadcast schedules");
                }
                payload.putNull("notice_payload");
                // Backend requires a non-blank prompt for agent_prompt tasks (agent_client.py
                // update validator); fall back to the saved prompt when this call omits it.
                if (payload.path("prompt").asText("").isBlank()) {
                    String savedPrompt = existingTask == null ? "" : existingTask.path("prompt").asText("");
                    if (savedPrompt.isBlank()) {
                        throw new IllegalArgumentException(
                                "prompt is required when switching a schedule to agent_prompt");
                    }
                    payload.put("prompt", savedPrompt);
                }
            } else {
                JsonNode noticeSource = arguments.has("notice_payload")
                        ? arguments.get("notice_payload")
                        : existingTask == null ? null : existingTask.get("notice_payload");
                payload.set("notice_payload", normalizeNoticePayload(noticeSource, finalKind));
            }
            payload.put("action_kind", finalKind);
        }
        if (payload.has("schedule_type")) {
            validateSchedule(payload, true);
            // S-6: when the type changes, null out the other types' parameters so the backend
            // update validator ("at most one scheduling parameter") does not reject the switch.
            cleanScheduleParams(payload);
        }
        boolean hasOptions = OPTION_KEYS.stream().anyMatch(arguments::has)
                || arguments.has("reasoning") || arguments.has("model");
        boolean touchesSession = arguments.has("session_mode") || arguments.has("session_id");
        if (payload.isEmpty() && !hasOptions && !touchesSession) {
            throw new IllegalArgumentException("No schedule fields were supplied");
        }
        if (hasOptions || touchesSession) {
            // S-3: metadata_payload is replaced wholesale by the backend; read the saved task
            // first and merge so untouched options (and reasoning/model) survive the update.
            // Known boundary (review #2): GET -> merge -> PATCH has no etag/version guard, so a
            // concurrent writer (e.g. the desktop UI) inside this window can be overwritten.
            // Electron has the same window; a cross-SDK fix needs backend merge semantics or
            // optimistic locking and is tracked separately.
            JsonNode existing = schedules.get(id);
            JsonNode saved = existing == null ? null : existing.path("metadata_payload");
            ObjectNode metadata = saved != null && saved.isObject()
                    ? (ObjectNode) saved.deepCopy() : MAPPER.createObjectNode();
            if (hasOptions) {
                mergeOptions(metadata, arguments);
                if (arguments.has("reasoning")) {
                    if (!arguments.get("reasoning").isBoolean()) {
                        throw new IllegalArgumentException("reasoning must be a boolean");
                    }
                    metadata.put("reasoning", arguments.get("reasoning").booleanValue());
                }
                if (arguments.has("model")) {
                    if (!arguments.get("model").isTextual()) {
                        throw new IllegalArgumentException("model must be a string");
                    }
                    if (arguments.get("model").asText().isBlank()) metadata.remove("model");
                    else metadata.put("model", arguments.get("model").asText());
                }
            }
            if (hasOptions) payload.set("metadata_payload", metadata);
            if (touchesSession) {
                // Review #1: validate the FINAL state, not just this call's arguments. The
                // backend allows clearing session_id via explicit null (_nullable_clearable_fields);
                // clearing it while the saved session_mode stays "existing" would persist a
                // contradictory task that cannot locate its session at trigger time.
                String finalMode = arguments.has("session_mode") && arguments.get("session_mode").isTextual()
                        ? arguments.get("session_mode").asText() : metadata.path("session_mode").asText("");
                String finalSessionId = payload.has("session_id")
                        ? payload.path("session_id").asText("")
                        : existing == null ? "" : existing.path("session_id").asText("");
                if ("existing".equals(finalMode) && finalSessionId.isBlank()) {
                    throw new IllegalArgumentException("session_id is required when session_mode is existing "
                            + "(the saved task uses existing mode; supply a session_id or change session_mode)");
                }
            }
        } else {
            validateExistingSession(arguments);
        }
        payload.put("flow_id", flowId(context));
        applyRoute(payload);
        return schedules.update(id, payload);
    }

    private JsonNode delete(ToolExecutionContext context, JsonNode arguments) throws Exception {
        String id = requiredText(arguments, "schedule_id");
        schedules.delete(id);
        return MAPPER.createObjectNode().put("schedule_id", id).put("deleted", true);
    }

    private JsonNode toggle(ToolExecutionContext context, JsonNode arguments) throws Exception {
        String id = requiredText(arguments, "schedule_id");
        if (!arguments.path("disabled").isBoolean()) throw new IllegalArgumentException("disabled must be boolean");
        boolean disabled = arguments.path("disabled").asBoolean();
        Map<String, Object> routeQuery = new LinkedHashMap<>();
        if (route != null) {
            if (route.clientId() != null) routeQuery.put("client_id", route.clientId());
            if (route.deviceId() != null) routeQuery.put("device_id", route.deviceId());
        }
        JsonNode result = disabled ? schedules.disable(id, routeQuery) : schedules.enable(id, routeQuery);
        if (result != null && !result.isNull() && !result.isMissingNode()) return result;
        return MAPPER.createObjectNode().put("schedule_id", id).put("disabled", disabled);
    }

    private JsonNode runs(ToolExecutionContext context, JsonNode arguments) throws Exception {
        String id = requiredText(arguments, "schedule_id");
        int limit = arguments.path("limit").canConvertToInt() ? arguments.path("limit").intValue() : 10;
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
        return schedules.runs(id, 0, limit);
    }

    /**
     * Move extension options from tool arguments into metadata, dropping empty values (Electron
     * pickScheduleOptions). timeout_seconds accepts numbers and numeric strings and rounds like
     * Electron Math.round (review #3). A present-but-wrong-typed value is a parameter error
     * instead of silently deleting the saved option (review #5); explicit null/empty clears.
     */
    private static void mergeOptions(ObjectNode metadata, JsonNode arguments) {
        for (String key : OPTION_KEYS) {
            if (!arguments.has(key)) continue;
            JsonNode value = arguments.get(key);
            if ("timeout_seconds".equals(key)) {
                if (value.isNull()) { metadata.remove(key); continue; }
                Double seconds = null;
                if (value.isNumber()) {
                    seconds = value.doubleValue();
                } else if (value.isTextual()) {
                    try { seconds = Double.parseDouble(value.asText().trim()); } catch (NumberFormatException ignored) { }
                }
                if (seconds == null || !Double.isFinite(seconds)) {
                    throw new IllegalArgumentException("timeout_seconds must be a number or numeric string");
                }
                long rounded = Math.round(seconds);
                if (rounded > 0) metadata.put(key, rounded); else metadata.remove(key);
            } else if ("session_mode".equals(key)) {
                if (value.isNull()) { metadata.remove(key); continue; }
                if (!value.isTextual()) throw new IllegalArgumentException("session_mode must be a string");
                if (value.asText().isBlank()) metadata.remove(key); else metadata.set(key, value.deepCopy());
            } else {
                if (value.isNull()) { metadata.remove(key); continue; }
                if (!value.isArray()) throw new IllegalArgumentException(key + " must be an array of strings");
                if (value.isEmpty()) metadata.remove(key); else metadata.set(key, value.deepCopy());
            }
        }
    }

    private void requireRoute() {
        if (route == null || !route.isComplete()) {
            throw new IllegalArgumentException("Schedule create/update requires a trusted route "
                    + "(client_type plus client_id or device_id); without it the platform would "
                    + "dispatch the task to the user's desktop client. Register ScheduleTools with "
                    + "a ScheduleRoute from the collaboration identity.");
        }
    }

    private void applyRoute(ObjectNode payload) {
        payload.put("client_type", route.clientType());
        if (route.clientId() != null) payload.put("client_id", route.clientId());
        if (route.deviceId() != null) payload.put("device_id", route.deviceId());
        // S-14: schedule source principal for notice routing; absent lets the backend resolve
        // the default (human account → desktop default principal, service account → agentbot).
        if (route.principalId() != null) payload.put("principal_id", route.principalId());
    }

    /**
     * S-14: notice payload validation aligned with the backend consumers
     * (schedule/router.py _route_to_principal_notice + client/notifications.py
     * create_principal_notice). The router consumes exactly these keys; unknown keys are
     * dropped instead of silently persisted (backend notice_payload is a free-form dict).
     */
    private static final Set<String> NOTICE_STRING_FIELDS = Set.of("target_principal_id",
            "title", "dedup_key", "channel", "intent");
    private static final Set<String> NOTICE_CHANNELS = Set.of("auto", "desktop_ws", "voice", "inbox");
    private static final Set<String> NOTICE_INTENTS = Set.of("info", "reminder", "task_result", "ask", "report");

    private static String actionKindOf(JsonNode arguments, String fallback) {
        if (!arguments.has("action_kind") || arguments.get("action_kind").isNull()) return fallback;
        String kind = arguments.get("action_kind").asText("").trim();
        if (!"agent_prompt".equals(kind) && !"notice".equals(kind) && !"voice_broadcast".equals(kind)) {
            throw new IllegalArgumentException(
                    "action_kind must be agent_prompt, notice, or voice_broadcast");
        }
        return kind;
    }

    private static ObjectNode normalizeNoticePayload(JsonNode source, String actionKind) {
        if (source == null || !source.isObject()) {
            throw new IllegalArgumentException(
                    "notice_payload object is required for " + actionKind + " schedules");
        }
        String text = source.path("text").asText("").trim();
        if (text.isEmpty()) throw new IllegalArgumentException("notice_payload.text is required");
        ObjectNode notice = MAPPER.createObjectNode();
        notice.put("text", text);
        source.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if ("text".equals(key) || value.isNull()) return;
            if (NOTICE_STRING_FIELDS.contains(key)) {
                if (!value.isTextual() || value.asText().isBlank()) {
                    throw new IllegalArgumentException("notice_payload." + key + " must be a non-empty string");
                }
                String normalized = value.asText().trim();
                if ("channel".equals(key) && !NOTICE_CHANNELS.contains(normalized)) {
                    throw new IllegalArgumentException(
                            "notice_payload.channel must be auto, desktop_ws, voice, or inbox");
                }
                if ("intent".equals(key) && !NOTICE_INTENTS.contains(normalized)) {
                    throw new IllegalArgumentException(
                            "notice_payload.intent must be info, reminder, task_result, ask, or report");
                }
                notice.put(key, normalized);
            } else if ("ttl_seconds".equals(key)) {
                if (!value.canConvertToLong() || value.asLong() < 1 || value.asLong() > 31_536_000L) {
                    throw new IllegalArgumentException(
                            "notice_payload.ttl_seconds must be between 1 and 31536000");
                }
                notice.put(key, value.asLong());
            } else if ("deliver_when_offline".equals(key)) {
                if (!value.isBoolean()) {
                    throw new IllegalArgumentException("notice_payload.deliver_when_offline must be a boolean");
                }
                notice.put(key, value.booleanValue());
            }
            // Unknown keys are dropped: the backend router only consumes the fields above.
        });
        return notice;
    }

    private static PluginManager.ContextualToolHandler handler(ScheduleOperation operation) {
        return (context, call) -> {
            try {
                JsonNode arguments = call.getArguments() == null ? MAPPER.createObjectNode() : call.getArguments();
                return ToolResult.success(call.getId(), operation.execute(context, arguments));
            } catch (Exception exception) {
                return ToolResult.error(call.getId(), exception.getMessage());
            }
        };
    }

    private static ObjectNode copyFields(JsonNode arguments, Set<String> allowed) {
        ObjectNode result = MAPPER.createObjectNode();
        allowed.forEach(field -> {
            if (arguments.has(field)) result.set(field, arguments.get(field).deepCopy());
        });
        return result;
    }

    /**
     * S-6: null out scheduling parameters that belong to other schedule types (Electron
     * cleanScheduleParams). The backend counts null as unset, so this satisfies the
     * "exactly one" (create) / "at most one" (update) mutual-exclusion validators even when
     * the caller passes leftover parameters from a previous type.
     */
    private static void cleanScheduleParams(ObjectNode payload) {
        String type = payload.path("schedule_type").asText("");
        switch (type) {
            case "once" -> {
                payload.putNull("interval_seconds");
                payload.putNull("cron_expr");
            }
            case "interval" -> {
                payload.putNull("run_at");
                payload.putNull("delay_seconds");
                payload.putNull("cron_expr");
            }
            case "cron" -> {
                payload.putNull("run_at");
                payload.putNull("delay_seconds");
                payload.putNull("interval_seconds");
            }
            default -> { }
        }
    }

    private static void validateSchedule(JsonNode arguments, boolean required) {
        String type = requiredText(arguments, "schedule_type");
        switch (type) {
            case "once" -> {
                // Backend once accepts delay_seconds OR run_at (exactly one of the four
                // scheduling parameters); mirror that instead of requiring run_at only.
                boolean hasRunAt = !arguments.path("run_at").asText("").isBlank();
                JsonNode delay = arguments.get("delay_seconds");
                boolean hasDelay = delay != null && !delay.isNull();
                if (hasDelay && (!delay.canConvertToInt() || delay.asInt() <= 0)) {
                    throw new IllegalArgumentException("delay_seconds must be a positive integer");
                }
                if (hasRunAt && hasDelay) {
                    throw new IllegalArgumentException("run_at and delay_seconds are mutually exclusive");
                }
                if (!hasRunAt && !hasDelay) {
                    throw new IllegalArgumentException("schedule_type=once requires run_at or delay_seconds");
                }
            }
            case "interval" -> {
                if (arguments.path("interval_seconds").asInt(0) < 60) {
                    throw new IllegalArgumentException("interval_seconds must be at least 60");
                }
            }
            case "cron" -> {
                String expression = requiredText(arguments, "cron_expr");
                if (expression.trim().split("\\s+").length != 5) {
                    throw new IllegalArgumentException("cron_expr must contain five fields");
                }
            }
            default -> throw new IllegalArgumentException("schedule_type must be once, interval, or cron");
        }
    }

    private static void validateExistingSession(JsonNode arguments) {
        if ("existing".equals(arguments.path("session_mode").asText(""))
                && arguments.path("session_id").asText("").isBlank()) {
            throw new IllegalArgumentException("session_id is required when session_mode is existing");
        }
    }

    private static String requiredText(JsonNode arguments, String field) {
        String value = arguments.path(field).asText("").trim();
        if (value.isEmpty()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String flowId(ToolExecutionContext context) {
        if (context.getFlowId() == null || context.getFlowId().isBlank()) {
            throw new IllegalArgumentException("Schedule tools require a trusted flowId");
        }
        return context.getFlowId();
    }

    @FunctionalInterface
    private interface ScheduleOperation {
        JsonNode execute(ToolExecutionContext context, JsonNode arguments) throws Exception;
    }
}
