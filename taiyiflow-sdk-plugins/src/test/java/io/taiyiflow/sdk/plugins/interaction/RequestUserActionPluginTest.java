package io.taiyiflow.sdk.plugins.interaction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.plugins.BuiltinPlugins;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AT-A: request_user_action mirrors Electron request-user-action.js +
 * src/utils/request-user-action.js (normalizeRequestUserActionArgs /
 * buildRequestUserActionSuspend). The suspend payload is compared field by field
 * against the Electron construction; the support_suspend gate degrades with the
 * verbatim Electron message and never suspends (counter-proof).
 */
class RequestUserActionPluginTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static PluginManager plugins(boolean supported) {
        PluginManager plugins = new PluginManager();
        BuiltinPlugins.registerRequestUserAction(plugins, () -> supported);
        return plugins;
    }

    private static ToolResult execute(PluginManager plugins, ObjectNode arguments) {
        return plugins.execute(ToolExecutionContext.builder("flow-1", "session-1").build(),
                new ToolCall("call-1", "request_user_action", arguments));
    }

    private static ObjectNode args() {
        return MAPPER.createObjectNode()
                .put("title", "登录某某平台")
                .put("reason", "需要用户本人完成登录后才能继续抓取数据");
    }

    @Test
    void schemaMirrorsElectronDefinition() {
        PluginManager plugins = plugins(true);
        var definition = plugins.getDefinitions().stream()
                .filter(d -> d.getName().equals("request_user_action"))
                .findFirst().orElseThrow();
        var properties = definition.getInputSchema().path("properties");
        assertTrue(properties.has("title"));
        assertTrue(properties.has("reason"));
        assertTrue(properties.has("url"));
        assertTrue(properties.has("timeout_seconds"));
        assertEquals("number", properties.path("timeout_seconds").path("type").asText());
        var required = definition.getInputSchema().path("required");
        assertEquals(2, required.size());
        assertEquals("title", required.get(0).asText());
        assertEquals("reason", required.get(1).asText());
        assertFalse(definition.getInputSchema().path("additionalProperties").asBoolean());
    }

    @Test
    void supportedPlatformSuspendsWithElectronPayloadShape() {
        long before = System.currentTimeMillis();
        ToolResult result = execute(plugins(true), args()
                .put("url", "https://portal.example/login?redirect=%2Fhome")
                .put("timeout_seconds", 600));
        long after = System.currentTimeMillis();

        assertTrue(result.isSuspended(), () -> String.valueOf(result.getError()));
        var suspend = result.getSuspend();
        assertEquals("登录某某平台\n需要用户本人完成登录后才能继续抓取数据", suspend.getResponse());
        assertEquals("login", suspend.getResult().path("attention").path("kind").asText());
        assertEquals("https://portal.example/login?redirect=%2Fhome",
                suspend.getResult().path("attention").path("url").asText());
        // AT-D3: no result_token, no invented correlation_id without a task context.
        assertFalse(suspend.getResult().has("result_token"));
        assertFalse(suspend.getResult().has("correlation_id"));

        OffsetDateTime deadline = OffsetDateTime.parse(suspend.getDeadline());
        long expectedMin = before + 600_000L;
        long expectedMax = after + 600_000L;
        long actual = deadline.toInstant().toEpochMilli();
        assertTrue(actual >= expectedMin - 1000 && actual <= expectedMax + 1000,
                "deadline must be now + timeout_seconds, got " + suspend.getDeadline());
    }

    @Test
    void defaultTimeoutIs1800SecondsAndUrlOmittedWhenAbsent() {
        long before = System.currentTimeMillis();
        ToolResult result = execute(plugins(true), args());
        assertTrue(result.isSuspended());
        assertFalse(result.getSuspend().getResult().path("attention").has("url"));
        long actual = OffsetDateTime.parse(result.getSuspend().getDeadline()).toInstant().toEpochMilli();
        assertTrue(actual >= before + 1800_000L - 1000);
        assertTrue(actual <= System.currentTimeMillis() + 1800_000L + 1000);
    }

    @Test
    void taskIdBecomesCorrelationIdForAuditLinkage() {
        PluginManager plugins = plugins(true);
        ToolResult result = plugins.execute(
                ToolExecutionContext.builder("flow-1", "session-1").taskId("task-42").build(),
                new ToolCall("call-1", "request_user_action", args()));
        assertTrue(result.isSuspended());
        assertEquals("task-42", result.getSuspend().getResult().path("correlation_id").asText());
    }

    @Test
    void unsupportedPlatformDegradesWithElectronMessageAndNeverSuspends() {
        // Counter-proof (AT-D2): support_suspend=false must return the verbatim Electron
        // degradation message as a tool error — zero suspend, zero freeze.
        ToolResult result = execute(plugins(false), args());
        assertFalse(result.isSuccess());
        assertFalse(result.isSuspended());
        assertEquals(RequestUserActionPlugin.UNSUPPORTED_MESSAGE, result.getError());
    }

    @Test
    void throwingSupplierConservativelyDegrades() {
        PluginManager plugins = new PluginManager();
        BuiltinPlugins.registerRequestUserAction(plugins, () -> {
            throw new IllegalStateException("config unavailable");
        });
        ToolResult result = execute(plugins, args());
        assertFalse(result.isSuspended());
        assertEquals(RequestUserActionPlugin.UNSUPPORTED_MESSAGE, result.getError());
    }

    @Test
    void nullSupplierIsRejectedAtRegistration() {
        assertThrows(IllegalArgumentException.class,
                () -> BuiltinPlugins.registerRequestUserAction(new PluginManager(), null));
    }

    // ---- argument validation matrix (Electron normalizeRequestUserActionArgs parity) ----

    @Test
    void titleBoundary40Characters() {
        assertTrue(execute(plugins(true), args().put("title", "字".repeat(40))).isSuspended());
        ToolResult tooLong = execute(plugins(true), args().put("title", "字".repeat(41)));
        assertFalse(tooLong.isSuspended());
        assertEquals("title 不能超过 40 字", tooLong.getError());
    }

    @Test
    void blankTitleAndReasonRejectedWithModelFacingMessages() {
        assertEquals("title不能为空",
                execute(plugins(true), args().put("title", "  ")).getError());
        assertEquals("reason不能为空",
                execute(plugins(true), args().put("reason", "")).getError());
        assertEquals("title不能为空",
                execute(plugins(true), MAPPER.createObjectNode().put("reason", "r")).getError());
    }

    @Test
    void urlMustBeFullHttpOrHttps() {
        assertTrue(execute(plugins(true), args().put("url", "http://a.example/x")).isSuspended());
        for (String bad : new String[]{"ftp://a.example/x", "/relative/path", "not a url",
                "javascript:alert(1)", "https://"}) {
            ToolResult result = execute(plugins(true), args().put("url", bad));
            assertFalse(result.isSuspended(), bad);
            assertEquals("url 必须是完整的 http 或 https 地址", result.getError(), bad);
        }
    }

    @Test
    void timeoutBoundsAndFloor() {
        assertTrue(execute(plugins(true), args().put("timeout_seconds", 1)).isSuspended());
        assertTrue(execute(plugins(true), args().put("timeout_seconds", 86400)).isSuspended());
        for (double bad : new double[]{0, 0.5, -5, 86401}) {
            ToolResult result = execute(plugins(true), args().put("timeout_seconds", bad));
            assertFalse(result.isSuspended(), String.valueOf(bad));
            assertEquals("timeout_seconds 须为 1 到 86400 之间的秒数", result.getError());
        }
        ToolResult nonNumber = execute(plugins(true), args().put("timeout_seconds", "600"));
        assertFalse(nonNumber.isSuspended());
        assertEquals("timeout_seconds 须为 1 到 86400 之间的秒数", nonNumber.getError());

        // Floor semantics: 90.9 → 90 seconds.
        long before = System.currentTimeMillis();
        ToolResult floored = execute(plugins(true), args().put("timeout_seconds", 90.9));
        assertTrue(floored.isSuspended());
        long actual = OffsetDateTime.parse(floored.getSuspend().getDeadline()).toInstant().toEpochMilli();
        assertTrue(actual <= before + 90_000L + 1000);
        assertTrue(actual >= before + 89_000L);
    }

    @Test
    void validationErrorsTakePrecedenceOverTheGate() {
        // Invalid arguments must be reported even when the platform is unsupported,
        // so the model can fix its call instead of receiving the degradation message.
        ToolResult result = execute(plugins(false), args().put("title", ""));
        assertEquals("title不能为空", result.getError());
    }
}