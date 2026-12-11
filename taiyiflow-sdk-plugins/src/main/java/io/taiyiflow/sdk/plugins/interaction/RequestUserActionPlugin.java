package io.taiyiflow.sdk.plugins.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.transport.envelope.SuspendMetadata;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.function.BooleanSupplier;

import static io.taiyiflow.sdk.plugins.ToolDefinitions.tool;

/**
 * AT-A (decision AT-D1/D2/D3): request_user_action — ask the user personally to do
 * something only they can do (login, authorization, QR scan, verification code) and
 * suspend until they confirm. Mirrors Electron request-user-action.js (tool definition)
 * and src/utils/request-user-action.js (argument normalization + suspend construction).
 *
 * <p>The suspend rides the existing TS chain unchanged: ToolResult.suspend →
 * tool_suspend freeze → platform approval notification (attention{kind,url} attached
 * by the backend) → human receipt on their desktop assistant → resume. The SDK never
 * renders the receipt UI itself (backend HUMAN_KINDS={desktop}).
 *
 * <p>Gating (AT-D2): when the platform does not support suspend/resume
 * ({@code /config feature_flags.support_suspend != true}, including an unresolved
 * config), the tool returns the Electron degradation message as an error instead of
 * suspending — a frozen session the platform cannot resume must never be created.
 *
 * <p>AT-D3: no result_token (the receipt comes through the platform approval channel,
 * not an external callback); correlation_id is optionally the taskId for audit linkage.
 */
public final class RequestUserActionPlugin {

    /** Mirrors Electron REQUEST_USER_ACTION_MAX_TITLE_LENGTH. */
    public static final int MAX_TITLE_LENGTH = 40;
    /** Mirrors Electron REQUEST_USER_ACTION_DEFAULT_TIMEOUT_SECONDS. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    /** Mirrors Electron REQUEST_USER_ACTION_MAX_TIMEOUT_SECONDS. */
    public static final int MAX_TIMEOUT_SECONDS = 86400;
    /** Mirrors Electron REQUEST_USER_ACTION_ATTENTION_KIND. */
    public static final String ATTENTION_KIND = "login";
    /** Mirrors Electron REQUEST_USER_ACTION_UNSUPPORTED_MESSAGE verbatim. */
    public static final String UNSUPPORTED_MESSAGE =
            "当前服务未开启挂起等待功能，无法等待用户完成操作。请改为告知用户需要其本人完成登录或授权，待用户回复已完成后再继续。";

    private static final String DESCRIPTION =
            "请用户本人完成一件只有本人能做的事，并暂停等待其完成，适用于登录网站、授权、扫码、输入验证码等场景。"
                    + "调用后会话挂起，用户在待办里确认「已完成，继续」后你会收到通过的结果并继续执行；"
                    + "用户选择「放弃」时返回错误。能自己完成的事情不要使用本工具；"
                    + "可以截图或用 ask_user 展示二维码让用户扫码时，优先用那种方式。";

    private final BooleanSupplier supportSuspend;

    private RequestUserActionPlugin(BooleanSupplier supportSuspend) {
        this.supportSuspend = supportSuspend;
    }

    /**
     * Register request_user_action. The supplier is evaluated at execution time
     * (AT-D2): the /config cache may resolve after startup, and a null/unavailable
     * config conservatively degrades. A null supplier is rejected — the gate is
     * mandatory, never bypassed.
     */
    public static void register(PluginManager plugins, BooleanSupplier supportSuspend) {
        if (supportSuspend == null) {
            throw new IllegalArgumentException("request_user_action requires a support_suspend supplier");
        }
        RequestUserActionPlugin plugin = new RequestUserActionPlugin(supportSuspend);
        String schema = "{\"title\":{\"type\":\"string\",\"description\":\"待办的标题，不超过 40 字，"
                + "说明需要用户做什么，例如「登录某某平台」。\"},"
                + "\"reason\":{\"type\":\"string\",\"description\":\"需要用户本人操作的原因，以及完成后你能继续做什么。\"},"
                + "\"url\":{\"type\":\"string\",\"description\":\"可选。需要用户操作的页面地址（http 或 https），"
                + "用户可从待办里一键打开。\"},"
                + "\"timeout_seconds\":{\"type\":\"number\",\"description\":\"可选。最长等待时间（秒），"
                + "默认 1800，最大 86400；超时后本次申请失效。\"}}";
        plugins.register(tool("request_user_action", DESCRIPTION, schema, "title", "reason"),
                (PluginManager.ContextualToolHandler) plugin::request);
    }

