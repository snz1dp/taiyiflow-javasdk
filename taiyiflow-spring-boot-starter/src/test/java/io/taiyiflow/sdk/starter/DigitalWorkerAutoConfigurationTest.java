package io.taiyiflow.sdk.starter;

import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.worker.ApprovalChannel;
import io.taiyiflow.sdk.worker.DigitalWorker;
import io.taiyiflow.sdk.worker.PlatformTaskReporter;
import io.taiyiflow.sdk.worker.TaskExecutor;
import io.taiyiflow.sdk.worker.WorkerIdentityValidator;
import io.taiyiflow.sdk.worker.WorkerRegistrar;
import io.taiyiflow.sdk.worker.WorkerRegistrationResult;
import io.taiyiflow.sdk.worker.WorkerIdentity;
import io.taiyiflow.sdk.worker.WorkerState;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DigitalWorkerAutoConfigurationTest {

    @Test
    void assemblesWorkerWithoutStartingConnection(@TempDir Path workspace) {
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.jwt("jwt-token"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    DigitalWorker worker = context.getBean(DigitalWorker.class);
                    assertEquals(WorkerState.OFFLINE, worker.getState());
                    assertEquals(RecoveryPolicy.AUTO, worker.getRecoveryPolicy());
                    assertEquals(ApprovalChannel.PLATFORM, worker.getApprovalChannel());
                    assertTrue(defaultTaskReporter(worker) instanceof PlatformTaskReporter);
                    assertFalse(context.containsBean("digitalWorkerLifecycle"));
                });
    }

    @Test
    void appliesWorkerRequestDefaults(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues(
                        "taiyiflow.worker.request.model=qwen-max",
                        "taiyiflow.worker.request.auto-loop-enabled=true",
                        "taiyiflow.worker.instructions.directories=" + workspace.resolve("instructions"))
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    DigitalWorker worker = context.getBean(DigitalWorker.class);
                    assertEquals("qwen-max", worker.getRequestDefaults().getModel());
                    assertTrue(worker.getRequestDefaults().isAutoLoopEnabled());
                    assertEquals("chat", worker.getRequestDefaults().getInputType());
                    assertEquals(1, worker.getInstructionDirectories().size());
                });
    }

    @Test
    void appliesWorkerWatchdogTimeouts(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues(
                        "taiyiflow.worker.stream-idle-timeout=30s",
                        "taiyiflow.worker.tool-execution-timeout=45m")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    DigitalWorker worker = context.getBean(DigitalWorker.class);
                    assertEquals(java.time.Duration.ofSeconds(30), worker.getStreamIdleTimeout());
                    assertEquals(java.time.Duration.ofMinutes(45), worker.getToolExecutionTimeout());
                });
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    DigitalWorker worker = context.getBean(DigitalWorker.class);
                    assertEquals(java.time.Duration.ofSeconds(1200), worker.getStreamIdleTimeout());
                    assertNull(worker.getToolExecutionTimeout());
                });
    }

    @Test
    void requiresPlatformIdentityValidator(@TempDir Path workspace) {
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .run(context -> assertTrue(context.getStartupFailure().getMessage().contains("identityValidator")));
    }

    @Test
    void assemblesRegistrarWithoutConfiguredWorkerId(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues("taiyiflow.worker.worker-id=")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerRegistrar.class, () -> request -> WorkerRegistrationResult.of(
                        WorkerIdentity.of("registered-worker", request.displayName())))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(WorkerState.OFFLINE, context.getBean(DigitalWorker.class).getState());
                });
    }

    @Test
    void backsOffWhenWorkerIsDisabled() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DigitalWorkerAutoConfiguration.class))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertFalse(context.containsBean("digitalWorker"));
                });
    }

    @Test
    void appliesToolClientTypeAndConcurrencyProperties(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues(
                        "taiyiflow.worker.builtin-tools=true",
                        "taiyiflow.worker.allowed-shell-commands=sleep",
                        "taiyiflow.worker.shell-command-timeout=45s",
                        "taiyiflow.worker.subtask-max-tasks=8",
                        "taiyiflow.worker.subtask-max-parallelism=2",
                        "taiyiflow.worker.subtask-timeout=30m",
                        "taiyiflow.worker.max-session-concurrency=2",
                        "taiyiflow.worker.request.client-type=desktop",
                        "taiyiflow.worker.request.fallback-session-concurrency=3")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    DigitalWorker worker = context.getBean(DigitalWorker.class);
                    assertEquals("desktop", field(worker, "clientType"));
                    assertEquals(java.time.Duration.ofSeconds(45), field(worker, "shellCommandTimeout"));
                    assertEquals(8, field(worker, "subtaskMaxTasks"));
                    assertEquals(2, field(worker, "subtaskMaxParallelism"));
                    assertEquals(java.time.Duration.ofMinutes(30), field(worker, "subtaskTimeout"));
                    assertEquals(2, field(worker, "maxSessionConcurrency"));
                    assertEquals(3, field(worker, "fallbackSessionConcurrency"));
                });
    }

    @Test
    void passesServiceBaseUrlThroughToWorker(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues("taiyiflow.service-base-url=https://svc.example.com/taiyi/backend")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals("https://svc.example.com/taiyi/backend",
                            field(context.getBean(DigitalWorker.class), "serviceBaseUrl"));
                });
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    // Unset: derivation happens inside TaiyiAgent at agent creation time.
                    assertNull(field(context.getBean(DigitalWorker.class), "serviceBaseUrl"));
                });
    }

    @Test
    void passesAuthBaseUrlThroughToWorker(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues("taiyiflow.auth-base-url=https://gw.example.com")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals("https://gw.example.com",
                            field(context.getBean(DigitalWorker.class), "authBaseUrl"));
                });
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    // Unset: exchange stays on the business baseUrl (decision A, zero default change).
                    assertNull(field(context.getBean(DigitalWorker.class), "authBaseUrl"));
                });
    }

    @Test
    void defaultFlowFallbackResolutionOrder(@TempDir Path workspace) {
        // Explicit worker request.default-flow-id wins over the platform flow-id.
        runner(workspace)
                .withPropertyValues(
                        "taiyiflow.flow-id=platform-flow",
                        "taiyiflow.worker.request.default-flow-id=worker-flow")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals("worker-flow", field(context.getBean(DigitalWorker.class), "defaultFlowId"));
                });
        // Platform flow-id doubles as the worker fallback when the worker section is unset.
        runner(workspace)
                .withPropertyValues("taiyiflow.flow-id=platform-flow")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals("platform-flow", field(context.getBean(DigitalWorker.class), "defaultFlowId"));
                });
        // use-default-flow maps to the SERVER_DEFAULT sentinel (resolved at start()).
        runner(workspace)
                .withPropertyValues("taiyiflow.use-default-flow=true")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(DigitalWorker.USE_SERVER_DEFAULT_FLOW,
                            field(context.getBean(DigitalWorker.class), "defaultFlowId"));
                });
        // Nothing configured: fail-fast behavior stays (null fallback).
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNull(field(context.getBean(DigitalWorker.class), "defaultFlowId"));
                });
    }

    @Test
    void scheduleToolsPropertyPropagatesToWorker(@TempDir Path workspace) {
        // S-7 (D1): explicit opt-in reaches the worker builder.
        runner(workspace)
                .withPropertyValues("taiyiflow.worker.schedule-tools=true")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(true, field(context.getBean(DigitalWorker.class), "scheduleToolsEnabled"));
                });
        // Counter-proof: default stays off.
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(false, field(context.getBean(DigitalWorker.class), "scheduleToolsEnabled"));
                });
    }

    @Test
    void requestUserActionPropertyPropagatesToWorker(@TempDir Path workspace) {
        // AT-A (AT-D6): explicit opt-in reaches the worker builder.
        runner(workspace)
                .withPropertyValues("taiyiflow.worker.request-user-action=true")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(true, field(context.getBean(DigitalWorker.class), "requestUserActionEnabled"));
                });
        // Counter-proof: default stays off.
        runner(workspace)
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(false, field(context.getBean(DigitalWorker.class), "requestUserActionEnabled"));
                });
    }

    @Test
    void requestUserActionOnPrimaryCliStartsFine(@TempDir Path workspace) {
        // AT-D6: unlike schedule tools, no collaboration route is required.
        runner(workspace)
                .withPropertyValues(
                        "taiyiflow.worker.request-user-action=true",
                        "taiyiflow.worker.role=PRIMARY_CLI")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(true, field(context.getBean(DigitalWorker.class), "requestUserActionEnabled"));
                });
    }

    @Test
    void scheduleToolsOnPrimaryCliFailsContextStartup(@TempDir Path workspace) {
        runner(workspace)
                .withPropertyValues(
                        "taiyiflow.worker.schedule-tools=true",
                        "taiyiflow.worker.role=PRIMARY_CLI")
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("api-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { })
                .run(context -> assertTrue(context.getStartupFailure().getMessage()
                        .contains("COLLABORATION_WORKER")));
    }

    private static Object field(DigitalWorker worker, String name) throws Exception {
        java.lang.reflect.Field field = DigitalWorker.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(worker);
    }

    private static Object defaultTaskReporter(DigitalWorker worker) throws Exception {
        Object executor = field(worker, "taskExecutor");
        java.lang.reflect.Field field = TaskExecutor.class.getDeclaredField("reporter");
        field.setAccessible(true);
        return field.get(executor);
    }

    private static ApplicationContextRunner runner(Path workspace) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DigitalWorkerAutoConfiguration.class))
                .withPropertyValues(
                        "taiyiflow.base-url=http://127.0.0.1:1",
                        "taiyiflow.worker.enabled=true",
                        "taiyiflow.worker.auto-start=false",
                        "taiyiflow.worker.worker-id=worker-1",
                        "taiyiflow.worker.display-name=Test Worker",
                        "taiyiflow.worker.workspace=" + workspace);
    }
}
