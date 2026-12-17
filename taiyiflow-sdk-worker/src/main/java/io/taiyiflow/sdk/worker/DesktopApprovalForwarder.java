package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ApprovalSuspendedException;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.transport.envelope.ToolCall;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 没有配置审批 handler 时，把需要确认的工具调用挂起，交给桌面端审批面板处理。
 *
 * <p>挂起后平台暂停本次运行；用户在桌面端批准后平台续跑，模型会重新发起同一个工具调用，
 * 此时查到之前挂起的那次调用已通过，就放行这一次。驳回或过期则视为新的申请，再次挂起。
 */
final class DesktopApprovalForwarder {
    /** Reads the approval status of one suspended call; any failure reads as unknown. */
    interface SuspendedCallLookup {
        String status(String runId, String callId) throws Exception;
    }

    // 挂起记录只在进程内记住；超过上限时丢弃最早的记录，避免长期运行无限增长
    private static final int MAX_FORWARDED = 1000;
    private static final String APPROVED_STATUS = "success";
    private static final String WAITING_STATUS = "waiting";
    private static final int ARGUMENTS_PREVIEW_LIMIT = 500;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Callable<Boolean> supportSuspend;
    private final SuspendedCallLookup suspendedCalls;
    private final Map<String, Forwarded> forwarded = new ConcurrentHashMap<>();

    private record Forwarded(String runId, String callId) { }

    DesktopApprovalForwarder(Callable<Boolean> supportSuspend, SuspendedCallLookup suspendedCalls) {
        this.supportSuspend = supportSuspend;
        this.suspendedCalls = suspendedCalls;
    }

    CompletableFuture<PermissionHook.PermissionResult> evaluate(String sessionId, ToolCall toolCall,
                                                                String reason) {
        String key = sessionId + "\n" + fingerprint(toolCall);
        Forwarded previous = forwarded.get(key);
        CompletableFuture<String> statusFuture = previous == null
                ? CompletableFuture.completedFuture("") : status(previous);
        return statusFuture.thenCompose(status -> {
            if (APPROVED_STATUS.equals(status)) {
                forwarded.remove(key);
                return CompletableFuture.completedFuture(new PermissionHook.PermissionResult(
                        PermissionHook.Decision.ALLOW, "Approved in the desktop approval panel"));
            }
            if (WAITING_STATUS.equals(status)) {
                return CompletableFuture.completedFuture(new PermissionHook.PermissionResult(
                        PermissionHook.Decision.DENY,
                        "Approval is still pending in the desktop approval panel"));
            }
            forwarded.remove(key);
            return platformSupportsSuspend().thenCompose(supported -> {
                if (!supported) {
                    return CompletableFuture.failedFuture(new IllegalStateException(
                            "Platform approval is unavailable; configure an approvalHandler backed by the platform"));
                }
                forwarded.put(key, new Forwarded(toolCall.getRunId() == null ? "" : toolCall.getRunId(),
                        toolCall.getId()));
                if (forwarded.size() > MAX_FORWARDED) {
                    Iterator<String> oldest = forwarded.keySet().iterator();
                    if (oldest.hasNext()) {
                        forwarded.remove(oldest.next());
                    }
                }
                return CompletableFuture.failedFuture(
                        new ApprovalSuspendedException(describe(toolCall, reason)));
            });
        });
    }

    private CompletableFuture<Boolean> platformSupportsSuspend() {
        try {
            return CompletableFuture.completedFuture(Boolean.TRUE.equals(supportSuspend.call()));
        } catch (Exception exception) {
            return CompletableFuture.completedFuture(false);
        }
    }

    private CompletableFuture<String> status(Forwarded forwardedCall) {
        if (forwardedCall.runId().isEmpty() || forwardedCall.callId() == null || forwardedCall.callId().isEmpty()) {
            return CompletableFuture.completedFuture("");
        }
        try {
            String status = suspendedCalls.status(forwardedCall.runId(), forwardedCall.callId());
            return CompletableFuture.completedFuture(status == null ? "" : status);
        } catch (Exception exception) {
            return CompletableFuture.completedFuture("");
        }
    }

    private static String fingerprint(ToolCall toolCall) {
        JsonNode arguments = toolCall.getArguments();
        if (arguments != null && arguments.isTextual()) {
            try {
                arguments = MAPPER.readTree(arguments.textValue());
            } catch (Exception ignored) {
                // 保留原始字符串
            }
        }
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.set("name", JsonNodeFactory.instance.textNode(toolCall.getName()));
        root.set("arguments", canonical(arguments));
        return root.toString();
    }

    private static JsonNode canonical(JsonNode node) {
        if (node == null || node.isNull() || node.isValueNode()) {
            return node;
        }
        if (node.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            for (JsonNode item : node) {
                array.add(canonical(item));
            }
            return array;
        }
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        names.sort(String::compareTo);
        ObjectNode object = JsonNodeFactory.instance.objectNode();
        for (String name : names) {
            object.set(name, canonical(node.get(name)));
        }
        return object;
    }

    private static String describe(ToolCall toolCall, String reason) {
        StringBuilder text = new StringBuilder("后台助理申请执行「")
                .append(toolCall.getName()).append("」，批准后才会执行该操作。");
        JsonNode arguments = toolCall.getArguments();
        if (arguments != null && !arguments.isNull()) {
            String preview = arguments.toString();
            if (preview.length() > ARGUMENTS_PREVIEW_LIMIT) {
                preview = preview.substring(0, ARGUMENTS_PREVIEW_LIMIT) + "…";
            }
            text.append("\n参数：").append(preview);
        }
        if (reason != null && !reason.isEmpty()) {
            text.append("\n原因：").append(reason);
        }
        return text.toString();
    }
}
