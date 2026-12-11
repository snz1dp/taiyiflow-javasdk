package io.taiyiflow.sdk.starter;

import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.worker.ApprovalChannel;
import io.taiyiflow.sdk.worker.WorkerRole;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DigitalWorkerPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void hasExpectedDefaults() {
        runner.run(context -> {
            DigitalWorkerProperties properties = context.getBean(DigitalWorkerProperties.class);
            assertFalse(properties.isEnabled());
            assertTrue(properties.isAutoStart());
            assertNull(properties.getWorkerId());
            assertNull(properties.getDisplayName());
            assertEquals("/var/lib/taiyiflow/worker", properties.getWorkspace());
            assertNull(properties.getStateDir());
            assertEquals(WorkerRole.COLLABORATION_WORKER, properties.getRole());
            assertTrue(properties.getAbilities().isEmpty());
            assertNull(properties.getClientId());
            assertNull(properties.getDeviceId());
            assertEquals(3, properties.getConcurrency());
            assertEquals(Duration.ofSeconds(15), properties.getConnectTimeout());
            assertEquals(Duration.ofSeconds(30), properties.getDrainTimeout());
            assertEquals(Duration.ofSeconds(1200), properties.getStreamIdleTimeout());
            assertNull(properties.getToolExecutionTimeout());
            assertNull(properties.getMaxSessionConcurrency());
            assertFalse(properties.isBuiltinTools());
            assertTrue(properties.getAllowedShellCommands().isEmpty());
            assertFalse(properties.isScheduleTools());
            assertFalse(properties.isRequestUserAction());
            assertNull(properties.getShellCommandTimeout());
            assertNull(properties.getSubtaskMaxTasks());
            assertNull(properties.getSubtaskMaxParallelism());
            assertNull(properties.getSubtaskTimeout());
            assertEquals(RecoveryPolicy.AUTO, properties.getRecoveryPolicy());
            assertEquals(PermissionPolicy.CONFIRM, properties.getPermissionPolicy());
            assertEquals(ApprovalChannel.PLATFORM, properties.getApprovalChannel());
            assertEquals("chat", properties.getRequest().getInputType());
            assertEquals(-1, properties.getRequest().getFallbackSessionConcurrency());
            assertTrue(properties.getInstructions().getDirectories().isEmpty());
            assertTrue(properties.getPermission().getRules().isEmpty());
        });
    }

    @Test
    void bindsTaiyiFlowWorkerProperties() {
        runner.withPropertyValues(
                        "taiyiflow.worker.enabled=true",
                        "taiyiflow.worker.auto-start=false",
                        "taiyiflow.worker.worker-id=worker-1",
                        "taiyiflow.worker.display-name=Worker One",
                        "taiyiflow.worker.workspace=/tmp/worker",
                        "taiyiflow.worker.state-dir=/tmp/worker-state",
                        "taiyiflow.worker.role=PRIMARY_CLI",
                        "taiyiflow.worker.abilities=code,search",
                        "taiyiflow.worker.client-id=client-1",
                        "taiyiflow.worker.device-id=device-1",
                        "taiyiflow.worker.concurrency=5",
                        "taiyiflow.worker.connect-timeout=4s",
                        "taiyiflow.worker.drain-timeout=12s",
                        "taiyiflow.worker.stream-idle-timeout=30s",
                        "taiyiflow.worker.tool-execution-timeout=20m",
                        "taiyiflow.worker.max-session-concurrency=2",
                        "taiyiflow.worker.builtin-tools=true",
                        "taiyiflow.worker.allowed-shell-commands=ls,pwd",
                        "taiyiflow.worker.schedule-tools=true",
                        "taiyiflow.worker.request-user-action=true",
                        "taiyiflow.worker.shell-command-timeout=8s",
                        "taiyiflow.worker.subtask-max-tasks=10",
                        "taiyiflow.worker.subtask-max-parallelism=4",
                        "taiyiflow.worker.subtask-timeout=15m",
                        "taiyiflow.worker.recovery-policy=MANUAL",
                        "taiyiflow.worker.permission-policy=AUTO",
                        "taiyiflow.worker.approval-channel=LOCAL_CALLBACK",
                        "taiyiflow.worker.request.model=qwen-max",
                        "taiyiflow.worker.request.fallback-session-concurrency=3",
                        "taiyiflow.worker.instructions.directories=/tmp/worker-instructions",
                        "taiyiflow.worker.permission.write-confirmation=direct")
                .run(context -> {
                    DigitalWorkerProperties properties = context.getBean(DigitalWorkerProperties.class);
                    assertTrue(properties.isEnabled());
                    assertFalse(properties.isAutoStart());
                    assertEquals("worker-1", properties.getWorkerId());
                    assertEquals("Worker One", properties.getDisplayName());
                    assertEquals("/tmp/worker", properties.getWorkspace());
                    assertEquals("/tmp/worker-state", properties.getStateDir());
                    assertEquals(WorkerRole.PRIMARY_CLI, properties.getRole());
                    assertEquals(List.of("code", "search"), properties.getAbilities());
                    assertEquals("client-1", properties.getClientId());
                    assertEquals("device-1", properties.getDeviceId());
                    assertEquals(5, properties.getConcurrency());
                    assertEquals(Duration.ofSeconds(4), properties.getConnectTimeout());
                    assertEquals(Duration.ofSeconds(12), properties.getDrainTimeout());
                    assertEquals(Duration.ofSeconds(30), properties.getStreamIdleTimeout());
                    assertEquals(Duration.ofMinutes(20), properties.getToolExecutionTimeout());
                    assertEquals(2, properties.getMaxSessionConcurrency());
                    assertTrue(properties.isBuiltinTools());
                    assertEquals(List.of("ls", "pwd"), properties.getAllowedShellCommands());
                    assertTrue(properties.isScheduleTools());
                    assertTrue(properties.isRequestUserAction());
                    assertEquals(Duration.ofSeconds(8), properties.getShellCommandTimeout());
                    assertEquals(10, properties.getSubtaskMaxTasks());
                    assertEquals(4, properties.getSubtaskMaxParallelism());
                    assertEquals(Duration.ofMinutes(15), properties.getSubtaskTimeout());
                    assertEquals(RecoveryPolicy.MANUAL, properties.getRecoveryPolicy());
                    assertEquals(PermissionPolicy.AUTO, properties.getPermissionPolicy());
                    assertEquals(ApprovalChannel.LOCAL_CALLBACK, properties.getApprovalChannel());
                    assertEquals("qwen-max", properties.getRequest().getModel());
                    assertEquals(3, properties.getRequest().getFallbackSessionConcurrency());
                    assertEquals(List.of("/tmp/worker-instructions"),
                            properties.getInstructions().getDirectories());
                    assertEquals("direct", properties.getPermission().getWriteConfirmation());
                });
    }

    @EnableConfigurationProperties(DigitalWorkerProperties.class)
    static class PropertiesConfiguration {
    }
}
