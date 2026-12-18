package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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

        // D8: skills and the platform skill source default to on.
        assertTrue(loader.load(omitted).tools().skills().enabled());
        assertTrue(loader.load(omitted).tools().skills().platformEnabled());
        assertTrue(loader.load(omitted).tools().skills().toleratePlatformFailure());
        assertFalse(loader.load(explicitFalse).tools().skills().toleratePlatformFailure());
    }

    @Test
    void platformMcpDefaultsAndOverrides(@TempDir Path directory) throws Exception {
        Path omitted = directory.resolve("mcp-default.yml");
        Files.writeString(omitted, """
                base-url: http://localhost:8080
                """);
        Path configured = directory.resolve("mcp-configured.yml");
        Files.writeString(configured, """
                mcp:
                  enabled: false
                  # 已删除的配置项：旧配置里保留它不影响加载
                  allowed-commands: [npx, node]
                  request-timeout: PT5S
                tools:
                  skills:
                    enabled: false
                    platform-enabled: false
                """);

        WorkerConfigLoader loader = new WorkerConfigLoader();
        WorkerConfig.Mcp defaults = loader.load(omitted).mcp();
        assertTrue(defaults.enabled());
        assertEquals(Duration.ofSeconds(30), defaults.requestTimeout());

        WorkerConfig custom = loader.load(configured);
        assertFalse(custom.mcp().enabled());
        assertEquals(Duration.ofSeconds(5), custom.mcp().requestTimeout());
        assertFalse(custom.tools().skills().enabled());
        assertFalse(custom.tools().skills().platformEnabled());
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

    // ── auth.secrets-file（D8）：部署方提供的明文凭证文件，与 *-secret 互斥 ─────────────────

    private static final String FILE_TOKEN = "fake-gateway-token";
    private static final String FILE_PRINCIPAL = "tyac-fake-principal-credential";

    /** Minimal worker.yml with the given (already two-space indented) auth lines. */
    private static Path writeConfig(Path directory, String name, String... authLines) throws IOException {
        Path config = directory.resolve(name);
        Files.writeString(config, """
                base-url: http://127.0.0.1:1
                workspace: <dir>/worker
                auth:
                <auth>
                identity:
                  worker-id: worker-1
                  display-name: Test Worker
                extensions:
                  identity-validator: %s
                """.formatted(DigitalWorkerMainTest.TestValidator.class.getName())
                .replace("<dir>", directory.toString())
                .replace("<auth>", String.join("\n", authLines)));
        return config;
    }

    private static Path writeSecrets(Path directory, String name, String json) throws IOException {
        Path secrets = directory.resolve(name);
        Files.createDirectories(secrets.getParent());
        Files.writeString(secrets, json);
        return secrets;
    }

    private static io.taiyiflow.sdk.worker.auth.WorkerAuth authOf(DigitalWorker worker) throws Exception {
        java.lang.reflect.Field field = DigitalWorker.class.getDeclaredField("auth");
        field.setAccessible(true);
        return (io.taiyiflow.sdk.worker.auth.WorkerAuth) field.get(worker);
    }

    private static IllegalArgumentException buildFails(WorkerConfig config) {
        return org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                // name -> null proves the *-secret environment path is never consulted
                () -> DigitalWorkerMain.build(config, name -> null));
    }

    @Test
    void secretsFileBindsFromKebabCaseYamlAndExpandsPathPlaceholders(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "secure/taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\"}");
        Path config = directory.resolve("worker.yml");
        Files.writeString(config, """
                auth:
                  type: API_KEY
                  secrets-file: ${TAIYIFLOW_SECRETS_FILE}
                """);

        WorkerConfig loaded = loaderWithEnv(java.util.Map.of(
                "TAIYIFLOW_SECRETS_FILE", secrets.toString())).load(config);

        assertEquals(secrets, loaded.auth().secretsFile());
        assertNull(loaded.auth().tokenSecret());
        assertNull(loaded.auth().principalCredentialSecret());
    }

    @Test
    void secretsFileSuppliesTokenAndPrincipalCredential(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\", \"principal-credential\": \"" + FILE_PRINCIPAL + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        // Secrets never enter the config record: toString carries the path only.
        assertFalse(loaded.toString().contains(FILE_TOKEN));
        assertFalse(loaded.toString().contains(FILE_PRINCIPAL));

        DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> null);
        try {
            assertEquals(FILE_TOKEN, authOf(worker).accessToken());
            assertEquals(FILE_PRINCIPAL, authOf(worker).principalCredential());
        } finally {
            worker.stop();
        }
    }

    @Test
    void secretsFileWithoutPrincipalCredentialSuppliesTokenOnly(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> null);
        try {
            assertEquals(FILE_TOKEN, authOf(worker).accessToken());
            assertNull(authOf(worker).principalCredential());
        } finally {
            worker.stop();
        }
    }

    @Test
    void secretsFileCannotBeCombinedWithTokenSecret(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  token-secret: TAIYIFLOW_API_KEY", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("auth.secrets-file"));
        assertTrue(error.getMessage().contains("auth.token-secret"));
        assertTrue(error.getMessage().contains(secrets.toString()));
        assertFalse(error.getMessage().contains(FILE_TOKEN));
    }

    @Test
    void secretsFileCannotBeCombinedWithPrincipalCredentialSecret(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets,
                "  principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL"));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("auth.secrets-file"));
        assertTrue(error.getMessage().contains("auth.principal-credential-secret"));
        assertTrue(error.getMessage().contains(secrets.toString()));
        assertFalse(error.getMessage().contains(FILE_TOKEN));
    }

    @Test
    void missingSecretsFileFailsWithPathOnly(@TempDir Path directory) throws Exception {
        Path secrets = directory.resolve("missing/taiyiflow-worker.secrets.json");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("auth.secrets-file"));
        assertTrue(error.getMessage().contains(secrets.toString()));
        assertNull(error.getCause(), "cause chain could carry file content");
    }

    @Test
    void invalidSecretsFileFailsWithPathOnlyWithoutContents(@TempDir Path directory) throws Exception {
        Path invalid = writeSecrets(directory, "broken.json",
                "{\"token\": \"" + FILE_TOKEN + "\", \"principal-credential\": " + FILE_PRINCIPAL + "}");
        IllegalArgumentException error = buildFails(new WorkerConfigLoader().load(
                writeConfig(directory, "invalid.yml", "  type: API_KEY", "  secrets-file: " + invalid)));
        assertTrue(error.getMessage().contains("auth.secrets-file"));
        assertTrue(error.getMessage().contains(invalid.toString()));
        assertFalse(error.getMessage().contains(FILE_TOKEN));
        assertFalse(error.getMessage().contains(FILE_PRINCIPAL));
        assertNull(error.getCause(), "Jackson's parse message embeds a source snippet");

        Path array = writeSecrets(directory, "array.json", "[]");
        error = buildFails(new WorkerConfigLoader().load(
                writeConfig(directory, "array.yml", "  type: API_KEY", "  secrets-file: " + array)));
        assertTrue(error.getMessage().contains(array.toString()));
    }

    @Test
    void secretsFileWithoutTokenKeyFailsWithPathOnly(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"principal-credential\": \"" + FILE_PRINCIPAL + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("token"));
        assertTrue(error.getMessage().contains(secrets.toString()));
        assertFalse(error.getMessage().contains(FILE_PRINCIPAL));
    }

    @Test
    void secretsFilePrincipalCredentialKeepsPrefixValidation(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\", \"principal-credential\": \"fake-without-prefix\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("tyac-"));
        assertFalse(error.getMessage().contains("fake-without-prefix"));
    }

    @Test
    void blankSecretsFileIsTreatedAsNotConfigured(@TempDir Path directory) throws Exception {
        // 现状：loader 原样保留空白路径（空串 / 空白 / 空默认值 `${VAR:}` 解析出的空串），
        // DigitalWorkerMain.createAuth 才把 toString 为空白的 secrets-file 视为「未配置」，
        // 回落到 token-secret 环境变量；此时即使同时写了 token-secret 也不触发 D8 互斥报错。
        for (String blank : new String[] {"\"\"", "\"   \"", "${TAIYIFLOW_SECRETS_FILE:}"}) {
            WorkerConfig loaded = new WorkerConfigLoader(
                    name -> name.equals("TAIYIFLOW_API_KEY") ? "token-from-env" : null)
                    .load(writeConfig(directory, "blank.yml", "  type: API_KEY",
                            "  token-secret: TAIYIFLOW_API_KEY", "  secrets-file: " + blank));

            assertTrue(loaded.auth().secretsFile().toString().isBlank(), "loader keeps: " + blank);

            DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> "token-from-env");
            try {
                assertEquals("token-from-env", authOf(worker).accessToken(),
                        "blank secrets-file must not be read: " + blank);
                assertNull(authOf(worker).principalCredential());
            } finally {
                worker.stop();
            }
        }
    }

    @Test
    void secretsFileTokenMustBeAStringAndErrorOmitsFileContents(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": 1234567890123456789, \"principal-credential\": \"" + FILE_PRINCIPAL + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("auth.secrets-file"));
        assertTrue(error.getMessage().contains("\"token\""));
        assertTrue(error.getMessage().contains(secrets.toString()));
        // The non-string value is reported by key name only — never the file contents.
        assertFalse(error.getMessage().contains("1234567890123456789"));
        assertFalse(error.getMessage().contains(FILE_PRINCIPAL));
        assertNull(error.getCause());
    }

    @Test
    void unresolvedSecretsFilePlaceholderFailsByVariableNameOnly(@TempDir Path directory) throws Exception {
        Path config = writeConfig(directory, "worker.yml", "  type: API_KEY",
                "  secrets-file: ${TAIYIFLOW_SECRETS_FILE}");

        IOException error = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> loaderWithEnv(java.util.Map.of()).load(config));

        // The generic ${VAR} resolver fails fast before any auth wiring; the message names the
        // variable and the ${VAR:default} escape hatch, never a path or file contents.
        assertEquals("Missing required environment variable(s) for worker configuration: "
                + "TAIYIFLOW_SECRETS_FILE; set them or provide a ${VAR:default} fallback", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    void emptySecretsFileFailsWithPathOnly(@TempDir Path directory) throws Exception {
        // 零字节文件：Jackson 读不到任何 JSON 值（非对象），按「必须包含 JSON 对象」报错。
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json", "");
        assertEquals(0L, Files.size(secrets));
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertEquals("auth.secrets-file must contain a JSON object: " + secrets, error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    void secretsFileTokenIsTheOneInEffectForPersistentTokenAuth(@TempDir Path directory) throws Exception {
        // PERSISTENT_TOKEN + secrets-file：持久令牌只在换牌时使用（accessToken 换牌前为 null），
        // 因此以本地桩网关的 /xeai/sso/salt 与 /xeai/sso 请求取证——两处携带的
        // persistent_token 都必须是文件里的 token；secrets provider 一律返回 null，证明未读环境变量。
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: PERSISTENT_TOKEN", "  secrets-file: " + secrets, "  device-id: device-1",
                "  credential-file: " + directory.resolve("secure/credentials.enc"),
                "  key-file: " + directory.resolve("secure/credentials.key")));
        java.util.concurrent.atomic.AtomicReference<String> saltQuery = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> ssoForm = new java.util.concurrent.atomic.AtomicReference<>();
        com.sun.net.httpserver.HttpServer gateway = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/xeai/sso/salt", exchange -> {
            saltQuery.set(exchange.getRequestURI().getRawQuery());
            respondJson(exchange, "{\"code\":0,\"data\":{\"ticket\":\"salt-ticket\",\"value\":\"salt-value\"}}");
        });
        gateway.createContext("/xeai/sso", exchange -> {
            ssoForm.set(new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
            respondJson(exchange, "{\"code\":0,\"data\":{\"access_token\":\"access-exchanged-on-file-token\"}}");
        });
        gateway.start();
        try {
            DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> null);
            try {
                authOf(worker).authenticate("http://127.0.0.1:" + gateway.getAddress().getPort());

                assertEquals("access-exchanged-on-file-token", authOf(worker).accessToken());
                assertEquals("device-1", authOf(worker).deviceId());
                assertTrue(authOf(worker).humanAccount());
                assertEquals(FILE_TOKEN, parameterValue(saltQuery.get(), "persistent_token"));
                assertEquals(FILE_TOKEN, parameterValue(ssoForm.get(), "persistent_token"));
            } finally {
                worker.stop();
            }
        } finally {
            gateway.stop(0);
        }
    }

    @Test
    void privateKeySecretBindsFromYamlAndSignsTokens(@TempDir Path directory) throws Exception {
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: RS256_PRIVATE_KEY", "  token-secret: TAIYI_APP_TOKEN",
                "  private-key-secret: TAIYI_PRIVATE_KEY"));
        assertEquals(WorkerConfig.AuthType.RS256_PRIVATE_KEY, loaded.auth().type());
        assertEquals("TAIYI_PRIVATE_KEY", loaded.auth().privateKeySecret());

        java.util.Map<String, String> environment = java.util.Map.of(
                "TAIYI_APP_TOKEN", "app-token-1", "TAIYI_PRIVATE_KEY", pem(generateKeyPair()));
        DigitalWorker worker = DigitalWorkerMain.build(loaded, environment::get);
        try {
            io.taiyiflow.sdk.worker.auth.WorkerAuth auth = authOf(worker);
            String token = auth.accessToken();
            assertEquals(3, token.split("\\.").length);
            com.fasterxml.jackson.databind.JsonNode claims = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
            assertEquals("app-token-1", claims.required("iss").asText());
            assertFalse(auth.humanAccount());
        } finally {
            worker.stop();
        }
        assertEquals("Secret is missing or blank: TAIYI_PRIVATE_KEY",
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> DigitalWorkerMain.build(loaded, name -> "TAIYI_APP_TOKEN".equals(name) ? "t" : " "))
                .getMessage());
        // 未声明 auth.private-key-secret 时报错点名这个字段
        WorkerConfig unnamed = new WorkerConfigLoader().load(writeConfig(directory, "unnamed.yml",
                "  type: RS256_PRIVATE_KEY", "  token-secret: TAIYI_APP_TOKEN"));
        assertEquals("Secret is missing or blank: null",
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> DigitalWorkerMain.build(unnamed, name -> "t")).getMessage());
    }

    @Test
    void secretsFileSuppliesThePrivateKey(@TempDir Path directory) throws Exception {
        java.security.KeyPair pair = generateKeyPair();
        String privateKey = pem(pair);
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + FILE_TOKEN + "\", \"private-key\": \"" + privateKey.replace("\n", "\\n")
                        + "\", \"principal-credential\": \"tyac-principal\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: RS256_PRIVATE_KEY", "  secrets-file: " + secrets));
        // The secrets provider answers null for everything: the key comes from the file only.
        DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> null);
        try {
            io.taiyiflow.sdk.worker.auth.WorkerAuth auth = authOf(worker);
            String[] parts = auth.accessToken().split("\\.");
            assertEquals(3, parts.length);
            assertEquals("tyac-principal", auth.principalCredential());
            // The token is signed by the private key of the file: the matching public key verifies it.
            java.security.Signature verifier = java.security.Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pair.getPublic());
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));
        } finally {
            worker.stop();
        }

        Path noKey = writeSecrets(directory, "no-key.json", "{\"token\": \"" + FILE_TOKEN + "\"}");
        WorkerConfig missing = new WorkerConfigLoader().load(writeConfig(directory, "missing.yml",
                "  type: RS256_PRIVATE_KEY", "  secrets-file: " + noKey));
        assertEquals("Secret is missing or blank: 'private-key' key of auth.secrets-file",
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> DigitalWorkerMain.build(missing, name -> null)).getMessage());
        Path notText = writeSecrets(directory, "not-text.json",
                "{\"token\": \"" + FILE_TOKEN + "\", \"private-key\": 123456789}");
        WorkerConfig invalid = new WorkerConfigLoader().load(writeConfig(directory, "invalid.yml",
                "  type: RS256_PRIVATE_KEY", "  secrets-file: " + notText));
        IllegalArgumentException error = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> DigitalWorkerMain.build(invalid, name -> null));
        assertTrue(error.getMessage().contains("invalid \"private-key\" key"));
        assertFalse(error.getMessage().contains("123456789"));
    }

    @Test
    void secretsFileCannotBeCombinedWithPrivateKeySecret(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json", "{\"token\": \"t\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: API_KEY", "  private-key-secret: TAIYI_PRIVATE_KEY", "  secrets-file: " + secrets));
        IllegalArgumentException error = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> DigitalWorkerMain.build(loaded, name -> null));
        assertTrue(error.getMessage().contains("auth.private-key-secret"));
        assertTrue(error.getMessage().contains("auth.secrets-file"));
    }

    private static java.security.KeyPair generateKeyPair() throws Exception {
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String pem(java.security.KeyPair pair) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                .encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";
    }

    @Test
    void ssoTicketInSecretsFileBootstrapsTheWorkerOwnPersistentToken(@TempDir Path directory) throws Exception {
        // SSO_TICKET + secrets-file：token 是一次性部署票据，首次启动用它换会话令牌并申请实例自己的持久令牌；
        // 之后换牌用的是申请到的持久令牌而不是票据，票据也不再发送。
        String ticket = "one-time-ticket";
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"" + ticket + "\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: SSO_TICKET", "  secrets-file: " + secrets,
                "  credential-file: " + directory.resolve("secure/credentials.enc"),
                "  key-file: " + directory.resolve("secure/credentials.key")));
        java.util.concurrent.atomic.AtomicReference<String> saltQuery = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> ticketForm = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> ssoForm = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> issueForm = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> issueAuthorization = new java.util.concurrent.atomic.AtomicReference<>();
        com.sun.net.httpserver.HttpServer gateway = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/xeai/sso/salt", exchange -> {
            saltQuery.set(exchange.getRequestURI().getRawQuery());
            respondJson(exchange, "{\"code\":0,\"data\":{\"ticket\":\"salt-ticket\",\"value\":\"salt-value\"}}");
        });
        gateway.createContext("/xeai/sso", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (parameterValue(body, "websso_token") != null) {
                ticketForm.set(body);
                respondJson(exchange, "{\"code\":0,\"data\":{\"access_token\":\"session-1\"}}");
                return;
            }
            ssoForm.set(body);
            respondJson(exchange, "{\"code\":0,\"data\":{\"access_token\":\"access-exchanged-on-issued-token\"}}");
        });
        gateway.createContext("/xeai/logged/persistent_token", exchange -> {
            issueForm.set(new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
            issueAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respondJson(exchange, "{\"code\":0,\"data\":{\"ticket\":\"issued-persistent\"}}");
        });
        gateway.start();
        try {
            DigitalWorker worker = DigitalWorkerMain.build(loaded, name -> null);
            try {
                io.taiyiflow.sdk.worker.auth.WorkerAuth auth = authOf(worker);
                auth.authenticate("http://127.0.0.1:" + gateway.getAddress().getPort());

                assertEquals(ticket, parameterValue(ticketForm.get(), "websso_token"));
                assertTrue(auth.deviceId().matches("[0-9a-f]{32}"));
                assertEquals(auth.deviceId(), parameterValue(issueForm.get(), "device_id"));
                assertEquals("Bearer session-1", issueAuthorization.get());
                assertEquals("session-1", auth.accessToken());

                assertTrue(auth.refreshAfterUnauthorized(auth.generation()));

                assertEquals("access-exchanged-on-issued-token", auth.accessToken());
                assertEquals("issued-persistent", parameterValue(saltQuery.get(), "persistent_token"));
                assertEquals("issued-persistent", parameterValue(ssoForm.get(), "persistent_token"));
                assertEquals(ticket, parameterValue(ticketForm.get(), "websso_token"),
                        "The ticket is sent once only");
            } finally {
                worker.stop();
            }
        } finally {
            gateway.stop(0);
        }
    }

    @Test
    void ssoTicketRequiresTheEncryptedCredentialFiles(@TempDir Path directory) throws Exception {
        Path secrets = writeSecrets(directory, "taiyiflow-worker.secrets.json",
                "{\"token\": \"one-time-ticket\"}");
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: SSO_TICKET", "  secrets-file: " + secrets));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("auth.credential-file and auth.key-file"));
    }

    @Test
    void ssoTicketRequiresATicket(@TempDir Path directory) throws Exception {
        WorkerConfig loaded = new WorkerConfigLoader().load(writeConfig(directory, "worker.yml",
                "  type: SSO_TICKET", "  token-secret: TEST_TICKET",
                "  credential-file: <dir>/secure/credentials.enc",
                "  key-file: <dir>/secure/credentials.key"));

        IllegalArgumentException error = buildFails(loaded);

        assertTrue(error.getMessage().contains("Secret is missing or blank: TEST_TICKET"));
    }

    /** Extracts a URL-encoded parameter from a raw query string or an application/x-www-form-urlencoded body. */
    private static String parameterValue(String raw, String name) {
        for (String pair : raw.split("&")) {
            if (pair.startsWith(name + "=")) {
                return java.net.URLDecoder.decode(pair.substring(name.length() + 1),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