    private ToolResult request(ToolExecutionContext context, ToolCall call) {
        Args args;
        try {
            args = normalize(call.getArguments());
        } catch (IllegalArgumentException exception) {
            return ToolResult.error(call.getId(), exception.getMessage());
        }
        boolean supported;
        try {
            supported = supportSuspend.getAsBoolean();
        } catch (RuntimeException exception) {
            supported = false;
        }
        if (!supported) {
            return ToolResult.error(call.getId(), UNSUPPORTED_MESSAGE);
        }
        SuspendMetadata metadata = SuspendMetadata.create().attention(ATTENTION_KIND, args.url());
        // AT-D3: optional audit linkage only; no result_token, no invented correlation id.
        String taskId = context == null ? null : context.getTaskId();
        if (taskId != null && !taskId.isBlank()) {
            metadata.correlationId(taskId);
        }
        OffsetDateTime deadline = OffsetDateTime.ofInstant(
                Instant.now().plusSeconds(args.timeoutSeconds()), ZoneOffset.UTC);
        return ToolResult.suspend(call.getId(),
                metadata.toPayload(args.title() + "\n" + args.reason(), deadline));
    }

    /** Normalized arguments; mirrors Electron normalizeRequestUserActionArgs. */
    record Args(String title, String reason, String url, long timeoutSeconds) {
    }

    /**
     * Validation messages are returned to the model verbatim (Electron parity).
     * url is kept in full (AT-D5): the user must be able to open the exact page.
     */
    static Args normalize(JsonNode arguments) {
        String title = requiredText(arguments, "title");
        if (title.length() > MAX_TITLE_LENGTH) {
            throw new IllegalArgumentException("title 不能超过 " + MAX_TITLE_LENGTH + " 字");
        }
        String reason = requiredText(arguments, "reason");

        String url = "";
        String rawUrl = text(arguments, "url");
        if (!rawUrl.isBlank()) {
            URI parsed;
            try {
                parsed = URI.create(rawUrl);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("url 必须是完整的 http 或 https 地址");
            }
            String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(java.util.Locale.ROOT);
            if ((!scheme.equals("http") && !scheme.equals("https")) || parsed.getHost() == null) {
                throw new IllegalArgumentException("url 必须是完整的 http 或 https 地址");
            }
            url = parsed.toString();
        }

        long timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        JsonNode timeout = arguments == null ? null : arguments.get("timeout_seconds");
        if (timeout != null && !timeout.isNull()) {
            if (!timeout.isNumber()) {
                throw new IllegalArgumentException(
                        "timeout_seconds 须为 1 到 " + MAX_TIMEOUT_SECONDS + " 之间的秒数");
            }
            double value = timeout.asDouble();
            if (!Double.isFinite(value) || value < 1 || value > MAX_TIMEOUT_SECONDS) {
                throw new IllegalArgumentException(
                        "timeout_seconds 须为 1 到 " + MAX_TIMEOUT_SECONDS + " 之间的秒数");
            }
            timeoutSeconds = (long) Math.floor(value);
        }
        return new Args(title, reason, url, timeoutSeconds);
    }

    private static String requiredText(JsonNode arguments, String key) {
        String value = text(arguments, key);
        if (value.isBlank()) {
            throw new IllegalArgumentException(key + "不能为空");
        }
        return value;
    }

    private static String text(JsonNode arguments, String key) {
        JsonNode value = arguments == null ? null : arguments.get(key);
        // Electron String(args?.[key] ?? '') coerces numbers/booleans to text; mirror that.
        if (value == null || value.isNull()) {
            return "";
        }
        return value.isValueNode() ? value.asText().strip() : "";
    }
}