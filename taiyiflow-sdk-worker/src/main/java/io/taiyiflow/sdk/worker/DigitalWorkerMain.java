package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.worker.auth.CredentialStore;
import io.taiyiflow.sdk.worker.auth.EncryptedFileCredentialStore;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DigitalWorkerMain {
    private static final Logger log = LoggerFactory.getLogger(DigitalWorkerMain.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private DigitalWorkerMain() {
    }

    public static void main(String[] args) throws Exception {
        Path workerConfig = configPath(args);
        WorkerConfig config = new WorkerConfigLoader().load(workerConfig);
        installWorkspaceInstructions(workerConfig.getParent(), config.workspace());
        DigitalWorker worker = build(config, new EnvironmentSecretProvider());
        AtomicBoolean stopped = new AtomicBoolean();
        Runnable stop = () -> stopOnce(worker, stopped);
        Runtime.getRuntime().addShutdownHook(new Thread(stop, "taiyiflow-worker-shutdown"));
        try {
            worker.start();
            worker.await();
        } finally {
            stop.run();
        }
    }

    /** The workspace instructions shipped next to worker.yml replace the workspace root copy. */
    static void installWorkspaceInstructions(Path configDir, Path workspace) throws java.io.IOException {
        if (configDir == null) {
            return;
        }
        Path source = configDir.resolve(DigitalWorker.AGENTS_MD_FILENAME);
        if (!java.nio.file.Files.isRegularFile(source)) {
            return;
        }
        java.nio.file.Files.createDirectories(workspace);
        Path target = workspace.resolve(DigitalWorker.AGENTS_MD_FILENAME);
        Path temporary = workspace.resolve(".AGENTS.md." + java.util.UUID.randomUUID() + ".tmp");
        try {
            java.nio.file.Files.copy(source, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            java.nio.file.Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            java.nio.file.Files.deleteIfExists(temporary);
        }
    }

    static DigitalWorker build(WorkerConfig config, SecretProvider secrets) throws Exception {
        if (config.auth() == null || config.auth().type() == null) {
            throw new IllegalArgumentException("auth.type is required");
        }
        if (config.identity() == null) {
            throw new IllegalArgumentException("identity is required");
        }
        WorkerAuth auth = createAuth(config, secrets);
        WorkerConfig.Identity identity = config.identity();
        WorkerConfig.Execution execution = config.execution();
        WorkerConfig.Extensions extensions = config.extensions();
        Ability[] abilities = identity.abilities().stream().map(Ability::of).toArray(Ability[]::new);
        WorkerIdentityValidator identityValidator = instantiateRequired(
                extensions.identityValidator(), WorkerIdentityValidator.class, "extensions.identity-validator");
        if (identityValidator instanceof ConfiguredIdentityValidator configured) {
            // D7: the built-in validator checks against identity.worker-id from worker.yml.
            configured.configuredWorkerId(identity.workerId());
        }
        DigitalWorker.Builder builder = DigitalWorker.builder()
                .baseUrl(config.baseUrl())
                .serviceBaseUrl(config.serviceBaseUrl())
                .authBaseUrl(config.authBaseUrl())
                .loginPathPatterns(config.loginPathPatterns())
                .auth(auth)
                .displayName(identity.displayName())
                .role(identity.role())
                .abilities(abilities)
                .workspace(config.workspace())
                .stateDir(config.stateDir())
                .outboxLimits(new io.taiyiflow.sdk.core.report.ReportOutbox.Limits(
                        config.outbox().maxEntries(), config.outbox().maxEntryBytes(),
                        config.outbox().maxTotalBytes(), config.outbox().maxRetries()))
                .clientId(config.clientId())
                .deviceId(config.deviceId())
                .concurrency(execution.concurrency())
                .connectTimeout(execution.connectTimeout())
                .drainTimeout(execution.drainTimeout())
                .requestTimeout(execution.requestTimeout())
                .streamIdleTimeout(execution.streamIdleTimeout())
                .toolExecutionTimeout(execution.toolExecutionTimeout())
                .maxSessionConcurrency(execution.maxSessionConcurrency())
                .recoveryPolicy(config.recoveryPolicy())
                .permissionPolicy(config.permissionPolicy())
                .permissionSettings(config.permission().toSettings(
                        config.permissionPolicy(), config.tools().browser().permissionMode()))
                .approvalChannel(config.approval().channel())
                .identityValidator(identityValidator);
        if (identity.workerId() != null && !identity.workerId().isBlank()) {
            builder.identity(WorkerIdentity.of(identity.workerId(), identity.displayName()));
        }
        if (identity.principalId() != null && !identity.principalId().isBlank()) {
            builder.principalId(identity.principalId());
        }
        // N-3: device-name from worker.yml identity.device-name; defaults to host name when unset.
        if (identity.deviceName() != null && !identity.deviceName().isBlank()) {
            builder.deviceName(identity.deviceName());
        }
        if (extensions.workerRegistrar() != null && !extensions.workerRegistrar().isBlank()) {
            builder.workerRegistrar(instantiate(extensions.workerRegistrar(), WorkerRegistrar.class));
        }
        if (extensions.taskHandler() != null && !extensions.taskHandler().isBlank()) {
            builder.onTask(instantiate(extensions.taskHandler(), WorkerTaskHandler.class));
        }
        if (extensions.taskReporter() != null && !extensions.taskReporter().isBlank()) {
            builder.taskReporter(instantiate(extensions.taskReporter(), TaskReporter.class));
        }
        if (extensions.approvalHandler() != null && !extensions.approvalHandler().isBlank()) {
            builder.approvalHandler(instantiate(extensions.approvalHandler(), PermissionHook.class));
        }
        if (extensions.approvalAudit() != null && !extensions.approvalAudit().isBlank()) {
            builder.approvalAudit(instantiate(extensions.approvalAudit(), ApprovalAudit.class));
        }
        for (String hook : extensions.hooks()) {
            builder.onWorker(instantiate(hook, WorkerHook.class));
        }
        configureTools(builder, config, auth, secrets);
        configureRequestDefaults(builder, config.request());
        if (config.healthCheck() != null && config.healthCheck().port() > 0) {
            builder.healthCheck(config.healthCheck());
        }
        return builder.build();
    }

    private static void configureRequestDefaults(DigitalWorker.Builder builder, WorkerConfig.Request request) {
        io.taiyiflow.sdk.RequestDefaults.Builder defaults = io.taiyiflow.sdk.RequestDefaults.builder()
                .inputType(request.inputType())
                .outputType(request.outputType())
                .autoLoopEnabled(request.autoLoopEnabled())
                .imageGeneration(io.taiyiflow.sdk.RequestDefaults.ImageGeneration.valueOf(
                        request.imageGeneration().toUpperCase(java.util.Locale.ROOT)))
                .relationSessions(request.relationSessions());
        if (request.requestType() != null) defaults.requestType(request.requestType());
        if (request.model() != null) defaults.model(request.model());
        if (request.reasoning() != null) defaults.reasoning(request.reasoning());
        if (request.internetSearch() != null) defaults.internetSearch(request.internetSearch());
        if (!request.knowledgeScopes().isEmpty()) defaults.knowledgeScopes(JSON.valueToTree(request.knowledgeScopes()));
        if (!request.knowledgeDocs().isEmpty()) defaults.knowledgeDocs(JSON.valueToTree(request.knowledgeDocs()));
        if (request.autoLoopMaxRounds() != null) defaults.autoLoopMaxRounds(request.autoLoopMaxRounds());
        if (request.groupId() != null) defaults.groupId(request.groupId());
        if (request.agentAppId() != null) defaults.agentAppId(request.agentAppId());
        if (request.agentAppOwnerId() != null) defaults.agentAppOwnerId(request.agentAppOwnerId());
        if (request.clientContextDir() != null) defaults.clientContextDir(request.clientContextDir());
        if (request.longTermMemoryEnabled() != null) defaults.longTermMemoryEnabled(request.longTermMemoryEnabled());
        if (request.crossSessionMemoryEnabled() != null) {
            defaults.crossSessionMemoryEnabled(request.crossSessionMemoryEnabled());
        }
        if (request.clientType() != null && !request.clientType().isBlank()) {
            builder.clientType(request.clientType());
        }
        if (request.defaultFlowId() != null && !request.defaultFlowId().isBlank()) {
            builder.defaultFlowId(request.defaultFlowId());
        }
        builder.fallbackSessionConcurrency(request.fallbackSessionConcurrency())
                .requestDefaults(defaults.build())
                .instructionDirectories(request.instructionDirectories());
    }

    private static void configureTools(DigitalWorker.Builder builder, WorkerConfig config, WorkerAuth auth,
                                       SecretProvider secrets) {
        WorkerConfig.Tools tools = config.tools();
        if (tools.builtinTools()) builder.enableBuiltinTools(tools.allowedShellCommands());
        // S-7 (D1): opt-in platform schedule tools; the worker stamps its trusted
        // collaboration route at registration (never the platform desktop default).
        if (tools.schedule().enabled()) builder.enableScheduleTools();
        // AT-A (AT-D6): opt-in request_user_action; execution-time support_suspend gate.
        if (tools.requestUserAction().enabled()) builder.enableRequestUserAction();
        if (tools.shell().commandTimeout() != null) builder.shellCommandTimeout(tools.shell().commandTimeout());
        if (tools.subtask().timeout() != null) builder.subtaskTimeout(tools.subtask().timeout());
        if (tools.subtask().maxParallelism() != null) builder.subtaskMaxParallelism(tools.subtask().maxParallelism());
        if (tools.subtask().maxTasks() != null) builder.subtaskMaxTasks(tools.subtask().maxTasks());
        if (tools.media()) builder.enableMediaUnderstanding();
        configureBrowser(builder, tools.browser(), secrets);
        if (config.mcp().enabled()) builder.platformMcp(config.mcp().requestTimeout());
        WorkerConfig.Skills skills = tools.skills();
        if (!skills.enabled()) return;
        if (skills.syncMode() != null && !"DISABLED".equalsIgnoreCase(skills.syncMode())) {
            throw new IllegalArgumentException("Only skills.sync-mode=DISABLED is supported by the runtime");
        }
        Path workspaceSkills = skills.workspaceDir() == null
                ? config.workspace().resolve(".snz1dp/skills") : skills.workspaceDir();
        var rest = new io.taiyiflow.sdk.transport.rest.RestClient(config.baseUrl(), auth::accessToken,
                config.execution().requestTimeout(), auth.principalCredentialHeaders());
        var registry = io.taiyiflow.sdk.core.skill.SkillRegistry.builder()
                .directory(workspaceSkills, io.taiyiflow.sdk.core.skill.SkillSource.WORKSPACE)
                .directory(skills.userDir(), io.taiyiflow.sdk.core.skill.SkillSource.USER)
                .directory(skills.compatDir(), io.taiyiflow.sdk.core.skill.SkillSource.COMPAT)
                .bundled(DigitalWorkerMain.class.getClassLoader(), skills.bundledResources());
        var skillClient = new io.taiyiflow.sdk.transport.rest.SkillClient(rest);
        if (skills.platformEnabled()) registry.platform(skillClient);
        var supplier = new io.taiyiflow.sdk.core.skill.SkillSupplier(registry.build(),
                new io.taiyiflow.sdk.core.skill.SkillSupplyPolicy(true, skills.platformEnabled(),
                        skills.toleratePlatformFailure()));
        builder.skillSupplier(supplier, skills.defaultNames())
                .skillManager(new io.taiyiflow.sdk.plugins.skill.SkillManager(
                        workspaceSkills, skills.userDir(), skillClient));
    }

    private static void configureBrowser(DigitalWorker.Builder builder, WorkerConfig.Browser config,
                                         SecretProvider secrets) {
        if (config.mode() == null || "DISABLED".equalsIgnoreCase(config.mode())) return;
        var settings = io.taiyiflow.sdk.browser.BrowserSettings.builder();
        if (config.mode() != null) settings.mode(io.taiyiflow.sdk.browser.BrowserSettings.Mode.valueOf(config.mode()));
        if (config.executablePath() != null) settings.executablePath(config.executablePath());
        if (config.launchArguments() != null) settings.launchArguments(config.launchArguments());
        if (config.actionTimeout() != null) settings.actionTimeout(config.actionTimeout());
        if (config.maxPagesPerSession() != null) settings.maxPagesPerSession(config.maxPagesPerSession());
        if (config.maxReadTextCharacters() != null) settings.maxReadTextCharacters(config.maxReadTextCharacters());
        if (config.maxConsoleMessages() != null) settings.maxConsoleMessages(config.maxConsoleMessages());
        if (config.maxScreenshotBytes() != null) settings.maxScreenshotBytes(config.maxScreenshotBytes());
        if (config.executeJsEnabled() != null) settings.executeJsEnabled(config.executeJsEnabled());
        if (config.allowedHosts() != null) settings.allowedHosts(config.allowedHosts());
        if (config.allowedCidrs() != null) settings.allowedCidrs(config.allowedCidrs());
        if (config.remoteEndpointSecret() != null) settings.remoteEndpointSecret(config.remoteEndpointSecret(), secrets::get);
        if (config.remoteAuthorizationSecret() != null) {
            settings.remoteHeaderSecret("Authorization", config.remoteAuthorizationSecret(), secrets::get);
        }
        // AT-B (AT-D7): read-only login-gate probe settings; defaults live in BrowserSettings.
        if (config.loginGateDetection() != null) settings.loginGateDetection(config.loginGateDetection());
        if (config.loginPathPatterns() != null) settings.loginPathPatterns(config.loginPathPatterns());
        if (config.ssoLoginUrl() != null) settings.ssoLoginUrl(config.ssoLoginUrl());
        var browserSettings = settings.build();
        builder.agentCustomizer(agent -> io.taiyiflow.sdk.browser.BrowserToolProvider.register(
                agent.getPluginManager(), agent.getRestClient(), browserSettings));
    }

    private static WorkerAuth createAuth(WorkerConfig config, SecretProvider secrets) throws Exception {
        WorkerConfig.Auth auth = config.auth();
        Path secretsFile = auth.secretsFile() == null || auth.secretsFile().toString().isBlank()
                ? null : auth.secretsFile();
        String secretName = auth.tokenSecret();
        String principalSecretName = auth.principalCredentialSecret();
        String privateKeySecretName = auth.privateKeySecret();
        if (secretsFile != null && (!isBlank(secretName) || !isBlank(principalSecretName)
                || !isBlank(privateKeySecretName))) {
            // D8: the secrets file supplies every credential; the *-secret indirections are
            // mutually exclusive with it. Field names and path only — never file contents.
            throw new IllegalArgumentException("auth.secrets-file cannot be combined with auth.token-secret,"
                    + " auth.principal-credential-secret or auth.private-key-secret: " + secretsFile);
        }
        JsonNode fileSecrets = secretsFile == null ? null : readSecretsFile(secretsFile);
        String token;
        String privateKey;
        if (fileSecrets != null) {
            token = requiredFileSecret(fileSecrets, "token", secretsFile);
            JsonNode value = fileSecrets.get("private-key");
            if (value != null && !value.isNull() && !value.isTextual()) {
                throw new IllegalArgumentException(
                        "auth.secrets-file has an invalid \"private-key\" key: " + secretsFile);
            }
            privateKey = value == null || value.isNull() ? null : value.asText();
        } else {
            token = secretName == null || secretName.isBlank() ? null : secrets.get(secretName);
            privateKey = privateKeySecretName == null || privateKeySecretName.isBlank()
                    ? null : secrets.get(privateKeySecretName);
        }
        WorkerAuth resolved = switch (auth.type()) {
            case API_KEY -> WorkerAuth.apiKey(requireSecret(token, secretName));
            case JWT -> WorkerAuth.jwt(requireSecret(token, secretName));
            case RS256_PRIVATE_KEY -> WorkerAuth.rs256PrivateKey(requireSecret(token, secretName),
                    requireSecret(privateKey, fileSecrets != null
                            ? "'private-key' key of auth.secrets-file" : privateKeySecretName));
            case PERSISTENT_TOKEN, SSO_TICKET -> {
                if (auth.credentialFile() == null || auth.keyFile() == null) {
                    throw new IllegalArgumentException("auth.credential-file and auth.key-file are required"
                            + " for persistent tokens and SSO tickets");
                }
                String deviceId = auth.deviceId() == null ? config.deviceId() : auth.deviceId();
                CredentialStore store = new EncryptedFileCredentialStore(
                        auth.credentialFile(), auth.keyFile(), config.workspace());
                yield auth.type() == WorkerConfig.AuthType.SSO_TICKET
                        ? WorkerAuth.ssoTicket(requireSecret(token, secretName), store, deviceId)
                        : WorkerAuth.persistentToken(token, deviceId, store);
            }
        };
        // PN-B (D1=A): optional tyac- principal credential overlay, secret-indirection only.
        // D8: alternatively read from the secrets file; withPrincipalCredential keeps the tyac- prefix check.
        String principalCredential;
        if (fileSecrets != null) {
            JsonNode value = fileSecrets.get("principal-credential");
            principalCredential = value == null || value.isNull() ? null : value.asText();
        } else {
            principalCredential = principalSecretName == null || principalSecretName.isBlank()
                    ? null : requireSecret(secrets.get(principalSecretName), principalSecretName);
        }
        if (principalCredential != null) {
            resolved = resolved.withPrincipalCredential(principalCredential);
        }
        return resolved;
    }

    private static JsonNode readSecretsFile(Path path) {
        JsonNode root;
        try {
            root = JSON.readTree(path.toFile());
        } catch (java.io.IOException exception) {
            // Sanitized: no cause chain — Jackson's parse message embeds a source snippet, i.e.
            // credential material. Report the path only.
            throw new IllegalArgumentException("Unable to read auth.secrets-file as JSON: " + path);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("auth.secrets-file must contain a JSON object: " + path);
        }
        return root;
    }

    private static String requiredFileSecret(JsonNode secrets, String key, Path path) {
        JsonNode value = secrets.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "auth.secrets-file is missing required key \"" + key + "\": " + path);
        }
        return value.asText();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String requireSecret(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Secret is missing or blank: " + name);
        }
        return value;
    }

    private static <T> T instantiateRequired(String className, Class<T> type, String setting) {
        if (className == null || className.isBlank()) {
            throw new IllegalArgumentException(setting + " is required");
        }
        return instantiate(className, type);
    }

    private static <T> T instantiate(String className, Class<T> type) {
        try {
            return type.cast(Class.forName(className).getConstructor().newInstance());
        } catch (ReflectiveOperationException | ClassCastException exception) {
            throw new IllegalArgumentException("Unable to load " + type.getSimpleName() + ": " + className, exception);
        }
    }

    // Absolute so that a bare relative name still has a parent: the working directory.
    static Path configPath(String[] args) {
        if (args.length == 2 && "--config".equals(args[0])) {
            return Path.of(args[1]).toAbsolutePath();
        }
        if (args.length == 1 && !args[0].isBlank()) {
            return Path.of(args[0]).toAbsolutePath();
        }
        if (args.length != 0) {
            throw new IllegalArgumentException("Usage: DigitalWorkerMain [--config <worker.yml>]");
        }
        String configured = System.getProperty("taiyiflow.worker.config");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("TAIYIFLOW_WORKER_CONFIG");
        }
        return Path.of(configured == null || configured.isBlank() ? "worker.yml" : configured).toAbsolutePath();
    }

    private static void stopOnce(DigitalWorker worker, AtomicBoolean stopped) {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        try {
            worker.stop();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.warn("Digital worker shutdown was interrupted");
        } catch (Exception exception) {
            log.warn("Digital worker shutdown failed", exception);
        }
    }
}
