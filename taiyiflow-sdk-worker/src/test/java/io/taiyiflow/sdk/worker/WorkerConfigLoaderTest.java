package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerConfigLoaderTest {

    @Test
    void loadsKebabCaseYamlAndRuntimeDefaults(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: http://localhost:8080
                auth:
                  type: API_KEY
                  token-secret: TAIYIFLOW_API_KEY
                identity:
                  worker-id: worker-1
                  display-name: Test Worker
                  abilities: [shell, files]
                workspace: /tmp/taiyiflow-worker
                state-dir: /tmp/taiyiflow-runtime-state
                outbox:
                  max-entries: 20
                  max-entry-bytes: 4096
                  max-total-bytes: 65536
                  max-retries: 5
                recovery-policy: AUTO
                permission-policy: CONFIRM
                approval:
                  channel: PLATFORM
                execution:
                  concurrency: 5
                  connect-timeout: PT20S
                extensions:
                  identity-validator: example.PlatformIdentityValidator
                  worker-registrar: example.IamWorkerRegistrar
                  task-handler: example.BusinessTaskHandler
                  task-reporter: example.BusinessTaskReporter
                  hooks: [example.MetricsHook]
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(config);

        assertEquals("http://localhost:8080", loaded.baseUrl());
        assertNull(loaded.serviceBaseUrl());
        assertEquals(WorkerConfig.AuthType.API_KEY, loaded.auth().type());
        assertEquals("TAIYIFLOW_API_KEY", loaded.auth().tokenSecret());
        assertEquals("worker-1", loaded.identity().workerId());
        assertEquals(WorkerRole.COLLABORATION_WORKER, loaded.identity().role());
        assertEquals(RecoveryPolicy.AUTO, loaded.recoveryPolicy());
        assertEquals(PermissionPolicy.CONFIRM, loaded.permissionPolicy());
        assertEquals(Path.of("/tmp/taiyiflow-runtime-state"), loaded.stateDir());
        assertEquals(20, loaded.outbox().maxEntries());
        assertEquals(4096L, loaded.outbox().maxEntryBytes());
        assertEquals(65536L, loaded.outbox().maxTotalBytes());
        assertEquals(5, loaded.outbox().maxRetries());
        assertEquals(ApprovalChannel.PLATFORM, loaded.approval().channel());
        assertEquals(5, loaded.execution().concurrency());
        assertEquals(Duration.ofSeconds(20), loaded.execution().connectTimeout());
        assertEquals(Duration.ofSeconds(30), loaded.execution().requestTimeout());
        assertEquals("example.PlatformIdentityValidator", loaded.extensions().identityValidator());
        assertEquals("example.IamWorkerRegistrar", loaded.extensions().workerRegistrar());
        assertEquals("example.BusinessTaskHandler", loaded.extensions().taskHandler());
        assertEquals("example.BusinessTaskReporter", loaded.extensions().taskReporter());
        assertTrue(loaded.tools().skills().toleratePlatformFailure());
    }

    @Test
    void serviceBaseUrlBindsFromKebabCaseYaml(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: http://gw/taiyi/composer
                service-base-url: https://svc.example.com/taiyi/backend
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(config);

        assertEquals("http://gw/taiyi/composer", loaded.baseUrl());
        assertEquals("https://svc.example.com/taiyi/backend", loaded.serviceBaseUrl());
    }

    @Test
    void authBaseUrlBindsFromKebabCaseYaml(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: http://gw/taiyi/composer
                auth-base-url: http://gw
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(config);

        assertEquals("http://gw/taiyi/composer", loaded.baseUrl());
        assertEquals("http://gw", loaded.authBaseUrl());

        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, "base-url: http://localhost:8080\n");
        assertNull(new WorkerConfigLoader().load(omitted).authBaseUrl(),
                "缺省不配置时保持 null（业务 baseUrl 换牌，直连部署零变化）");
    }

    @Test
    void watchdogTimeoutsBindWithSafeDefaults(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, """
                execution:
                  concurrency: 2
                """);
        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                execution:
                  stream-idle-timeout: PT0S
                  tool-execution-timeout: PT40M
                """);

        WorkerConfigLoader loader = new WorkerConfigLoader();
        WorkerConfig defaults = loader.load(omitted);
        assertEquals(Duration.ofSeconds(1200), defaults.execution().streamIdleTimeout());
        assertNull(defaults.execution().toolExecutionTimeout());

        WorkerConfig custom = loader.load(configured);
        assertEquals(Duration.ZERO, custom.execution().streamIdleTimeout());
        assertEquals(Duration.ofMinutes(40), custom.execution().toolExecutionTimeout());
    }

    @Test
    void defaultsAndOverridesPlatformFailureTolerance(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, """
                tools:
                  skills:
                    enabled: true
                """);
        Path explicitFalse = directory.resolve("explicit-false.yml");
        Files.writeString(explicitFalse, """
                tools:
                  skills:
                    enabled: true
                    tolerate-platform-failure: false
                """);

        WorkerConfigLoader loader = new WorkerConfigLoader();

        assertTrue(loader.load(omitted).tools().skills().toleratePlatformFailure());
        assertFalse(loader.load(explicitFalse).tools().skills().toleratePlatformFailure());
    }

    @Test
    void requestDefaultsBindFromYamlWithSafeDefaults(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, "base-url: http://localhost:8080\n");
        WorkerConfig.Request defaults = new WorkerConfigLoader().load(omitted).request();
        assertEquals("chat", defaults.inputType());
        assertEquals("chat", defaults.outputType());
        assertEquals(Boolean.FALSE, defaults.autoLoopEnabled());
        assertEquals("AUTO", defaults.imageGeneration());
        org.junit.jupiter.api.Assertions.assertNull(defaults.defaultFlowId());
        assertTrue(defaults.instructionDirectories().isEmpty());
        assertTrue(defaults.relationSessions().isEmpty());
        assertTrue(defaults.knowledgeScopes().isEmpty());
        assertTrue(defaults.knowledgeDocs().isEmpty());

        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                request:
                  model: qwen-max
                  reasoning: true
                  internet-search: true
                  knowledge-scopes: [scope-a, scope-b]
                  knowledge-docs: [doc-1]
                  auto-loop-enabled: true
                  auto-loop-max-rounds: 6
                  image-generation: "ON"
                  group-id: group-1
                  relation-sessions: [s-a, s-b]
                  agent-app-id: app-1
                  agent-app-owner-id: owner-1
                  client-context-dir: ctx
                  long-term-memory-enabled: true
                  cross-session-memory-enabled: false
                  instruction-directories: [/etc/taiyiflow/instructions]
                  default-flow-id: fallback-flow
                """);
        WorkerConfig.Request request = new WorkerConfigLoader().load(configured).request();
        assertEquals("qwen-max", request.model());
        assertEquals(Boolean.TRUE, request.reasoning());
        assertEquals(Boolean.TRUE, request.internetSearch());
        assertEquals(java.util.List.of("scope-a", "scope-b"), request.knowledgeScopes());
        assertEquals(java.util.List.of("doc-1"), request.knowledgeDocs());
        assertEquals(Boolean.TRUE, request.autoLoopEnabled());
        assertEquals(6, request.autoLoopMaxRounds());
        assertEquals("ON", request.imageGeneration());
        assertEquals("group-1", request.groupId());
        assertEquals(java.util.List.of("s-a", "s-b"), request.relationSessions());
        assertEquals("app-1", request.agentAppId());
        assertEquals("owner-1", request.agentAppOwnerId());
        assertEquals("ctx", request.clientContextDir());
        assertEquals(Boolean.TRUE, request.longTermMemoryEnabled());
        assertEquals(Boolean.FALSE, request.crossSessionMemoryEnabled());
        assertEquals(java.util.List.of(Path.of("/etc/taiyiflow/instructions")), request.instructionDirectories());
        assertEquals("fallback-flow", request.defaultFlowId());
    }

    @Test
    void permissionSectionBindsAndNormalizesToStricterDefaults(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, "base-url: http://localhost:8080\n");
        WorkerConfig defaults = new WorkerConfigLoader().load(omitted);
        var defaultSettings = defaults.permission().toSettings(defaults.permissionPolicy(), null);
        assertEquals(PermissionPolicy.CONFIRM, defaultSettings.getPolicy());
        assertEquals(io.taiyiflow.sdk.core.security.WriteConfirmation.CONFIRM, defaultSettings.getWriteConfirmation());
        assertEquals(io.taiyiflow.sdk.core.security.BrowserPermissionMode.ASK, defaultSettings.getBrowserPermissionMode());
        assertTrue(defaultSettings.getRules().isEmpty());
        assertTrue(defaultSettings.getCategoryPolicies().isEmpty());

        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                permission-policy: AUTO
                permission:
                  rules:
                    - action: deny
                      command-prefix: rm
                    - action: bogus
                      tool-name: Shell
                    - action: allow
                  write-confirmation: direct
                  categories:
                    shell: auto
                    file: readonly
                    bogus: auto
                    skill: bogus
                tools:
                  browser:
                    permission-mode: follow_a_plan
                """);
        WorkerConfig loaded = new WorkerConfigLoader().load(configured);
        assertEquals("follow_a_plan", loaded.tools().browser().permissionMode());
        var settings = loaded.permission().toSettings(loaded.permissionPolicy(),
                loaded.tools().browser().permissionMode());
        assertEquals(PermissionPolicy.AUTO, settings.getPolicy());
        assertEquals(io.taiyiflow.sdk.core.security.WriteConfirmation.DIRECT, settings.getWriteConfirmation());
        assertEquals(io.taiyiflow.sdk.core.security.BrowserPermissionMode.FOLLOW_A_PLAN,
                settings.getBrowserPermissionMode());
        // empty-selector rule dropped; unknown action normalized to ASK with lowercased name
        assertEquals(2, settings.getRules().size());
        assertEquals(io.taiyiflow.sdk.core.security.PermissionRule.Action.DENY, settings.getRules().get(0).action());
        assertEquals("rm", settings.getRules().get(0).commandPrefix());
        assertEquals(io.taiyiflow.sdk.core.security.PermissionRule.Action.ASK, settings.getRules().get(1).action());
        assertEquals("shell", settings.getRules().get(1).toolName());
        // unknown category keys and policy values are dropped
        assertEquals(2, settings.getCategoryPolicies().size());
        assertEquals(PermissionPolicy.AUTO,
                settings.getCategoryPolicies().get(io.taiyiflow.sdk.core.security.ToolCategory.SHELL));
        assertEquals(PermissionPolicy.READONLY,
                settings.getCategoryPolicies().get(io.taiyiflow.sdk.core.security.ToolCategory.FILE));
    }

    @Test
    void shellSubtaskClientTypeAndConcurrencyBindWithDefaults(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, "base-url: http://localhost:8080\n");
        WorkerConfig defaults = new WorkerConfigLoader().load(omitted);
        assertNull(defaults.tools().shell().commandTimeout());
        assertNull(defaults.tools().subtask().timeout());
        assertNull(defaults.tools().subtask().maxParallelism());
        assertNull(defaults.tools().subtask().maxTasks());
        assertNull(defaults.request().clientType());
        assertEquals(-1, defaults.request().fallbackSessionConcurrency());
        assertNull(defaults.execution().maxSessionConcurrency());

        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                execution:
                  max-session-concurrency: 2
                request:
                  client-type: desktop
                  fallback-session-concurrency: 3
                tools:
                  shell:
                    command-timeout: PT45S
                  subtask:
                    timeout: PT30M
                    max-parallelism: 2
                    max-tasks: 8
                """);
        WorkerConfig loaded = new WorkerConfigLoader().load(configured);
        assertEquals(2, loaded.execution().maxSessionConcurrency());
        assertEquals("desktop", loaded.request().clientType());
        assertEquals(3, loaded.request().fallbackSessionConcurrency());
        assertEquals(Duration.ofSeconds(45), loaded.tools().shell().commandTimeout());
        assertEquals(Duration.ofMinutes(30), loaded.tools().subtask().timeout());
        assertEquals(2, loaded.tools().subtask().maxParallelism());
        assertEquals(8, loaded.tools().subtask().maxTasks());
    }

    @Test
    void scheduleToolsBindFromYamlWithConservativeDefault(@TempDir Path directory) throws Exception {
        // S-7 (D1): omitted tools.schedule keeps schedule tools off.
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, "base-url: http://localhost:8080\n");
        assertFalse(new WorkerConfigLoader().load(omitted).tools().schedule().enabled());

        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                tools:
                  schedule:
                    enabled: true
                """);
        assertTrue(new WorkerConfigLoader().load(configured).tools().schedule().enabled());
    }

    @Test
    void requestUserActionBindsFromYamlWithConservativeDefault(@TempDir Path directory) throws Exception {
        // AT-A (AT-D6): omitted tools.request-user-action keeps the interaction tool off.
        Path omitted = directory.resolve("omitted-rua.yml");
        Files.writeString(omitted, "base-url: http://localhost:8080\n");
        assertFalse(new WorkerConfigLoader().load(omitted).tools().requestUserAction().enabled());

        Path configured = directory.resolve("configured-rua.yml");
        Files.writeString(configured, """
                tools:
                  request-user-action:
                    enabled: true
                """);
        assertTrue(new WorkerConfigLoader().load(configured).tools().requestUserAction().enabled());
    }

    @Test
    void principalCredentialSecretAndPrincipalIdBindFromYaml(@TempDir Path directory) throws Exception {
        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                base-url: http://gw/taiyi/composer
                auth:
                  type: API_KEY
                  token-secret: TAIYIFLOW_API_KEY
                  principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL
                identity:
                  worker-id: worker-1
                  principal-id: principal-uuid-1
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(configured);

        assertEquals("TAIYIFLOW_PRINCIPAL_CREDENTIAL", loaded.auth().principalCredentialSecret());
        assertEquals("principal-uuid-1", loaded.identity().principalId());
    }

    @Test
    void omittedPrincipalFieldsDefaultToNull(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("omitted.yml");
        Files.writeString(omitted, """
                auth:
                  type: API_KEY
                  token-secret: TAIYIFLOW_API_KEY
                identity:
                  worker-id: worker-1
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(omitted);

        assertNull(loaded.auth().principalCredentialSecret());
        assertNull(loaded.identity().principalId());
    }

    @Test
    void deviceNameParsedFromIdentitySection(@TempDir Path directory) throws Exception {
        Path configured = directory.resolve("device-name.yml");
        Files.writeString(configured, """
                base-url: http://gw/taiyi/composer
                auth:
                  type: API_KEY
                  token-secret: TAIYIFLOW_API_KEY
                identity:
                  worker-id: worker-1
                  device-name: backend-worker-1
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(configured);

        assertEquals("backend-worker-1", loaded.identity().deviceName());
    }

    @Test
    void omittedDeviceNameDefaultsToNull(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("no-device-name.yml");
        Files.writeString(omitted, """
                auth:
                  type: API_KEY
                  token-secret: TAIYIFLOW_API_KEY
                identity:
                  worker-id: worker-1
                """);

        WorkerConfig loaded = new WorkerConfigLoader().load(omitted);

        assertNull(loaded.identity().deviceName());
    }

    @Test
    void inlinePrincipalCredentialValueIsRejected(@TempDir Path directory) throws Exception {
        // D1=A 反证：worker.yml 不允许内联凭证值——未知字段直接报错，绝不静默忽略。
        Path inline = directory.resolve("inline.yml");
        Files.writeString(inline, """
                auth:
                  type: API_KEY
                  token-secret: TAIYIFLOW_API_KEY
                  principal-credential: tyac-inline-secret
                """);

        Exception error = org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> new WorkerConfigLoader().load(inline));
        assertTrue(error.getMessage().contains("principal-credential"));
        assertFalse(error.getMessage().contains("tyac-inline-secret"));
    }

    @Test
    void inlineAuthTokenValueIsRejected(@TempDir Path directory) throws Exception {
        Path inline = directory.resolve("inline-token.yml");
        Files.writeString(inline, """
                auth:
                  type: API_KEY
                  token: inline-api-key-value
                """);

        Exception error = org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> new WorkerConfigLoader().load(inline));
        assertTrue(error.getMessage().contains("token"));
        assertFalse(error.getMessage().contains("inline-api-key-value"));
    }

    @Test
    void browserLoginGateSettingsLoadWithDefaultsUnset(@TempDir Path directory) throws Exception {
        // AT-B（AT-D7）：缺省不注入（null → BrowserSettings 默认 loginGateDetection=true）；显式配置逐项透传。
        Path defaults = directory.resolve("defaults.yml");
        Files.writeString(defaults, """
                tools:
                  browser:
                    mode: HEADLESS
                """);
        WorkerConfig unset = new WorkerConfigLoader().load(defaults);
        assertNull(unset.tools().browser().loginGateDetection());
        assertNull(unset.tools().browser().loginPathPatterns());
        assertNull(unset.tools().browser().ssoLoginUrl());

        Path configured = directory.resolve("login-gate.yml");
        Files.writeString(configured, """
                tools:
                  browser:
                    mode: HEADLESS
                    login-gate-detection: false
                    login-path-patterns:
                      - /sso/auth
                    sso-login-url: https://sso.example.com/login
                """);
        WorkerConfig loaded = new WorkerConfigLoader().load(configured);
        assertEquals(Boolean.FALSE, loaded.tools().browser().loginGateDetection());
        assertEquals(java.util.List.of("/sso/auth"), loaded.tools().browser().loginPathPatterns());
        assertEquals("https://sso.example.com/login", loaded.tools().browser().ssoLoginUrl());
    }

    @Test
    void topLevelLoginPathPatternsLoadWithDefaultUnset(@TempDir Path directory) throws Exception {
        // 顶层 login-path-patterns（REST 凭证判定），与 tools.browser 的同名项互不影响。
        Path defaults = directory.resolve("defaults.yml");
        Files.writeString(defaults, "base-url: http://localhost\n");
        assertNull(new WorkerConfigLoader().load(defaults).loginPathPatterns(),
                "unset keeps the RestClient built-in defaults");

        Path configured = directory.resolve("login-paths.yml");
        Files.writeString(configured, """
                base-url: http://localhost
                login-path-patterns:
                  - /sso/auth
                  - /portal/signin
                """);
        assertEquals(java.util.List.of("/sso/auth", "/portal/signin"),
                new WorkerConfigLoader().load(configured).loginPathPatterns());
    }

    @Test
    void unknownBrowserPermissionModeFallsBackToAsk(@TempDir Path directory) throws Exception {
        Path configured = directory.resolve("configured.yml");
        Files.writeString(configured, """
                tools:
                  browser:
                    permission-mode: yolo
                """);
        WorkerConfig loaded = new WorkerConfigLoader().load(configured);
        var settings = loaded.permission().toSettings(loaded.permissionPolicy(),
                loaded.tools().browser().permissionMode());
        assertEquals(io.taiyiflow.sdk.core.security.BrowserPermissionMode.ASK,
                settings.getBrowserPermissionMode());
    }

    // ── Environment-variable substitution (${ENV_VAR} / ${ENV_VAR:default}) ──────────────

    /** Deterministic environment resolver for substitution tests. */
    private static WorkerConfigLoader loaderWithEnv(java.util.Map<String, String> env) {
        return new WorkerConfigLoader(env::get);
    }

    @Test
    void environmentVariableSubstitutionResolvesPlaceholder(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: ${TAIYIFLOW_BASE_URL}
                identity:
                  worker-id: ${TAIYIFLOW_WORKER_ID}
                """);

        WorkerConfig loaded = loaderWithEnv(java.util.Map.of(
                "TAIYIFLOW_BASE_URL", "http://injected:9000",
                "TAIYIFLOW_WORKER_ID", "worker-from-env")).load(config);

        assertEquals("http://injected:9000", loaded.baseUrl());
        assertEquals("worker-from-env", loaded.identity().workerId());
    }

    @Test
    void environmentVariableFallsBackToInlineDefaultWhenUnset(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: ${TAIYIFLOW_BASE_URL:http://default:8080}
                workspace: ${TAIYIFLOW_WORKSPACE:/var/lib/taiyiflow/worker}
                """);

        // TAIYIFLOW_BASE_URL unset → default used; TAIYIFLOW_WORKSPACE set → env wins.
        WorkerConfig loaded = loaderWithEnv(java.util.Map.of(
                "TAIYIFLOW_WORKSPACE", "/custom/workspace")).load(config);

        assertEquals("http://default:8080", loaded.baseUrl());
        assertEquals(java.nio.file.Path.of("/custom/workspace"), loaded.workspace());
    }

    @Test
    void environmentVariableDefaultIsOverriddenByEnvValue(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: ${TAIYIFLOW_BASE_URL:http://default:8080}
                """);

        WorkerConfig loaded = loaderWithEnv(java.util.Map.of(
                "TAIYLOW_BASE_URL_UNUSED", "x",
                "TAIYIFLOW_BASE_URL", "http://env-wins:1234")).load(config);

        assertEquals("http://env-wins:1234", loaded.baseUrl());
    }

    @Test
    void missingEnvironmentVariableWithoutDefaultFailsFast(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: ${TAIYIFLOW_BASE_URL}
                """);

        Exception error = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> loaderWithEnv(java.util.Map.of()).load(config));
        // Reports the variable name only; never leaks any value.
        assertTrue(error.getMessage().contains("TAIYIFLOW_BASE_URL"));
    }

    @Test
    void missingEnvironmentVariableErrorDoesNotLeakSecretValues(@TempDir Path directory) throws Exception {
        // Counter-evidence: a placeholder whose variable is unset must not surface any secret
        // material in the error message. The error reports only the variable name and guidance.
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: ${TAIYIFLOW_BASE_URL}
                auth:
                  type: API_KEY
                  token-secret: ${TAIYIFLOW_API_KEY}
                """);

        Exception error = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> loaderWithEnv(java.util.Map.of()).load(config));
        String message = error.getMessage();
        // The first unresolved placeholder (base-url) is reported by name.
        assertTrue(message.contains("TAIYIFLOW_BASE_URL"));
        // No value material is present because the variables were never set; the message carries
        // only variable names and guidance, never a resolved secret.
        assertFalse(message.contains("secret-value"));
        assertFalse(message.contains("tyac-"));
        assertFalse(message.contains("="));
    }

    @Test
    void environmentVariableSubstitutionWorksInsideListsAndNestedStructures(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: http://localhost:8080
                identity:
                  abilities:
                    - ${TAIYIFLOW_ABILITY_ONE}
                    - ${TAIYIFLOW_ABILITY_TWO:files}
                """);

        WorkerConfig loaded = loaderWithEnv(java.util.Map.of(
                "TAIYIFLOW_ABILITY_ONE", "shell")).load(config);

        assertEquals(java.util.List.of("shell", "files"), loaded.identity().abilities());
    }

    @Test
    void escapedPlaceholderIsEmittedLiterally(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: $${TAIYIFLOW_LITERAL}
                """);

        WorkerConfig loaded = loaderWithEnv(java.util.Map.of()).load(config);

        // "$${" escapes to a literal "${" without any environment lookup.
        assertEquals("${TAIYIFLOW_LITERAL}", loaded.baseUrl());
    }

    @Test
    void configWithoutPlaceholdersIsUnaffected(@TempDir Path directory) throws Exception {
        // Zero-regression guard: a plain config with no ${} must load exactly as before.
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                base-url: http://taiyiflow-platform:8080
                identity:
                  worker-id: backend-worker-1
                workspace: /var/lib/taiyiflow/worker
                """);

        WorkerConfig loaded = loaderWithEnv(java.util.Map.of()).load(config);

        assertEquals("http://taiyiflow-platform:8080", loaded.baseUrl());
        assertEquals("backend-worker-1", loaded.identity().workerId());
        assertEquals(java.nio.file.Path.of("/var/lib/taiyiflow/worker"), loaded.workspace());
    }
}
