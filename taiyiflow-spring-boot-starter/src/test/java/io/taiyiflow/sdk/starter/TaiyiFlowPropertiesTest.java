package io.taiyiflow.sdk.starter;

import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaiyiFlowPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void hasExpectedDefaults() {
        runner.run(context -> {
            TaiyiFlowProperties properties = context.getBean(TaiyiFlowProperties.class);
            assertNull(properties.getBaseUrl());
            assertNull(properties.getApiKey());
            assertNull(properties.getFlowId());
            assertFalse(properties.isUseDefaultFlow());
            assertEquals(Duration.ofSeconds(10), properties.getConnectTimeout());
            assertEquals(Duration.ofSeconds(30), properties.getRequestTimeout());
            assertEquals(Duration.ofSeconds(1200), properties.getStreamIdleTimeout());
            assertNull(properties.getToolExecutionTimeout());
            assertEquals(100, properties.getMaxSessions());
            assertNull(properties.getMaxSessionConcurrency());
            assertEquals(1024, properties.getEventQueueCapacity());
            assertTrue(properties.isSseFallbackEnabled());
            assertEquals(RecoveryPolicy.MANUAL, properties.getRecoveryPolicy());
            assertEquals(Duration.ofSeconds(2), properties.getRecoveryMinBackoff());
            assertEquals(Duration.ofSeconds(60), properties.getRecoveryMaxBackoff());
            assertEquals(8, properties.getRecoveryMaxAttempts());
            assertTrue(properties.isAutoRestartOnExecutionLoss());
            assertEquals(Duration.ofSeconds(300), properties.getPermissionTimeout());
            assertEquals(PermissionPolicy.READONLY, properties.getPermissionPolicy());
            assertFalse(properties.isCollaborationEnabled());
            assertEquals("/tmp/taiyiflow-sandbox", properties.getSandboxRoot());
            assertEquals(List.of("ls", "cat", "echo", "date", "whoami", "pwd"),
                    properties.getAllowedShellCommands());
            assertTrue(properties.getPlugins().isShell());
            assertTrue(properties.getPlugins().isFiles());
            assertTrue(properties.getPlugins().isSearch());
            assertFalse(properties.getPlugins().isMedia());
            assertFalse(properties.getSkills().isEnabled());
            assertFalse(properties.getSkills().isPlatformEnabled());
            assertTrue(properties.getSkills().isToleratePlatformFailure());
            assertEquals("DISABLED", properties.getBrowser().getMode());
            assertEquals(Duration.ofSeconds(15), properties.getBrowser().getActionTimeout());
            assertEquals(10, properties.getBrowser().getMaxPagesPerSession());
            assertEquals(30000, properties.getBrowser().getMaxReadTextCharacters());
            assertEquals(200, properties.getBrowser().getMaxConsoleMessages());
            assertEquals(1048576, properties.getBrowser().getMaxScreenshotBytes());
            assertFalse(properties.getBrowser().isExecuteJsEnabled());
            // AT-B（AT-D7）：登录门探测默认开、patterns 空、ssoLoginUrl 未配置。
            assertTrue(properties.getBrowser().isLoginGateDetection());
            assertTrue(properties.getBrowser().getLoginPathPatterns().isEmpty());
            assertNull(properties.getBrowser().getSsoLoginUrl());
            assertNull(properties.getLoginPathPatterns(), "unset keeps RestClient built-in defaults");
            assertEquals("chat", properties.getRequest().getInputType());
            assertEquals("chat", properties.getRequest().getOutputType());
            assertEquals("AUTO", properties.getRequest().getImageGeneration());
            assertFalse(properties.getRequest().isAutoLoopEnabled());
            assertEquals(-1, properties.getRequest().getFallbackSessionConcurrency());
            assertTrue(properties.getInstructions().getDirectories().isEmpty());
            assertTrue(properties.getPermission().getRules().isEmpty());
        });
    }

    @Test
    void bindsTopLevelAndNestedTaiyiFlowProperties() {
        runner.withPropertyValues(
                        "taiyiflow.base-url=http://127.0.0.1:1",
                        "taiyiflow.api-key=test-key",
                        "taiyiflow.flow-id=flow-1",
                        "taiyiflow.use-default-flow=true",
                        "taiyiflow.connect-timeout=3s",
                        "taiyiflow.request-timeout=9s",
                        "taiyiflow.stream-idle-timeout=20s",
                        "taiyiflow.tool-execution-timeout=4m",
                        "taiyiflow.max-sessions=7",
                        "taiyiflow.max-session-concurrency=2",
                        "taiyiflow.event-queue-capacity=64",
                        "taiyiflow.sse-fallback-enabled=false",
                        "taiyiflow.recovery-policy=AUTO",
                        "taiyiflow.recovery-min-backoff=1s",
                        "taiyiflow.recovery-max-backoff=5s",
                        "taiyiflow.recovery-max-attempts=3",
                        "taiyiflow.auto-restart-on-execution-loss=false",
                        "taiyiflow.permission-timeout=10s",
                        "taiyiflow.permission-policy=CONFIRM",
                        "taiyiflow.collaboration-enabled=true",
                        "taiyiflow.sandbox-root=/tmp/custom-sandbox",
                        "taiyiflow.allowed-shell-commands=ls,pwd",
                        "taiyiflow.plugins.shell=false",
                        "taiyiflow.plugins.files=false",
                        "taiyiflow.plugins.search=false",
                        "taiyiflow.plugins.media=true",
                        "taiyiflow.plugins.shell-command-timeout=5s",
                        "taiyiflow.skills.enabled=true",
                        "taiyiflow.skills.platform-enabled=true",
                        "taiyiflow.skills.workspace-dir=/tmp/skills",
                        "taiyiflow.skills.default-names=alpha,beta",
                        "taiyiflow.skills.tolerate-platform-failure=false",
                        "taiyiflow.browser.mode=REMOTE_CDP",
                        "taiyiflow.browser.remote-endpoint=ws://127.0.0.1:9222",
                        "taiyiflow.browser.action-timeout=3s",
                        "taiyiflow.browser.execute-js-enabled=true",
                        "taiyiflow.browser.allowed-hosts=example.com",
                        "taiyiflow.browser.remote-headers.x-test=secret",
                        "taiyiflow.browser.login-gate-detection=false",
                        "taiyiflow.browser.login-path-patterns=/sso/auth,/portal/signin",
                        "taiyiflow.browser.sso-login-url=https://sso.example.com/login",
                        "taiyiflow.login-path-patterns=/sso/auth,/portal/signin",
                        "taiyiflow.request.model=qwen-max",
                        "taiyiflow.request.auto-loop-enabled=true",
                        "taiyiflow.request.client-type=desktop",
                        "taiyiflow.request.fallback-session-concurrency=3",
                        "taiyiflow.instructions.directories=/tmp/instructions",
                        "taiyiflow.permission.write-confirmation=direct")
                .run(context -> {
                    TaiyiFlowProperties properties = context.getBean(TaiyiFlowProperties.class);
                    assertEquals("http://127.0.0.1:1", properties.getBaseUrl());
                    assertEquals("test-key", properties.getApiKey());
                    assertEquals("flow-1", properties.getFlowId());
                    assertTrue(properties.isUseDefaultFlow());
                    assertEquals(Duration.ofSeconds(3), properties.getConnectTimeout());
                    assertEquals(Duration.ofSeconds(9), properties.getRequestTimeout());
                    assertEquals(Duration.ofSeconds(20), properties.getStreamIdleTimeout());
                    assertEquals(Duration.ofMinutes(4), properties.getToolExecutionTimeout());
                    assertEquals(7, properties.getMaxSessions());
                    assertEquals(2, properties.getMaxSessionConcurrency());
                    assertEquals(64, properties.getEventQueueCapacity());
                    assertFalse(properties.isSseFallbackEnabled());
                    assertEquals(RecoveryPolicy.AUTO, properties.getRecoveryPolicy());
                    assertEquals(Duration.ofSeconds(1), properties.getRecoveryMinBackoff());
                    assertEquals(Duration.ofSeconds(5), properties.getRecoveryMaxBackoff());
                    assertEquals(3, properties.getRecoveryMaxAttempts());
                    assertFalse(properties.isAutoRestartOnExecutionLoss());
                    assertEquals(Duration.ofSeconds(10), properties.getPermissionTimeout());
                    assertEquals(PermissionPolicy.CONFIRM, properties.getPermissionPolicy());
                    assertTrue(properties.isCollaborationEnabled());
                    assertEquals("/tmp/custom-sandbox", properties.getSandboxRoot());
                    assertEquals(List.of("ls", "pwd"), properties.getAllowedShellCommands());
                    assertFalse(properties.getPlugins().isShell());
                    assertFalse(properties.getPlugins().isFiles());
                    assertFalse(properties.getPlugins().isSearch());
                    assertTrue(properties.getPlugins().isMedia());
                    assertEquals(Duration.ofSeconds(5), properties.getPlugins().getShellCommandTimeout());
                    assertTrue(properties.getSkills().isEnabled());
                    assertTrue(properties.getSkills().isPlatformEnabled());
                    assertEquals("/tmp/skills", properties.getSkills().getWorkspaceDir());
                    assertEquals(List.of("alpha", "beta"), properties.getSkills().getDefaultNames());
                    assertFalse(properties.getSkills().isToleratePlatformFailure());
                    assertEquals("REMOTE_CDP", properties.getBrowser().getMode());
                    assertEquals("ws://127.0.0.1:9222", properties.getBrowser().getRemoteEndpoint());
                    assertEquals(Duration.ofSeconds(3), properties.getBrowser().getActionTimeout());
                    assertTrue(properties.getBrowser().isExecuteJsEnabled());
                    assertEquals("secret", properties.getBrowser().getRemoteHeaders().get("x-test"));
                    assertFalse(properties.getBrowser().isLoginGateDetection());
                    assertEquals(List.of("/sso/auth", "/portal/signin"),
                            properties.getBrowser().getLoginPathPatterns());
                    assertEquals("https://sso.example.com/login", properties.getBrowser().getSsoLoginUrl());
                    assertEquals(java.util.List.of("/sso/auth", "/portal/signin"),
                            properties.getLoginPathPatterns());
                    assertEquals("qwen-max", properties.getRequest().getModel());
                    assertTrue(properties.getRequest().isAutoLoopEnabled());
                    assertEquals("desktop", properties.getRequest().getClientType());
                    assertEquals(3, properties.getRequest().getFallbackSessionConcurrency());
                    assertEquals(List.of("/tmp/instructions"), properties.getInstructions().getDirectories());
                    assertEquals("direct", properties.getPermission().getWriteConfirmation());
                });
    }

    @EnableConfigurationProperties(TaiyiFlowProperties.class)
    static class PropertiesConfiguration {
    }
}
