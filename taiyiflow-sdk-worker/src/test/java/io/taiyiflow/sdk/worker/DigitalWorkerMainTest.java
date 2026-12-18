package io.taiyiflow.sdk.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DigitalWorkerMainTest {

    @Test
    void buildsConfiguredWorkerAndIsolatesHookFailures(@TempDir Path workspace) throws Exception {
        TestHook.stops.set(0);
        WorkerConfig config = config(workspace, TestValidator.class.getName());
        DigitalWorker worker = DigitalWorkerMain.build(config,
                name -> Map.of("API_KEY_SECRET", "secret-value").get(name));

        org.junit.jupiter.api.Assertions.assertEquals(ApprovalChannel.PLATFORM, worker.getApprovalChannel());
        worker.stop();

        org.junit.jupiter.api.Assertions.assertEquals(1, TestHook.stops.get());
    }

    @Test
    void coreWorkerClassDoesNotLinkOptionalBrowserModule() throws Exception {
        byte[] bytecode;
        try (var input = DigitalWorker.class.getResourceAsStream("DigitalWorker.class")) {
            bytecode = input.readAllBytes();
        }
        String constants = new String(bytecode, java.nio.charset.StandardCharsets.ISO_8859_1);
        org.junit.jupiter.api.Assertions.assertFalse(constants.contains("io/taiyiflow/sdk/browser"));
    }

    @Test
    void missingSecretFailsWithoutIncludingCredentialMaterial(@TempDir Path workspace) {
        WorkerConfig config = config(workspace, TestValidator.class.getName());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DigitalWorkerMain.build(config, name -> null));

        assertTrue(error.getMessage().contains("API_KEY_SECRET"));
    }

    @Test
    void persistentCredentialStoreMustBeOutsideWorkspace(@TempDir Path workspace) {
        WorkerConfig previous = config(workspace, TestValidator.class.getName());
        WorkerConfig.Auth auth = new WorkerConfig.Auth(
                WorkerConfig.AuthType.PERSISTENT_TOKEN, "PERSISTENT_SECRET", "device-1",
                workspace.resolve("credentials.json"), workspace.resolve("credentials.key"));
        WorkerConfig config = new WorkerConfig(
                previous.baseUrl(), auth, previous.identity(), previous.workspace(), previous.clientId(),
                previous.deviceId(), previous.recoveryPolicy(), previous.permissionPolicy(), previous.approval(),
                previous.execution(), previous.extensions());

        assertThrows(IllegalArgumentException.class,
                () -> DigitalWorkerMain.build(config, name -> "persistent-secret"));
    }

    @Test
    void requestDefaultsPropagateToWorker(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Request request = new WorkerConfig.Request(
                null, "chat", "chat", "qwen-max", true, null, List.of("scope-a"), List.of("doc-1"),
                true, 6, "ON", "group-1",
                List.of("s-a"), "app-1", "owner-1", "ctx", null, null,
                List.of(workspace.resolve("instructions")));
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions(), base.stateDir(), base.outbox(), base.tools(), request);
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            io.taiyiflow.sdk.RequestDefaults defaults = worker.getRequestDefaults();
            assertEquals("qwen-max", defaults.getModel());
            assertTrue(defaults.isAutoLoopEnabled());
            assertEquals(6, defaults.getAutoLoopMaxRounds());
            assertEquals(io.taiyiflow.sdk.RequestDefaults.ImageGeneration.ON, defaults.getImageGeneration());
            assertEquals(List.of("s-a"), defaults.getRelationSessions());
            assertEquals("group-1", defaults.getGroupId());
            assertEquals("scope-a", defaults.getKnowledgeScopes().get(0).asText());
            assertEquals("doc-1", defaults.getKnowledgeDocs().get(0).asText());
            assertEquals(1, worker.getInstructionDirectories().size());
        } finally {
            worker.stop();
        }

        DigitalWorker unconfigured = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            assertEquals("chat", unconfigured.getRequestDefaults().getInputType());
            assertEquals("chat", unconfigured.getRequestDefaults().getOutputType());
            org.junit.jupiter.api.Assertions.assertFalse(unconfigured.getRequestDefaults().isAutoLoopEnabled());
            assertTrue(unconfigured.getInstructionDirectories().isEmpty());
        } finally {
            unconfigured.stop();
        }
    }

    @Test
    void watchdogTimeoutsPropagateToWorker(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                new WorkerConfig.Execution(4, null, null, null, java.time.Duration.ZERO, java.time.Duration.ofMinutes(40)),
                base.extensions(), base.stateDir(), base.outbox(), base.tools(), base.request());
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            assertEquals(java.time.Duration.ZERO, worker.getStreamIdleTimeout());
            assertEquals(java.time.Duration.ofMinutes(40), worker.getToolExecutionTimeout());
        } finally {
            worker.stop();
        }

        DigitalWorker defaults = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            assertEquals(java.time.Duration.ofSeconds(1200), defaults.getStreamIdleTimeout());
            org.junit.jupiter.api.Assertions.assertNull(defaults.getToolExecutionTimeout());
        } finally {
            defaults.stop();
        }
    }

    @Test
    void toolAndClientTypeSettingsPropagateToWorker(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Tools tools = new WorkerConfig.Tools(true, List.of("sleep"), false, null, null,
                new WorkerConfig.Shell(java.time.Duration.ofSeconds(45)),
                new WorkerConfig.Subtask(java.time.Duration.ofMinutes(30), 2, 8));
        WorkerConfig.Request request = new WorkerConfig.Request(
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, "desktop", 3);
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                new WorkerConfig.Execution(4, null, null, null, null, null, 2),
                base.extensions(), base.stateDir(), base.outbox(), tools, request);
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            assertEquals("desktop", field(worker, "clientType"));
            assertEquals(java.time.Duration.ofSeconds(45), field(worker, "shellCommandTimeout"));
            assertEquals(8, field(worker, "subtaskMaxTasks"));
            assertEquals(2, field(worker, "subtaskMaxParallelism"));
            assertEquals(java.time.Duration.ofMinutes(30), field(worker, "subtaskTimeout"));
            assertEquals(2, field(worker, "maxSessionConcurrency"));
            assertEquals(3, field(worker, "fallbackSessionConcurrency"));
        } finally {
            worker.stop();
        }

        DigitalWorker defaults = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            org.junit.jupiter.api.Assertions.assertNull(field(defaults, "clientType"));
            org.junit.jupiter.api.Assertions.assertNull(field(defaults, "shellCommandTimeout"));
            assertEquals(16, field(defaults, "subtaskMaxTasks"));
            assertEquals(4, field(defaults, "subtaskMaxParallelism"));
            assertEquals(java.time.Duration.ofHours(1), field(defaults, "subtaskTimeout"));
            org.junit.jupiter.api.Assertions.assertNull(field(defaults, "maxSessionConcurrency"));
            assertEquals(-1, field(defaults, "fallbackSessionConcurrency"));
        } finally {
            defaults.stop();
        }
    }

    @Test
    void defaultFlowIdPropagatesToWorker(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Request request = new WorkerConfig.Request(
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, "fallback-flow");
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions(), base.stateDir(), base.outbox(), base.tools(), request);
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            assertEquals("fallback-flow", field(worker, "defaultFlowId"));
        } finally {
            worker.stop();
        }

        DigitalWorker defaults = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            org.junit.jupiter.api.Assertions.assertNull(field(defaults, "defaultFlowId"));
        } finally {
            defaults.stop();
        }
    }

    @Test
    void scheduleToolsFlagPropagatesToWorker(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Tools tools = new WorkerConfig.Tools(false, List.of(), false, null, null,
                null, null, new WorkerConfig.Schedule(true));
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions(), base.stateDir(), base.outbox(), tools, base.request());
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            assertEquals(true, field(worker, "scheduleToolsEnabled"));
        } finally {
            worker.stop();
        }

        // Counter-proof: omitted tools.schedule keeps the conservative default (off).
        DigitalWorker defaults = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            assertEquals(false, field(defaults, "scheduleToolsEnabled"));
        } finally {
            defaults.stop();
        }
    }

    @Test
    void requestUserActionFlagPropagatesToWorker(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Tools tools = new WorkerConfig.Tools(false, List.of(), false, null, null,
                null, null, null, new WorkerConfig.RequestUserAction(true));
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions(), base.stateDir(), base.outbox(), tools, base.request());
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            assertEquals(true, field(worker, "requestUserActionEnabled"));
        } finally {
            worker.stop();
        }

        // Counter-proof: omitted tools.request-user-action keeps the conservative default (off).
        DigitalWorker defaults = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            assertEquals(false, field(defaults, "requestUserActionEnabled"));
        } finally {
            defaults.stop();
        }
    }

    @Test
    void requestUserActionOnPrimaryCliBuildsFine(@TempDir Path workspace) throws Exception {
        // AT-D6: unlike schedule tools, request_user_action needs no collaboration route.
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Identity primary = new WorkerConfig.Identity(
                "worker-1", "Test Worker", WorkerRole.PRIMARY_CLI, List.of("shell"));
        WorkerConfig.Tools tools = new WorkerConfig.Tools(false, List.of(), false, null, null,
                null, null, null, new WorkerConfig.RequestUserAction(true));
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), primary, base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions(), base.stateDir(), base.outbox(), tools, base.request());
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "secret-value");
        try {
            assertEquals(true, field(worker, "requestUserActionEnabled"));
        } finally {
            worker.stop();
        }
    }

    @Test
    void scheduleToolsOnPrimaryCliFailsFastFromConfig(@TempDir Path workspace) {
        WorkerConfig base = config(workspace, TestValidator.class.getName());
        WorkerConfig.Identity primary = new WorkerConfig.Identity(
                "worker-1", "Test Worker", WorkerRole.PRIMARY_CLI, List.of("shell"));
        WorkerConfig.Tools tools = new WorkerConfig.Tools(false, List.of(), false, null, null,
                null, null, new WorkerConfig.Schedule(true));
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), primary, base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions(), base.stateDir(), base.outbox(), tools, base.request());
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> DigitalWorkerMain.build(configured, name -> "secret-value"));
        assertTrue(error.getMessage().contains("COLLABORATION_WORKER"));
    }

    // ── D7：内置身份校验器 ConfiguredIdentityValidator ───────────────────────────────────

    @Test
    void configuredIdentityValidatorAllowsMatchingAndRejectsMismatchingWorkerId() {
        WorkerIdentity matching = new WorkerIdentity("worker-1", "Test Worker");
        WorkerIdentity other = new WorkerIdentity("worker-2", "Other Worker");
        Set<Ability> abilities = Set.of(Ability.shell());

        // 配置了 worker-id：一致放行，不一致拒绝。
        ConfiguredIdentityValidator pinned = new ConfiguredIdentityValidator("worker-1");
        pinned.validate(matching, WorkerRole.COLLABORATION_WORKER, abilities);
        SecurityException rejected = assertThrows(SecurityException.class,
                () -> pinned.validate(other, WorkerRole.COLLABORATION_WORKER, abilities));
        assertTrue(rejected.getMessage().contains("worker-1"));
        assertTrue(rejected.getMessage().contains("worker-2"));

        // 未配置 worker-id：一律放行。
        new ConfiguredIdentityValidator().validate(other, WorkerRole.COLLABORATION_WORKER, abilities);
        new ConfiguredIdentityValidator().configuredWorkerId("  ").validate(other, WorkerRole.PRIMARY_CLI, abilities);
    }

    @Test
    void mainPinsConfiguredWorkerIdOnBuiltInValidator(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace, ConfiguredIdentityValidator.class.getName());
        DigitalWorker worker = DigitalWorkerMain.build(base, name -> "secret-value");
        try {
            java.lang.reflect.Field field = DigitalWorker.class.getDeclaredField("identityValidator");
            field.setAccessible(true);
            ConfiguredIdentityValidator validator = (ConfiguredIdentityValidator) field.get(worker);
            validator.validate(new WorkerIdentity("worker-1", "Test Worker"),
                    WorkerRole.COLLABORATION_WORKER, Set.of());
            assertThrows(SecurityException.class, () -> validator.validate(
                    new WorkerIdentity("worker-2", "Other Worker"),
                    WorkerRole.COLLABORATION_WORKER, Set.of()));
        } finally {
            worker.stop();
        }
    }

    /**
     * D7/D8 导出样例的 Java 运行时等价物：桌面端导出的 worker.yml + taiyiflow-worker.secrets.json
     * 不能原样加载——桌面端把校验器写成 Python 模块路径
     * {@code taiyiagent.worker.identity:ConfiguredIdentityValidator}，Java 无法加载（见
     * {@link #desktopPythonValidatorPathCannotBeLoadedByJavaRuntime()}）。本用例仅把该项改写为
     * Java 内置实现类名，其余内容（secrets-file、凭证/密钥路径布局、身份字段）与导出物一致，
     * 不设环境变量即可加载并完成认证装配。导出物格式一旦变化而 SDK 没跟上，这条用例会先失败。
     */
    @Test
    void loadsJavaRuntimeEquivalentOfDesktopExportedDeployConfig(@TempDir Path directory) throws Exception {
        Path secrets = directory.resolve("taiyiflow-worker.secrets.json");
        String ticket = "one-time-ticket";
        String principalCredential = "tyac-fake-principal-credential";
        Files.writeString(secrets, "{\"token\": \"" + ticket + "\", \"principal-credential\": \""
                + principalCredential + "\"}");
        Path config = directory.resolve("taiyiflow-worker.yml");
        Files.writeString(config, """
                base-url: https://gateway.example.com/taiyi/backend
                auth-base-url: https://gateway.example.com
                auth:
                  type: SSO_TICKET
                  secrets-file: <dir>/taiyiflow-worker.secrets.json
                  credential-file: <dir>/secure/credentials.enc
                  key-file: <dir>/secure/credentials.key
                identity:
                  worker-id: 3f2a9c1e-1111-4222-8333-444455556666
                  display-name: "研发助理"
                  role: COLLABORATION_WORKER
                workspace: <dir>/worker
                state-dir: <dir>/state
                extensions:
                  identity-validator: io.taiyiflow.sdk.worker.ConfiguredIdentityValidator
                """.replace("<dir>", directory.toString()));

        WorkerConfig loaded = new WorkerConfigLoader().load(config);

        assertEquals(WorkerConfig.AuthType.SSO_TICKET, loaded.auth().type());
        assertEquals(secrets, loaded.auth().secretsFile());
        assertNull(loaded.auth().deviceId());
        assertEquals(WorkerRole.COLLABORATION_WORKER, loaded.identity().role());
        assertEquals("研发助理", loaded.identity().displayName());
        assertEquals("3f2a9c1e-1111-4222-8333-444455556666", loaded.identity().workerId());
        assertEquals(directory.resolve("worker"), loaded.workspace());
        assertEquals(directory.resolve("state"), loaded.stateDir());
        assertEquals("https://gateway.example.com", loaded.authBaseUrl());
        assertFalse(loaded.toString().contains(ticket));
        assertFalse(loaded.toString().contains(principalCredential));

        DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> null);
        try {
            java.lang.reflect.Field authField = DigitalWorker.class.getDeclaredField("auth");
            authField.setAccessible(true);
            io.taiyiflow.sdk.worker.auth.WorkerAuth auth =
                    (io.taiyiflow.sdk.worker.auth.WorkerAuth) authField.get(worker);
            assertEquals(principalCredential, auth.principalCredential());
            // 导出配置不再绑定 device-id，实例用自己的设备标识
            assertTrue(auth.deviceId().matches("[0-9a-f]{32}"));
            assertTrue(auth.humanAccount());

            java.lang.reflect.Field validatorField = DigitalWorker.class.getDeclaredField("identityValidator");
            validatorField.setAccessible(true);
            ConfiguredIdentityValidator validator = (ConfiguredIdentityValidator) validatorField.get(worker);
            validator.validate(new WorkerIdentity("3f2a9c1e-1111-4222-8333-444455556666", "研发助理"),
                    WorkerRole.COLLABORATION_WORKER, Set.of());
        } finally {
            worker.stop();
        }
    }

    @Test
    void workspaceInstructionsFollowTheConfigDirectory(@TempDir Path directory) throws Exception {
        Path workspace = directory.resolve("workspace");
        // 没有随配置提供的 AGENTS.md：主工作区保持原样
        DigitalWorkerMain.installWorkspaceInstructions(directory, workspace);
        assertFalse(Files.exists(workspace));

        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("AGENTS.md"), "old");
        DigitalWorkerMain.installWorkspaceInstructions(directory, workspace);
        assertEquals("old", Files.readString(workspace.resolve("AGENTS.md")));

        Files.writeString(directory.resolve("AGENTS.md"), "新指令\n");
        DigitalWorkerMain.installWorkspaceInstructions(directory, workspace);
        assertEquals("新指令\n", Files.readString(workspace.resolve("AGENTS.md")));
        assertEquals(List.of("AGENTS.md"),
                Files.list(workspace).map(path -> path.getFileName().toString()).toList());
    }

    @Test
    void relativeConfigNameResolvesToTheWorkingDirectory() {
        Path workingDirectory = Path.of("").toAbsolutePath();
        for (String[] args : List.of(new String[] {"worker.yml"}, new String[] {"--config", "worker.yml"})) {
            Path config = DigitalWorkerMain.configPath(args);
            assertEquals(workingDirectory, config.getParent(), "parent of " + config);
            assertEquals(workingDirectory.resolve("worker.yml"), config);
        }
        // An explicit directory keeps it; the env/property default is resolved the same way.
        assertEquals(Path.of("conf").toAbsolutePath(), DigitalWorkerMain.configPath(new String[] {"conf/worker.yml"}).getParent());
    }

    /** Counterpart to the test above: the desktop-exported Python validator path is not loadable by Java. */
    @Test
    void desktopPythonValidatorPathCannotBeLoadedByJavaRuntime(@TempDir Path workspace) {
        WorkerConfig desktopAsIs = config(workspace, "taiyiagent.worker.identity:ConfiguredIdentityValidator");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DigitalWorkerMain.build(desktopAsIs, name -> "secret-value"));

        assertTrue(error.getMessage().contains("extensions.identity-validator")
                || error.getMessage().contains("Unable to load WorkerIdentityValidator"));
        assertTrue(error.getMessage().contains("taiyiagent.worker.identity:ConfiguredIdentityValidator"));
    }

    @Test
    void mainLeavesBuiltInValidatorOpenWhenWorkerIdUnset(@TempDir Path workspace) throws Exception {
        // D7 反证：identity.worker-id 未配置时，Main 不得给内置校验器钉死 workerId——任何身份都放行。
        // worker-id 缺省的部署靠 worker-registrar 在注册时推导身份（DigitalWorker 构建器要求二者至少其一）。
        WorkerConfig base = config(workspace, ConfiguredIdentityValidator.class.getName());
        WorkerConfig unpinned = new WorkerConfig(
                base.baseUrl(), base.auth(),
                new WorkerConfig.Identity(null, "Test Worker", WorkerRole.PRIMARY_CLI, List.of("shell")),
                base.workspace(), base.clientId(), base.deviceId(), base.recoveryPolicy(),
                base.permissionPolicy(), base.approval(), base.execution(),
                new WorkerConfig.Extensions(base.extensions().identityValidator(), TestRegistrar.class.getName(),
                        null, null, null, null, List.of()),
                base.stateDir(), base.outbox(), base.tools(), base.request());

        DigitalWorker worker = DigitalWorkerMain.build(unpinned, name -> "secret-value");
        try {
            ConfiguredIdentityValidator validator = (ConfiguredIdentityValidator) field(worker, "identityValidator");
            java.lang.reflect.Field configuredId = ConfiguredIdentityValidator.class.getDeclaredField("configuredWorkerId");
            configuredId.setAccessible(true);
            org.junit.jupiter.api.Assertions.assertNull(configuredId.get(validator));
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> validator.validate(
                    new WorkerIdentity("any-worker", "Any"), WorkerRole.PRIMARY_CLI, Set.of()));
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> validator.validate(
                    new WorkerIdentity("other-worker", "Other"), WorkerRole.COLLABORATION_WORKER, Set.of()));
        } finally {
            worker.stop();
        }
    }

    private static Object field(DigitalWorker worker, String name) throws Exception {
        java.lang.reflect.Field field = DigitalWorker.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(worker);
    }

    private static WorkerConfig config(Path workspace, String validator) {
        return new WorkerConfig(
                "http://127.0.0.1:1",
                new WorkerConfig.Auth(WorkerConfig.AuthType.API_KEY, "API_KEY_SECRET", null, null, null),
                new WorkerConfig.Identity("worker-1", "Test Worker", null, List.of("shell")),
                workspace, null, null, null, null, null,
                new WorkerConfig.Execution(4, null, null, null),
                new WorkerConfig.Extensions(validator, null, null, null, List.of(TestHook.class.getName())));
    }

    public static final class TestValidator implements WorkerIdentityValidator {
        @Override
        public void validate(WorkerIdentity identity, WorkerRole role, Set<Ability> abilities) {
        }
    }

    /** Never invoked at build time; stands in for deployments that derive identity at registration. */
    public static final class TestRegistrar implements WorkerRegistrar {
        @Override
        public WorkerRegistrationResult register(WorkerRegistrationRequest request) {
            throw new UnsupportedOperationException("not registered in this test");
        }
    }

    public static final class TestHook implements WorkerHook {
        private static final AtomicInteger stops = new AtomicInteger();

        @Override
        public void onStop() {
            stops.incrementAndGet();
            throw new IllegalStateException("hook failure must not escape");
        }
    }
}
