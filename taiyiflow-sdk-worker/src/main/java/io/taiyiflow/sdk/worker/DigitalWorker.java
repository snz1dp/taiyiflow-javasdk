package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.core.dispatch.ToolRuntime;
import io.taiyiflow.sdk.core.report.FileReportOutbox;
import io.taiyiflow.sdk.core.report.InMemoryReportOutbox;
import io.taiyiflow.sdk.core.report.ReportAlert;
import io.taiyiflow.sdk.core.report.ReportOutbox;
import io.taiyiflow.sdk.core.subtask.LocalSubtaskExecutor;
import io.taiyiflow.sdk.core.subtask.SubtaskOrchestrator;
import io.taiyiflow.sdk.core.subtask.SubtaskTask;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.plugins.BuiltinPlugins;
import io.taiyiflow.sdk.plugins.shell.ShellPlugin;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.ConfigClient;
import io.taiyiflow.sdk.transport.rest.FileClient;
import io.taiyiflow.sdk.transport.rest.MemoryClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import io.taiyiflow.sdk.transport.rest.ServiceConfig;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class DigitalWorker {
    private static final Logger log = LoggerFactory.getLogger(DigitalWorker.class);

    /**
     * Sentinel for {@link Builder#defaultFlowId(String)}: resolve the server default flow
     * ({@code /config default_flow_id}) at start() and use it as the fallback for dispatches
     * whose payload carries no flow_id. Same source as {@code TaiyiAgent.Builder.useServerDefaultFlow}.
     */
    public static final String USE_SERVER_DEFAULT_FLOW = "SERVER_DEFAULT";

    private final String baseUrl;
    private final String serviceBaseUrl;
    private final String authBaseUrl;
    private final WorkerAuth auth;
    private volatile WorkerIdentity identity;
    private final WorkerRegistrar workerRegistrar;
    private final String displayName;
    private final WorkerRole role;
    private final Set<Ability> abilities;
    private final ToolRuntime toolRuntime;
    private final Path workspace;
    private final boolean builtinToolsEnabled;
    // S-7 (D1): schedule tools are opt-in, same conservative posture as the collaboration
    // plugin itself. When enabled, every flow agent gets ScheduleTools stamped with the
    // worker's trusted collaboration route (S-4) — never the platform desktop default.
    private final boolean scheduleToolsEnabled;
    // AT-A (AT-D6): opt-in request_user_action; default off, any worker role may enable it.
    private final boolean requestUserActionEnabled;
    private final List<String> allowedShellCommands;
    private final io.taiyiflow.sdk.core.skill.SkillSupplier skillSupplier;
    private final io.taiyiflow.sdk.plugins.skill.SkillManager skillManager;
    private final List<String> defaultSkillNames;
    private final io.taiyiflow.sdk.RequestDefaults requestDefaults;
    private final List<Path> instructionDirectories;
    private final boolean mediaEnabled;
    // D6: task output file delivery (always on); D9: platform via-client MCP auto-assembly.
    private final FileDelivery fileDelivery;
    private final Map<String, FileClient> fileClients = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, PlatformMcpConnector> platformMcps = new java.util.concurrent.ConcurrentHashMap<>();
    private final PlatformMcpSettings platformMcp;
    private final Consumer<TaiyiAgent> agentCustomizer;
    private final RecoveryPolicy recoveryPolicy;
    private final PermissionPolicy permissionPolicy;
    private final ApprovalChannel approvalChannel;
    private final PermissionHook approvalHook;
    private final List<WorkerHook> workerHooks;
    private final WorkerTaskHandler taskHandler;
    private final AgentSessionTaskHandler agentSessionTaskHandler;
    private final TaskExecutor taskExecutor;
    private final TaskResultReconciler taskResultReconciler;
    // PN-D: source-side todo dispatch registry (memory-only, constraint 10); feeds reconciler tier b.
    private final TodoDispatchRegistry todoDispatchRegistry = new TodoDispatchRegistry();
    private final RestClient restClient;
    private final WorkerIdentityValidator identityValidator;
    private final String configuredClientId;
    private final String configuredDeviceId;
    // N-3: handshake device-name self-report (host name). Configured via worker.yml
    // identity.device-name or Builder.deviceName(); defaults to the host name when unset.
    private final String configuredDeviceName;
    private final Duration connectTimeout;
    private final Duration drainTimeout;
    private final Duration requestTimeout;
    private final Duration streamIdleTimeout;
    private final Duration toolExecutionTimeout;
    private final int subtaskMaxTasks;
    private final int subtaskMaxParallelism;
    private final Duration subtaskTimeout;
    private final String clientType;
    // PN-B: collaboration handshake self-report override (distinct from first-frame clientType).
    private final String collaborationClientType;
    // PN-B: explicit session-ownership principal (worker.yml identity.principal-id); overrides
    // the form-based default. null = lazy per-form default (see sessionPrincipalId()).
    private final String configuredPrincipalId;
    private final Duration shellCommandTimeout;
    private final Integer maxSessionConcurrency;
    private final int fallbackSessionConcurrency;
    // Default-flow fallback (explicit flow id or USE_SERVER_DEFAULT_FLOW); null = fail fast.
    private final String defaultFlowId;
    // Local liveness endpoint for container probes (worker.yml health-check:); null = disabled.
    private final WorkerConfig.HealthCheck healthCheck;
    private final WorkerRuntime runtime;
    private final AtomicBoolean stopped = new AtomicBoolean();

    private volatile CollaborationPlugin collaboration;
    // Generation observed when the collaboration handshake last read the token (OBS-401 refresh).
    private volatile long collaborationAuthGeneration;
    private volatile SubtaskOrchestrator subtaskOrchestrator;
    private volatile CountDownLatch readyLatch;
    // OBS-XD-2: sanitized collaboration connection-error summary observed during start();
    // attached to the readyLatch timeout message so operators see credential semantics
    // without digging into logs. Reset on every start() attempt.
    private volatile String startupConnectionError;
    private volatile String instanceId;
    private volatile String clientId;
    private volatile String deviceId;
    // Null when the Builder supplies its own TaskReporter; otherwise the default reporter, which
    // needs the terminal identity resolved in start() for the REST feedback route.
    private volatile PlatformTaskReporter platformReporter;
    // N-3: resolved device-name (configured or host name default), set in start().
    private volatile String deviceName;
    // Local liveness server started after connection.ready; null when health-check is disabled.
    private volatile WorkerHealthServer healthServer;
    private boolean started;

    private DigitalWorker(Builder builder) {
        this.baseUrl = builder.baseUrl;
        this.serviceBaseUrl = builder.serviceBaseUrl;
        this.authBaseUrl = builder.authBaseUrl;
        this.auth = builder.auth;
        this.identity = builder.identity;
        this.workerRegistrar = builder.workerRegistrar;
        this.displayName = builder.displayName;
        this.role = builder.role;
        this.abilities = Set.copyOf(builder.abilities);
        this.toolRuntime = new ToolRuntime(ToolRuntime.Config.builder()
                .globalConcurrency(builder.concurrency)
                .perSessionConcurrency(builder.concurrency)
                .build(), createReportOutbox(builder), this::onReportAlert);
        this.workspace = builder.workspace;
        this.builtinToolsEnabled = builder.builtinToolsEnabled;
        this.scheduleToolsEnabled = builder.scheduleToolsEnabled;
        this.requestUserActionEnabled = builder.requestUserActionEnabled;
        this.allowedShellCommands = List.copyOf(builder.allowedShellCommands);
        this.skillSupplier = builder.skillSupplier;
        this.skillManager = builder.skillManager;
        this.defaultSkillNames = List.copyOf(builder.defaultSkillNames);
        this.requestDefaults = builder.requestDefaults;
        this.instructionDirectories = List.copyOf(builder.instructionDirectories);
        this.mediaEnabled = builder.mediaEnabled;
        this.platformMcp = builder.platformMcp;
        this.agentCustomizer = builder.agentCustomizer;
        this.fileDelivery = builder.fileDelivery == null
                ? new FileDelivery((flowId, sessionId, file) -> {
                    FileClient files = fileClients.get(flowId);
                    if (files == null) {
                        throw new IllegalStateException("No agent for flow " + flowId);
                    }
                    return files.upload(flowId, sessionId, file).filePath();
                })
                : builder.fileDelivery;
        this.recoveryPolicy = builder.recoveryPolicy;
        this.permissionPolicy = builder.permissionPolicy;
        this.approvalChannel = builder.approvalChannel;
        io.taiyiflow.sdk.core.security.PermissionGate baseGate =
                new io.taiyiflow.sdk.core.security.PermissionGate(
                        builder.permissionSettings != null ? builder.permissionSettings
                                : io.taiyiflow.sdk.core.security.PermissionSettings.builder()
                                        .policy(builder.permissionPolicy).build());
        this.workerHooks = List.copyOf(builder.workerHooks);
        this.agentSessionTaskHandler = new AgentSessionTaskHandler(this::newAgent);
        this.agentSessionTaskHandler.sessionOwnerStore(new SessionOwnerStore(builder.stateDir));
        this.agentSessionTaskHandler.platformTools(flowId -> fileDelivery, platformMcps::get);
        if (builder.subtaskMcpResolver != null) {
            this.agentSessionTaskHandler.subtaskMcpResolver(builder.subtaskMcpResolver);
        }
        // S-9: wire the schedule command-mode executor only when builtin shell tools and a
        // workspace are configured. The executor runs each command through a dedicated ShellPlugin
        // instance (sandbox + command whitelist + dangerous-command guard, decision D3); without
        // it a command-mode task fails explicitly via the handler's default rejecting executor.
        ScheduleCommandExecutor commandExecutor = newScheduleCommandExecutor();
        if (commandExecutor != null) {
            this.agentSessionTaskHandler.scheduleCommandExecutor(commandExecutor);
        }
        // Default-flow fallback for dispatches missing payload flow_id. null keeps the
        // fail-fast behavior; USE_SERVER_DEFAULT_FLOW resolves /config default_flow_id at
        // start() (where ServiceConfig is already fetched). Explicit payload flows always win.
        this.defaultFlowId = builder.defaultFlowId;
        if (builder.defaultFlowId != null && !USE_SERVER_DEFAULT_FLOW.equals(builder.defaultFlowId)) {
            this.agentSessionTaskHandler.defaultFlowId(builder.defaultFlowId);
            // PN-C: an explicit default-flow binding is also the worker's bound flow for
            // the todo cross-flow guard. SERVER_DEFAULT stays unbound until /config resolves.
            this.agentSessionTaskHandler.boundFlowId(builder.defaultFlowId);
        }
        this.taskHandler = builder.taskHandler != null ? builder.taskHandler : (task, progress) -> {
            if (isAgentSessionTask(task)) {
                return agentSessionTaskHandler.execute(task, progress);
            }
            throw new IllegalStateException("No worker task handler is configured for " + task.taskKind);
        };
        // PN-B (D5): tyac- principal credential travels in an independent header alongside the
        // gateway Bearer credential; injected at every worker-owned REST construction point.
        Map<String, String> principalHeaders = auth.principalCredentialHeaders();
        this.restClient = new WorkerRestClient(baseUrl, auth, builder.requestTimeout, principalHeaders,
                builder.loginPathPatterns);
        // 信任助手模式：没有审批 handler 时，需要确认的调用挂起交给桌面端审批面板
        this.approvalHook = new WorkerApprovalHook(
                baseGate, approvalChannel, builder.approvalHandler, builder.approvalAudit,
                new DesktopApprovalForwarder(
                        () -> new ConfigClient(restClient).getServiceConfig().supportSuspend(),
                        (runId, callId) -> new io.taiyiflow.sdk.transport.rest.SuspendedToolCallClient(restClient)
                                .get(runId, callId).status()));
        TaskReporter reporter = builder.taskReporter != null ? builder.taskReporter
                : new PlatformTaskReporter(auth,
                new RestClient(baseUrl, auth::accessToken, builder.requestTimeout, principalHeaders,
                        builder.loginPathPatterns));
        if (reporter instanceof PlatformTaskReporter platformReporter) {
            this.platformReporter = platformReporter;
            // D-AI4-CANCEL：取消终态确认优先走 REST feedback（platformReporter 在 start() 解析
            // clientId/deviceId 后接线），接口不可用时回落协同 WS task.status（REST PATCH 拒绝 cancelled）。
            platformReporter.cancelledStatusSender((taskId, cancelRequestId, expectedVersion) -> {
                CollaborationPlugin plugin = this.collaboration;
                if (plugin == null) {
                    throw new IllegalStateException("Collaboration plugin not started; cancelled confirmation pending");
                }
                com.fasterxml.jackson.databind.node.ObjectNode payload =
                        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
                if (cancelRequestId != null) {
                    payload.put("cancel_request_id", cancelRequestId);
                }
                plugin.sendTaskStatus(taskId, "cancelled", expectedVersion, payload);
            });
            // S-7 双凭证验收：schedule 任务经协同 WS（tyac- 接入）执行后，回报走 WS task.* 事件
            // （后端 _record_schedule_feedback），而非 tyac- 白名单外的 REST report 接口。
            // SC-D6: cancelled 终态透传 cancel_request_id（后端白名单消费，非法值静默忽略）。
            platformReporter.scheduleStatusSender((scheduleId, runRecordId, status, result, error, durationMs,
                                                   cancelRequestId) -> {
                CollaborationPlugin plugin = this.collaboration;
                if (plugin == null) {
                    throw new IllegalStateException(
                            "Collaboration plugin not started; schedule report pending WS connection");
                }
                switch (status) {
                    case "running" -> plugin.sendScheduleStatus(scheduleId, runRecordId, "running");
                    case "success" -> plugin.sendScheduleResult(scheduleId, runRecordId, result);
                    case "failed" -> plugin.sendScheduleError(scheduleId, runRecordId, error);
                    case "timeout" -> plugin.sendScheduleStatus(scheduleId, runRecordId, "timeout", durationMs);
                    case "cancelled" -> plugin.sendScheduleStatus(scheduleId, runRecordId, "cancelled", null,
                            cancelRequestId);
                    default -> throw new IllegalArgumentException("Unsupported schedule report status " + status);
                }
            });
        }
        this.taskExecutor = new TaskExecutor(taskHandler, reporter);
        // PN-A (D2=B): task_result notifications drive a strictly read-only terminal
        // reconciliation; mismatches surface as onError("task-result-reconcile", …) only.
        this.taskResultReconciler = new TaskResultReconciler(
                new io.taiyiflow.sdk.transport.rest.CollaborationTaskClient(restClient)::get,
                taskExecutor::stateOfTaskId,
                (taskId, platformStatus, localState) -> notifyHooks(hook -> hook.onError(
                        "task-result-reconcile", new IllegalStateException(
                                "Platform terminal status " + platformStatus + " differs from local "
                                        + localState + " for task " + taskId + " (read-only, no action)"))),
                todoDispatchRegistry);
        this.agentSessionTaskHandler.onControl(taskExecutor::registerControl, taskExecutor::unregisterControl);
        // Caller-identity attribution: forward a todo's dispatching principal as
        // actor_principal_id only after a read-only same-owner probe against platform task
        // records (GET /agents/client/collaborations*, on the tyac- REST whitelist). The
        // platform resolves ownership, the SDK never guesses it from ids. Any failure or
        // missing proof answers "unknown" (null): no injection, no execution blocking.
        this.agentSessionTaskHandler.sessionPrincipalIdSupplier(this::sessionPrincipalId);
        io.taiyiflow.sdk.transport.rest.CollaborationTaskClient ownershipClient =
                new io.taiyiflow.sdk.transport.rest.CollaborationTaskClient(restClient);
        this.agentSessionTaskHandler.sameOwnerProbe(task -> {
            try {
                // Read THIS task's platform record (GET /agents/client/collaborations/{id},
                // on the tyac- REST whitelist). The record's owner_user_id is the worker
                // account (backend create_task: owner = target principal's owner), and its
                // source_principal_* must match the dispatch payload — a mismatch means the
                // payload cannot be trusted for attribution.
                com.fasterxml.jackson.databind.JsonNode record = ownershipClient.get(task.taskId);
                String owner = record.path("owner_user_id").asText(null);
                if (owner == null || owner.isBlank()
                        || !task.sourcePrincipalId.equals(record.path("source_principal_id").asText(null))
                        || !"agent".equals(record.path("source_principal_type").asText(""))) {
                    return null;
                }
                // Same-owner proof: the source principal appears as the EXECUTOR principal
                // (principal_id) of a task owned by the same account. Executor ownership is
                // assigned by the platform, never self-reported, so this proves the source
                // principal belongs to the worker account. No proof → unknown (null): the
                // cross-owner agentbot form stays unforwarded (backend confirmation pending).
                com.fasterxml.jackson.databind.JsonNode tasks = ownershipClient.list(Map.of("limit", 100));
                for (com.fasterxml.jackson.databind.JsonNode other : tasks.path("data")) {
                    if (task.sourcePrincipalId.equals(other.path("principal_id").asText(null))
                            && owner.equals(other.path("owner_user_id").asText(null))) {
                        return Boolean.TRUE;
                    }
                }
                return null;
            } catch (Exception exception) {
                log.debug("Same-owner probe failed for task {}; actor_principal_id not forwarded",
                        task.taskId, exception);
                return null;
            }
        });
        this.agentSessionTaskHandler.onTaskWaiting((taskId, waitingCallIds) ->
                notifyHooks(hook -> hook.onTaskWaiting(taskId, waitingCallIds)));
        // TS-7c: adopted tasks report their terminal outcome through the same TaskExecutor
        // path (idempotent, never re-executes) and surface onTaskFinish to observers.
        this.agentSessionTaskHandler.onAdoptedTaskOutcome(
                (task, result) -> {
                    taskExecutor.completeAdopted(task, result, null);
                    TaskExecutionState state = taskExecutor.stateOf(task);
                    notifyHooks(hook -> hook.onTaskFinish(task, state));
                },
                (task, error) -> {
                    taskExecutor.completeAdopted(task, null, error);
                    TaskExecutionState state = taskExecutor.stateOf(task);
                    notifyHooks(hook -> hook.onTaskFinish(task, state));
                });
        this.identityValidator = builder.identityValidator;
        this.configuredClientId = builder.clientId;
        this.configuredDeviceId = builder.deviceId;
        this.configuredDeviceName = builder.deviceName;
        this.connectTimeout = builder.connectTimeout;
        this.drainTimeout = builder.drainTimeout;
        this.requestTimeout = builder.requestTimeout;
        this.streamIdleTimeout = builder.streamIdleTimeout;
        this.toolExecutionTimeout = builder.toolExecutionTimeout;
        this.subtaskMaxTasks = builder.subtaskMaxTasks;
        this.subtaskMaxParallelism = builder.subtaskMaxParallelism;
        this.subtaskTimeout = builder.subtaskTimeout;
        this.clientType = builder.clientType;
        this.collaborationClientType = builder.collaborationClientType;
        this.configuredPrincipalId = builder.configuredPrincipalId;
        this.shellCommandTimeout = builder.shellCommandTimeout;
        this.maxSessionConcurrency = builder.maxSessionConcurrency;
        this.fallbackSessionConcurrency = builder.fallbackSessionConcurrency;
        this.healthCheck = builder.healthCheck;
        this.runtime = new WorkerRuntime(builder.concurrency);
    }

    public static Builder builder() {
        return new Builder();
    }

    public synchronized void start() throws Exception {
        if (stopped.get()) {
            throw new IllegalStateException("Digital worker has been stopped");
        }
        if (started) {
            throw new IllegalStateException("Digital worker can only be started once");
        }
        started = true;
        try {
            // PN-B (D4): reject human-account assistant/agentbot self-reports before any
            // authentication or connection attempt — the backend would refuse with
            // credential_required; fail fast locally instead.
            resolveCollaborationClientType();
            // D-AUTH-BASE (decision A): the persistentToken SSO exchange calls the routes under
            // the xeai service (/xeai), not under the business channel. An explicit
            // auth-base-url is the xeai service's own URL (ending with /xeai), whichever
            // parent path it is mounted under; unset means <origin of baseUrl>/xeai.
            auth.authenticate(baseUrl, authBaseUrl);
            if (identity == null) {
                WorkerRegistrationResult registration = workerRegistrar.register(
                        new WorkerRegistrationRequest(displayName, role, abilities));
                if (registration == null) {
                    throw new IllegalStateException("WorkerRegistrar returned no registration result");
                }
                identity = registration.identity();
            }
            identityValidator.validate(identity, role, abilities);
            instanceId = role == WorkerRole.PRIMARY_CLI ? InstanceIdStore.loadOrCreate(workspace) : null;
            clientId = configuredClientId != null ? configuredClientId : UUID.randomUUID().toString();
            deviceId = configuredDeviceId != null ? configuredDeviceId : auth.deviceId();
            if (platformReporter != null) {
                platformReporter.cancelledFeedbackIdentity(clientId, deviceId);
            }
            // N-3: device-name defaults to the host name; backend truncates to 64 chars.
            deviceName = configuredDeviceName != null ? configuredDeviceName : defaultDeviceName();
            ServiceConfig serviceConfig = null;
            try {
                serviceConfig = new ConfigClient(restClient).getServiceConfig();
            } catch (Exception e) {
                log.warn("Failed to load /config quotas; keeping local subtask limits: {}", e.getMessage());
            }
            resolveServerDefaultFlow(serviceConfig);
            subtaskOrchestrator = createSubtaskOrchestrator(serviceConfig);
            if (serviceConfig != null && serviceConfig.licenseExpired()) {
                // Pre-warning only: /config.license is display-grade and the endpoint is license-exempt,
                // so startup is not blocked. Run/chat entries still enforce expiry with HTTP 403 / WS 4003.
                notifyHooks(hook -> hook.onError("license",
                        new io.taiyiflow.sdk.transport.envelope.LicenseExpiredException(
                                io.taiyiflow.sdk.transport.envelope.LicenseExpiredException.ERROR_CODE,
                                "平台授权已到期或尚未生效（/config.license.expired），对话与任务执行将被拒绝，请联系厂商核对授权")));
            }
            readyLatch = new CountDownLatch(1);
            startupConnectionError = null;
            collaboration = new CollaborationPlugin(
                    baseUrl, () -> {
                        collaborationAuthGeneration = auth.generation();
                        return auth.accessToken();
                    },
                    role.protocolName(), clientId, deviceId, instanceId,
                    auth.principalCredentialHeaders())
                    .clientType(resolveCollaborationClientType())
                    .deviceName(deviceName)
                    .restPoster(restClient::post)
                    .unauthorizedRefresher(() -> auth.refreshAfterUnauthorized(collaborationAuthGeneration))
                    .onTaskDispatch(this::dispatch)
                    .onTaskSnapshot(snapshot -> {
                        taskExecutor.reconcile(snapshot);
                        // TS-D item 3: a platform-RUNNING agent-session task may be frozen with
                        // waiting suspensions from before a restart. Probe read-only and adopt
                        // a passive WAITING session; never replay declarations or backfills.
                        String status = snapshot.path("status").asText("");
                        if ("running".equals(status)) {
                            CollaborationPlugin.TaskDispatch task =
                                    CollaborationPlugin.taskFromPayload(snapshot, "task");
                            if (isAgentSessionTask(task)) {
                                Thread.ofVirtual().name("waiting-task-reconcile")
                                        .start(() -> agentSessionTaskHandler.adoptWaitingTask(task));
                            }
                        }
                    })
                    .onTaskCancel(this::cancel)
                    .onScheduleCancel(this::scheduleCancel)
                    .onResumeRequested(request -> Thread.ofVirtual().name("agent-loop-resume")
                            .start(() -> resumeAgentLoop(request)))
                    .onConnectionReady(payload -> {
                        flushReports();
                        agentSessionTaskHandler.recoverDisconnectedSessions();
                        runtime.online();
                        readyLatch.countDown();
                        // PN-A: restart re-delivery — pull recent notifications so deliveries
                        // missed while offline reach onNotification/task_result reconciliation.
                        // The plugin dedups by delivery_id; failures only warn (best effort).
                        try {
                            collaboration.fetchRecentNotifications(50, null);
                        } catch (RuntimeException exception) {
                            log.warn("Failed to request recent notifications after ready: {}",
                                    exception.getMessage());
                        }
                    })
                    .onNotification(this::onNotification)
                    .onKicked(this::onKicked)
                    // OBS-XD-2: record the sanitized connection-error summary so the
                    // readyLatch timeout message can carry credential semantics.
                    .onConnectionError(summary -> startupConnectionError = summary);
            collaboration.start();
            if (!readyLatch.await(connectTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                String connectionError = startupConnectionError;
                if (connectionError != null) {
                    throw new IllegalStateException(
                            "Collaboration connection was not ready before timeout"
                                    + " (last connection error: " + connectionError
                                    + "; check worker credentials)");
                }
                throw new IllegalStateException("Collaboration connection was not ready before timeout");
            }
            notifyHooks(hook -> hook.onReady(this));
            // Local liveness endpoint: start after connection.ready so the probe only
            // returns 200 when the worker is actually accepting tasks. Port 0 disables it.
            if (healthCheck != null && healthCheck.port() > 0) {
                try {
                    healthServer = new WorkerHealthServer(healthCheck, this);
                    healthServer.start();
                } catch (Exception e) {
                    log.warn("Failed to start health server on {}: {}; liveness probe unavailable",
                            healthCheck.host(), healthCheck.port(), e);
                }
            }
        } catch (Exception e) {
            notifyHooks(hook -> hook.onError("start", e));
            CollaborationPlugin current = collaboration;
            if (current != null) {
                current.stop();
            }
            runtime.offline();
            throw e;
        }
    }

    /**
     * Default-flow fallback: SERVER_DEFAULT resolves /config default_flow_id at start()
     * (ServiceConfig already fetched there). A /config failure or missing field leaves the
     * fallback unset — dispatches missing flow_id keep failing fast instead of guessing.
     * Explicit fallback values were wired in the constructor and are untouched here.
     */
    void resolveServerDefaultFlow(ServiceConfig serviceConfig) {
        if (!USE_SERVER_DEFAULT_FLOW.equals(defaultFlowId)) {
            return;
        }
        if (serviceConfig == null) {
            log.warn("Server default flow requested but /config is unavailable; "
                    + "tasks without payload flow_id will fail");
            return;
        }
        try {
            String resolved = serviceConfig.defaultFlowId();
            agentSessionTaskHandler.defaultFlowId(resolved);
            // PN-C: the resolved server default is the worker's bound flow for the todo guard.
            agentSessionTaskHandler.boundFlowId(resolved);
            log.info("Default flow fallback resolved from /config: {}", resolved);
        } catch (RuntimeException exception) {
            log.warn("Server default flow unavailable; tasks without payload flow_id will fail: {}",
                    exception.getMessage());
        }
    }

    /**
     * Electron-style quota merge: server null keeps the local limit, server 0 disables
     * run_subtask supply entirely (returns null), otherwise min(local, server).
     */
    SubtaskOrchestrator createSubtaskOrchestrator(ServiceConfig serviceConfig) {
        Integer serverParallelism = serviceConfig == null ? null : serviceConfig.maxParallelismSubtask();
        int mergedParallelism = serverParallelism == null ? subtaskMaxParallelism
                : serverParallelism == 0 ? 0 : Math.min(subtaskMaxParallelism, serverParallelism);
        if (mergedParallelism <= 0) {
            log.info("run_subtask supply disabled by server quota (max_parallelism_subtask=0)");
            return null;
        }
        return new SubtaskOrchestrator(restClient, clientId, deviceId,
                new LocalSubtaskExecutor() {
                    @Override
                    public boolean submit(SubtaskTask task,
                                          io.taiyiflow.sdk.core.dispatch.ToolExecutionContext.Cancellation cancellation) {
                        return submitLocalSubtask(task);
                    }

                    @Override
                    public void cancel(SubtaskTask task) {
                        cancelLocalSubtask(task);
                    }
                },
                subtaskMaxTasks, mergedParallelism, subtaskTimeout, Duration.ofMillis(250));
    }

    public void pause() {
        runtime.pause();
        taskExecutor.pauseAll();
    }

    public void resume() {
        taskExecutor.resumeAll();
        runtime.resume();
    }

    public boolean drain(Duration timeout) throws InterruptedException {
        return runtime.drain(timeout);
    }

    public void stop() throws InterruptedException {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        try {
            CollaborationPlugin current = collaboration;
            if (current != null) {
                current.stop();
            }
            // OBS-XD-2: clear the startup diagnostic so a later start() never inherits a
            // stale connection-error summary from a previous attempt.
            startupConnectionError = null;
            // Local-only detach BEFORE draining (constraint 8): stopping/restarting the single
            // container instance must NOT cancel platform tasks, and frozen (WAITING/PAUSED)
            // runs would never finish on their own — waiting for them to drain would deadlock.
            // Detached runs stay RUNNING server-side and are re-adopted after restart; active
            // runs recover via attach/resume. User-requested cancels still go through the
            // task.cancel channel.
            taskExecutor.detachAll();
            if (!runtime.drain(drainTimeout)) {
                throw new IllegalStateException("Digital worker did not drain before timeout");
            }
        } finally {
            runtime.offline();
            // Stop the health server before draining so probes see OFFLINE (503) during
            // the drain window; the container platform then knows not to route new work.
            WorkerHealthServer server = healthServer;
            if (server != null) {
                try {
                    server.stop();
                } catch (Exception e) {
                    log.warn("Failed to stop health server", e);
                }
            }
            if (subtaskOrchestrator != null) {
                subtaskOrchestrator.close();
            }
            if (agentSessionTaskHandler != null) {
                agentSessionTaskHandler.close();
            }
            platformMcps.values().forEach(PlatformMcpConnector::close);
            toolRuntime.close();
            notifyHooks(WorkerHook::onStop);
        }
    }

    public void await() throws InterruptedException {
        runtime.await();
    }

    public WorkerState getState() {
        return runtime.state();
    }

    public int getActiveTaskCount() {
        return runtime.activeTasks();
    }

    public TaskExecutionState getTaskState(CollaborationPlugin.TaskDispatch task) {
        return taskExecutor.stateOf(task);
    }

    public MemoryClient memories() {
        return new MemoryClient(restClient);
    }

    public FileClient files() {
        return new FileClient(restClient);
    }

    /** Initiator-side desktop/principal directory for remote subtask dispatch. */
    public io.taiyiflow.sdk.transport.rest.ClientDirectoryClient clientDirectory() {
        return new io.taiyiflow.sdk.transport.rest.ClientDirectoryClient(restClient);
    }

    /**
     * PN-D (P-4 first slice): todo dispatch and notification-policy client.
     * Rejected locally under a tyac- principal credential — {@code /agents/client/principals/*}
     * is not on the backend tyac- REST whitelist (external confirmation C-2); use an account
     * credential (apiKey/jwt/persistentToken) instead. No bypass, no alternate channel.
     */
    public io.taiyiflow.sdk.transport.rest.PrincipalClient principals() {
        requireAccountCredentialForPrincipals();
        return new io.taiyiflow.sdk.transport.rest.PrincipalClient(restClient);
    }

    /**
     * PN-D: dispatch a todo to another assistant/agentbot principal and register the returned
     * taskId in the source-side dispatch registry (memory-only, constraint 10) so a later
     * task_result notification updates the local terminal cache (reconciler tier b).
     * The platform stays authoritative for execution and results; this method performs no
     * local execution. Error semantics pass the backend detail through (409 idempotency
     * conflict / 403 admission denied / 400 invalid or offline target).
     */
    public com.fasterxml.jackson.databind.JsonNode dispatchTodo(
            io.taiyiflow.sdk.transport.rest.PrincipalClient.TodoCreate request) throws Exception {
        com.fasterxml.jackson.databind.JsonNode task = principals().createTodo(request);
        todoDispatchRegistry.register(task.path("id").asText(null), request.targetPrincipalId());
        return task;
    }

    /** Last observed platform terminal status of a todo dispatched by this worker; null when unknown. */
    public String dispatchedTodoStatus(String taskId) {
        TodoDispatchRegistry.Entry entry = todoDispatchRegistry.get(taskId);
        return entry == null ? null : entry.terminalStatus;
    }

    /**
     * PN-D2 (C-1 resolved): send a notice to another principal through the account-credential
     * REST surface ({@code POST /agents/client/principals/notices}). The sender is fixed by
     * the backend to the caller's human default principal; cross-account approval, quiet
     * hours, rate limits and dedup idempotency stay with the platform notice service.
     * Unlike {@link #dispatchTodo}, a notice has no task lifecycle — nothing is registered
     * locally and no task_result reconciliation applies. Error semantics pass the backend
     * detail through (403 approval/admission, 400 validation/rate limit, 404 missing target).
     * tyac- principal-credential form is rejected locally with zero HTTP requests (C-2).
     */
    public com.fasterxml.jackson.databind.JsonNode sendNotice(
            io.taiyiflow.sdk.transport.rest.PrincipalClient.NoticeCreate request) throws Exception {
        return principals().createNotice(request);
    }

    private void requireAccountCredentialForPrincipals() {
        if (auth.principalCredential() != null) {
            throw new IllegalStateException(
                    "Principal-credential (tyac-) auth cannot call /agents/client/principals/*: "
                            + "the path is outside the backend principal-credential REST whitelist. "
                            + "Use an account credential (apiKey/jwt/persistentToken) for todo dispatch, "
                            + "notice sending and notification-policy. The backend treats this as a design "
                            + "principle (authorization acts use account credentials; principal credentials "
                            + "only execute), not a temporary whitelist gap.");
        }
    }

    /** Quota/credit preflight before starting chats (avoids discovering exhaustion via WS close 4003). */
    public io.taiyiflow.sdk.transport.rest.QuotaCreditClient quotaCredits() {
        return new io.taiyiflow.sdk.transport.rest.QuotaCreditClient(restClient);
    }

    /** Container liveness/readiness probes and server version. */
    public io.taiyiflow.sdk.transport.rest.PlatformProbeClient probes() {
        return new io.taiyiflow.sdk.transport.rest.PlatformProbeClient(restClient);
    }

    public FileClient.UploadedFile uploadArtifact(String flowId, String sessionId, Path file) throws Exception {
        return files().upload(flowId, sessionId, file);
    }

    public String getInstanceId() {
        return instanceId;
    }

    /** Principal confirmed by the platform in connection.ready; null before ready (PN-B). */
    public String principalId() {
        CollaborationPlugin current = collaboration;
        return current == null ? null : current.principalId();
    }

    /**
     * PN-B (D4): collaboration handshake client-type by auth form.
     * tyac- overlay → assistant (credential adjudicates; agentbot override allowed);
     * apiKey/jwt (gateway service account) → agentbot (assistant override allowed);
     * persistentToken (human account) → fixed text, assistant/agentbot overrides rejected
     * locally instead of opening a connection the backend would refuse (credential_required).
     */
    private String resolveCollaborationClientType() {
        boolean hasPrincipalCredential = auth.principalCredential() != null;
        boolean humanAccount = auth.humanAccount() && !hasPrincipalCredential;
        String defaultType = hasPrincipalCredential
                ? CollaborationPlugin.CLIENT_TYPE_ASSISTANT
                : humanAccount ? CollaborationPlugin.CLIENT_TYPE_TEXT
                : CollaborationPlugin.CLIENT_TYPE_AGENTBOT;
        if (collaborationClientType == null) {
            return defaultType;
        }
        if (humanAccount && (CollaborationPlugin.CLIENT_TYPE_ASSISTANT.equals(collaborationClientType)
                || CollaborationPlugin.CLIENT_TYPE_AGENTBOT.equals(collaborationClientType))) {
            throw new IllegalArgumentException(
                    "persistentToken auth is a human account and cannot self-report " + collaborationClientType
                            + "; use a tyac- principal credential for assistant/agentbot principals");
        }
        return collaborationClientType;
    }

    /**
     * N-3: default device-name is the host name (truncated to 64 chars to mirror the backend
     * cap). Falls back to "java-worker" if the host name cannot be determined.
     */
    private static String defaultDeviceName() {
        try {
            String host = java.net.InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) {
                return host.length() > 64 ? host.substring(0, 64) : host;
            }
        } catch (Exception ignored) {
            // Hostname resolution may fail in restricted containers; fall through.
        }
        return "java-worker";
    }

    /**
     * PN-B: session-ownership principal, read lazily at request time (ready is async).
     * Explicit identity.principal-id wins; otherwise tyac-/service-account forms default to the
     * ready-confirmed principalId, while the persistentToken human form keeps the platform's
     * human-default-principal semantics (no injection).
     */
    String sessionPrincipalId() {
        if (configuredPrincipalId != null) {
            return configuredPrincipalId;
        }
        if (auth.principalCredential() == null && auth.humanAccount()) {
            return null;
        }
        return principalId();
    }

    public boolean isConnected() {
        CollaborationPlugin current = collaboration;
        return current != null && current.isConnected();
    }

    ToolRuntime toolRuntime() {
        return toolRuntime;
    }

    ReportOutbox reportOutbox() {
        return toolRuntime.getReportOutbox();
    }

    private void flushReports() {
        try {
            toolRuntime.flushClientResults(restClient);
            taskExecutor.flushUnknownReports();
            agentSessionTaskHandler.flushResumeReports(toolRuntime.getReportOutbox());
        } catch (RuntimeException exception) {
            notifyHooks(hook -> hook.onError("report-outbox", exception));
        }
    }

    private void onReportAlert(ReportAlert alert) {
        notifyHooks(hook -> hook.onError("report-outbox", new IllegalStateException(
                "Unconfirmed " + alert.reportType() + " for session " + alert.sessionId()
                        + ", run " + alert.runId() + ", call " + alert.callId()
                        + ", checkpoint " + alert.checkpointId())));
    }

    private static ReportOutbox createReportOutbox(Builder builder) {
        if (builder.stateDir == null) {
            return new InMemoryReportOutbox(builder.outboxLimits);
        }
        try {
            return new FileReportOutbox(builder.stateDir, builder.outboxLimits);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Unable to initialize the worker report outbox", exception);
        }
    }

    public RecoveryPolicy getRecoveryPolicy() {
        return recoveryPolicy;
    }

    public PermissionPolicy getPermissionPolicy() {
        return permissionPolicy;
    }

    public ApprovalChannel getApprovalChannel() {
        return approvalChannel;
    }

    public io.taiyiflow.sdk.RequestDefaults getRequestDefaults() {
        return requestDefaults;
    }

    public Duration getStreamIdleTimeout() {
        return streamIdleTimeout;
    }

    public Duration getToolExecutionTimeout() {
        return toolExecutionTimeout;
    }

    public List<Path> getInstructionDirectories() {
        return instructionDirectories;
    }

    /**
     * S-9: builds the schedule command-mode executor backed by a dedicated ShellPlugin instance.
     * Returns null when builtin shell tools or a workspace are not configured, leaving the
     * handler's default rejecting executor in place (a command-mode task then fails explicitly
     * instead of reaching the model). The ShellPlugin enforces the sandbox directory, command
     * whitelist and dangerous-command guard (decision D3: reuse the existing shell boundary).
     */
    private ScheduleCommandExecutor newScheduleCommandExecutor() {
        if (!builtinToolsEnabled || workspace == null) {
            return null;
        }
        long timeoutSeconds = shellCommandTimeout != null
                ? shellCommandTimeout.toSeconds() : ShellPlugin.defaultTimeoutSeconds();
        ShellPlugin shell = new ShellPlugin(workspace, allowedShellCommands, timeoutSeconds);
        return command -> {
            ToolCall toolCall = new ToolCall("schedule-command", "shell",
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                            .objectNode().put("command", command));
            ToolExecutionContext context = ToolExecutionContext.standalone("schedule-command");
            ToolResult result = shell.execute(context, toolCall);
            if (!result.isSuccess()) {
                throw new IllegalStateException("schedule command failed: " + result.getError());
            }
            com.fasterxml.jackson.databind.JsonNode output = result.getResult() == null
                    ? null : result.getResult().get("output");
            return output == null ? "" : output.asText();
        };
    }

    /** worker.yml {@code mcp:} section (D9). */
    public record PlatformMcpSettings(Duration requestTimeout) {
        public PlatformMcpSettings {
            requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
        }
    }

    /** File name of the worker instructions read from the workspace root. */
    public static final String AGENTS_MD_FILENAME = "AGENTS.md";

    /** The workspace root is read for AGENTS.md ahead of the configured instruction directories. */
    private List<Path> agentInstructionDirectories() {
        Path root = workspace.toAbsolutePath().normalize();
        if (!java.nio.file.Files.isRegularFile(root.resolve(AGENTS_MD_FILENAME))) {
            return instructionDirectories;
        }
        List<Path> directories = new java.util.ArrayList<>();
        directories.add(root);
        for (Path directory : instructionDirectories) {
            if (!directory.toAbsolutePath().normalize().equals(root)) {
                directories.add(directory);
            }
        }
        return List.copyOf(directories);
    }

    private TaiyiAgent newAgent(String flowId) {
        TaiyiAgent.Builder agentBuilder = TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .serviceBaseUrl(serviceBaseUrl)
                .accessToken(auth::accessToken)
                // PN-B: tyac- credential header rides every chat WS/SSE handshake and REST call.
                .credentialHeaders(auth.principalCredentialHeaders())
                // PN-B: lazy per-request read — ready is async, a startup snapshot would lose
                // ownership for messages sent before connection.ready.
                .principalIdSupplier(this::sessionPrincipalId)
                .flowId(flowId)
                .clientId(clientId)
                .deviceId(deviceId)
                .requestTimeout(requestTimeout)
                .streamIdleTimeout(streamIdleTimeout)
                .toolExecutionTimeout(toolExecutionTimeout)
                .workspace(workspace)
                .extraClientInstructions(FileDelivery.DELIVER_PROMPT_HINT)
                .recoveryPolicy(recoveryPolicy)
                .permissionPolicy(permissionPolicy)
                .permissionHook(approvalHook)
                .toolRuntime(toolRuntime)
                .requestDefaults(requestDefaults)
                .instructionDirectories(agentInstructionDirectories());
        if (clientType != null) agentBuilder.clientType(clientType);
        agentBuilder.clientKind(resolveCollaborationClientType());
        agentBuilder.maxSessionConcurrency(maxSessionConcurrency)
                .fallbackSessionConcurrency(fallbackSessionConcurrency);
        if (skillSupplier != null) agentBuilder.skillSupplier(skillSupplier, defaultSkillNames);
        TaiyiAgent agent = agentBuilder.build();
        if (builtinToolsEnabled) {
            if (shellCommandTimeout != null) {
                BuiltinPlugins.registerAll(agent.getPluginManager(), workspace, allowedShellCommands,
                        shellCommandTimeout.toSeconds());
            } else {
                BuiltinPlugins.registerAll(agent.getPluginManager(), workspace, allowedShellCommands);
            }
        }
        if (mediaEnabled) BuiltinPlugins.registerMedia(agent.getPluginManager(), agent.getRestClient());
        if (scheduleToolsEnabled) {
            // S-7 (D1): opt-in schedule tools always carry the worker's trusted collaboration
            // route (S-4). clientId/deviceId are resolved in start() before any task can run;
            // ScheduleTools rejects create/update locally if the route were ever incomplete,
            // so a schedule can never silently fall back to the platform desktop default.
            BuiltinPlugins.registerSchedules(agent.getPluginManager(), agent.getRestClient(),
                    io.taiyiflow.sdk.plugins.schedule.ScheduleRoute.worker(clientId, deviceId));
        }
        if (requestUserActionEnabled) {
            // AT-A (AT-D2): execution-time gate against the cached /config suspend flag;
            // an unresolved config conservatively degrades instead of suspending.
            BuiltinPlugins.registerRequestUserAction(agent.getPluginManager(), agent::getSupportSuspend);
        }
        if (skillSupplier != null && skillManager != null) {
            BuiltinPlugins.registerSkills(agent.getPluginManager(), skillSupplier, skillManager, defaultSkillNames);
        }
        fileClients.put(flowId, agent.files());
        fileDelivery.register(agent.getPluginManager());
        agent.getGlobalToolHooks().add(fileDelivery);
        if (platformMcp != null) {
            platformMcps.put(flowId, PlatformMcpConnector.forAgent(agent.mcpServers(), workspace,
                    platformMcp.requestTimeout()));
        }
        agentCustomizer.accept(agent);
        SubtaskOrchestrator orchestrator = subtaskOrchestrator;
        if (orchestrator != null) {
            orchestrator.register(agent.getPluginManager());
        }
        return agent;
    }

    private void cancel(CollaborationPlugin.TaskCancel cancel) {
        taskExecutor.cancel(cancel);
    }

    /** SC-D: schedule_task.cancel 事件接线——以 run_record_id 为取消锚点（D5）。 */
    private void scheduleCancel(CollaborationPlugin.ScheduleCancel cancel) {
        taskExecutor.scheduleCancel(cancel);
    }

    private void resumeAgentLoop(CollaborationPlugin.ResumeRequest request) {
        CollaborationPlugin current = collaboration;
        if (current == null) {
            return;
        }
        WorkerState state = runtime.state();
        if (state == WorkerState.PAUSED || state == WorkerState.OFFLINE) {
            current.sendResumeNotificationAck(request.notificationId, request.checkpointId,
                    request.checkpointVersion, "ignored_stopped");
            return;
        }
        try {
            agentSessionTaskHandler.resumeAgentLoop(request, result ->
                    current.sendResumeNotificationAck(request.notificationId, request.checkpointId,
                            request.checkpointVersion, result));
        } catch (Exception exception) {
            log.warn("Agent loop resume failed for checkpoint {}", request.checkpointId, exception);
        }
    }

    private boolean submitLocalSubtask(SubtaskTask task) {
        return dispatch(CollaborationPlugin.taskFromPayload(task.payload(), "remote_task"));
    }

    private void cancelLocalSubtask(SubtaskTask task) {
        CollaborationPlugin.TaskCancel cancel = new CollaborationPlugin.TaskCancel();
        cancel.taskId = task.taskId();
        cancel.taskKind = "dialogue_subtask";
        cancel.version = task.version();
        cancel.cancelRequestId = UUID.randomUUID().toString();
        taskExecutor.cancel(cancel);
    }

    private static boolean isAgentSessionTask(CollaborationPlugin.TaskDispatch task) {
        return "remote_task".equals(task.taskKind)
                || "dialogue_subtask".equals(task.taskKind)
                // PN-C: todo shares the remote_task command shape (prompt/request_mode/flow_id)
                // and runs through the same AgentSessionTaskHandler chain.
                || "todo".equals(task.taskKind)
                || "schedule".equals(task.taskType);
    }

    private boolean dispatch(CollaborationPlugin.TaskDispatch task) {
        if ("primary".equals(task.taskType)) {
            return runtime.submit(() -> {
                notifyHooks(hook -> hook.onTaskStart(task));
                TaskExecutionState state = TaskExecutionState.SUCCESS;
                try {
                    taskHandler.execute(task, progress -> { });
                } catch (Exception exception) {
                    state = TaskExecutionState.FAILED;
                    notifyHooks(hook -> hook.onError("task", exception));
                    log.error("Worker task execution failed: {}", task.taskId, exception);
                }
                TaskExecutionState finalState = state;
                notifyHooks(hook -> hook.onTaskFinish(task, finalState));
            });
        }
        TaskExecutor.Reservation reservation = taskExecutor.prepare(task);
        if (!reservation.accepted()) {
            return false;
        }
        WorkerRuntime.Submission submission = runtime.submitWithHandle(() -> {
            notifyHooks(hook -> hook.onTaskStart(task));
            TaskExecutionState state;
            try {
                state = taskExecutor.executePrepared(reservation);
            } catch (Exception exception) {
                state = TaskExecutionState.FAILED;
                notifyHooks(hook -> hook.onError("task", exception));
                log.error("Worker task execution failed: {}", task.taskId, exception);
            }
            TaskExecutionState finalState = state;
            notifyHooks(hook -> hook.onTaskFinish(task, finalState));
        });
        if (!submission.accepted()) {
            taskExecutor.reject(reservation);
            return false;
        }
        taskExecutor.attachFuture(reservation, submission.future());
        return true;
    }

    /**
     * PN-B: the plugin already stops without reconnecting on kicked. A tyac- credential is
     * static — when the kick carries credential-invalidation semantics (backend reset reason
     * "接入凭证已重置"), surface a credential error so the operator replaces the secret and
     * restarts the container (constraint 8: platform relaunch, no reconnect storm).
     */
    void onKicked(String reason) {
        if (auth.principalCredential() != null && reason != null && reason.contains("凭证")) {
            notifyHooks(hook -> hook.onError("credential", new IllegalStateException(
                    "Principal credential is no longer valid (" + reason
                            + "); replace the credential secret and restart the worker")));
        }
        runtime.offline();
    }

    /**
     * PN-A: every notification.v1 delivery is observable through WorkerHook.onNotification
     * (payload verbatim), then intent=task_result deliveries drive the read-only reconciler.
     * A failing hook surfaces onError("notification", …) without affecting other hooks, the
     * reconciler or the ack (the plugin acks before this handler runs).
     */
    void onNotification(com.fasterxml.jackson.databind.JsonNode delivery) {
        for (WorkerHook hook : workerHooks) {
            try {
                hook.onNotification(delivery);
            } catch (RuntimeException exception) {
                log.warn("WorkerHook.onNotification failed", exception);
                notifyHooks(other -> {
                    if (other != hook) {
                        other.onError("notification", exception);
                    }
                });
            }
        }
        taskResultReconciler.onDelivery(delivery);
    }

    private void notifyHooks(Consumer<WorkerHook> action) {
        for (WorkerHook hook : workerHooks) {
            try {
                action.accept(hook);
            } catch (RuntimeException exception) {
                log.warn("WorkerHook failed", exception);
            }
        }
    }

    public static final class Builder {
        private String baseUrl;
        private String serviceBaseUrl;
        private String authBaseUrl;
        private java.util.List<String> loginPathPatterns;
        private WorkerAuth auth;
        private WorkerIdentity identity;
        private WorkerRegistrar workerRegistrar;
        private String displayName;
        private WorkerRole role = WorkerRole.COLLABORATION_WORKER;
        private Set<Ability> abilities = Set.of();
        private Path workspace;
        private boolean builtinToolsEnabled;
        private boolean scheduleToolsEnabled;
        private boolean requestUserActionEnabled;
        private List<String> allowedShellCommands = List.of();
        private FileDelivery fileDelivery;
        private PlatformMcpSettings platformMcp;
        private Path stateDir;
        private ReportOutbox.Limits outboxLimits = ReportOutbox.Limits.DEFAULT;
        private int concurrency = 3;
        private RecoveryPolicy recoveryPolicy = RecoveryPolicy.AUTO;
        private PermissionPolicy permissionPolicy = PermissionPolicy.CONFIRM;
        private io.taiyiflow.sdk.core.security.PermissionSettings permissionSettings;
        private ApprovalChannel approvalChannel = ApprovalChannel.PLATFORM;
        private PermissionHook approvalHandler;
        private ApprovalAudit approvalAudit;
        private final List<WorkerHook> workerHooks = new java.util.ArrayList<>();
        private WorkerTaskHandler taskHandler;
        private SubtaskMcpResolver subtaskMcpResolver;
        private TaskReporter taskReporter;
        private WorkerIdentityValidator identityValidator;
        private String clientId;
        private String deviceId;
        private String deviceName;
        private Duration connectTimeout = Duration.ofSeconds(15);
        private Duration drainTimeout = Duration.ofSeconds(30);
        private Duration requestTimeout = Duration.ofSeconds(30);
        private Duration streamIdleTimeout = Duration.ofSeconds(1200);
        private Duration toolExecutionTimeout;
        private int subtaskMaxTasks = 16;
        private int subtaskMaxParallelism = 4;
        private Duration subtaskTimeout = Duration.ofHours(1);
        // Local liveness endpoint for container probes; null = disabled (port 0).
        private WorkerConfig.HealthCheck healthCheck;
        private String clientType;
        private String collaborationClientType;
        private String configuredPrincipalId;
        private Duration shellCommandTimeout;
        private Integer maxSessionConcurrency;
        private int fallbackSessionConcurrency = -1;
        private String defaultFlowId;
        private io.taiyiflow.sdk.core.skill.SkillSupplier skillSupplier;
        private io.taiyiflow.sdk.plugins.skill.SkillManager skillManager;
        private List<String> defaultSkillNames = List.of();
        private io.taiyiflow.sdk.RequestDefaults requestDefaults = io.taiyiflow.sdk.RequestDefaults.defaults();
        private List<Path> instructionDirectories = List.of();
        private boolean mediaEnabled;
        private Consumer<TaiyiAgent> agentCustomizer = agent -> { };

        public Builder baseUrl(String value) {
            this.baseUrl = value;
            return this;
        }

        /**
         * Service-channel base URL (worker.yml {@code service-base-url}) for external
         * tool-result backfill — gateway {@code jwt: /taiyi/backend/api} route. Optional:
         * when unset, derived from {@link #baseUrl(String)} (trailing
         * {@code /taiyi/composer} → {@code /taiyi/backend}); see
         * {@code TaiyiAgent.Builder#serviceBaseUrl(String)}.
         */
        public Builder serviceBaseUrl(String value) {
            this.serviceBaseUrl = value;
            return this;
        }

        /**
         * Credential-exchange base URL (worker.yml {@code auth-base-url}) for the
         * persistentToken SSO exchange — the xeai service's own URL, ending with
         * {@code /xeai}, however deep a parent path it is mounted under; the SDK
         * appends only {@code /sso}, {@code /sso/salt} and
         * {@code /logged/persistent_token} under it, never under the business
         * channel ({@code /taiyi/composer}). Optional (D-AUTH-BASE, decision A):
         * when unset, {@code <origin of baseUrl>/xeai} is used. Static apiKey/jwt
         * forms never exchange and ignore this value.
         */
        public Builder authBaseUrl(String value) {
            this.authBaseUrl = value;
            return this;
        }

        /**
         * Gateway login path fragments (worker.yml {@code login-path-patterns}) used to
         * classify a redirect as a credential failure. The built-in default only matches
         * {@code /login}, which reflects the locally observed gateway; production gateways
         * serving the login page elsewhere (e.g. {@code /sso/auth}, {@code /portal/signin})
         * must declare their own patterns or the bounce escapes as a raw 3xx and the
         * persistentToken exchange never triggers (N-2). Declaring patterns <b>replaces</b>
         * the defaults; unset keeps them.
         */
        public Builder loginPathPatterns(java.util.List<String> values) {
            this.loginPathPatterns = values == null ? null : java.util.List.copyOf(values);
            return this;
        }

        public Builder auth(WorkerAuth value) {
            this.auth = value;
            return this;
        }

        public Builder identity(WorkerIdentity value) {
            this.identity = value;
            if (value != null) {
                this.displayName = value.displayName();
            }
            return this;
        }

        public Builder displayName(String value) {
            this.displayName = value;
            return this;
        }

        public Builder workerRegistrar(WorkerRegistrar value) {
            this.workerRegistrar = value;
            return this;
        }

        public Builder role(WorkerRole value) {
            this.role = value;
            return this;
        }

        public Builder abilities(Ability... values) {
            this.abilities = values == null ? Set.of() : Set.of(values);
            return this;
        }

        public Builder workspace(Path value) {
            this.workspace = value;
            return this;
        }

        public Builder enableBuiltinTools(List<String> shellCommands) {
            this.builtinToolsEnabled = true;
            this.allowedShellCommands = shellCommands == null ? List.of() : List.copyOf(shellCommands);
            return this;
        }

        /**
         * S-7 (decision D1): opt-in platform schedule tools
         * ({@code schedule_list/create/update/delete/toggle/runs}) for every flow agent.
         * Default off — same conservative posture as the collaboration plugin itself, since
         * a digital worker creating its own schedules is a side-effecting capability.
         * When enabled, create/update/list/toggle are stamped with the worker's trusted
         * collaboration route ({@code ScheduleRoute.worker(clientId, deviceId)}, S-4);
         * the platform desktop default is never used. PRIMARY_CLI connections do not
         * receive dispatched schedule tasks (backend {@code _find_local_worker_connection}
         * only matches collaboration workers), so enabling this on PRIMARY_CLI is rejected
         * at build time instead of creating schedules that can never be dispatched back.
         */
        public Builder enableScheduleTools() {
            this.scheduleToolsEnabled = true;
            return this;
        }

        /**
         * AT-A (decision AT-D6): opt-in request_user_action for every flow agent.
         * Default off — an interaction tool that suspends the run awaiting a human
         * receipt should not be exposed by unattended headless deployments unless
         * explicitly enabled. Unlike schedule tools this does NOT require a
         * collaboration route: any worker role (including PRIMARY_CLI) may enable it.
         * Execution is gated on the platform suspend capability
         * ({@code feature_flags.support_suspend}); unsupported platforms degrade with
         * an explanatory tool error instead of suspending.
         */
        public Builder enableRequestUserAction() {
            this.requestUserActionEnabled = true;
            return this;
        }

        public Builder stateDir(Path value) {
            this.stateDir = value;
            return this;
        }

        public Builder outboxLimits(ReportOutbox.Limits value) {
            this.outboxLimits = java.util.Objects.requireNonNull(value, "outboxLimits");
            return this;
        }

        public Builder concurrency(int value) {
            if (value <= 0) {
                throw new IllegalArgumentException("concurrency must be positive");
            }
            this.concurrency = value;
            return this;
        }

        public Builder recoveryPolicy(RecoveryPolicy value) {
            this.recoveryPolicy = value;
            return this;
        }

        public Builder permissionPolicy(PermissionPolicy value) {
            this.permissionPolicy = value;
            return this;
        }

        /** Fine-grained permission settings; when set, they take precedence over permissionPolicy. */
        public Builder permissionSettings(io.taiyiflow.sdk.core.security.PermissionSettings value) {
            this.permissionSettings = value;
            return this;
        }

        public Builder approvalChannel(ApprovalChannel value) {
            this.approvalChannel = value;
            return this;
        }

        public Builder approvalHandler(PermissionHook value) {
            this.approvalHandler = value;
            return this;
        }

        public Builder approvalAudit(ApprovalAudit value) {
            this.approvalAudit = value;
            return this;
        }

        public Builder onWorker(WorkerHook value) {
            if (value != null) {
                this.workerHooks.add(value);
            }
            return this;
        }

        public Builder onTask(WorkerTaskHandler value) {
            this.taskHandler = value;
            return this;
        }

        public Builder subtaskMcpResolver(SubtaskMcpResolver value) {
            this.subtaskMcpResolver = value;
            return this;
        }

        public Builder taskReporter(TaskReporter value) {
            this.taskReporter = value;
            return this;
        }

        public Builder identityValidator(WorkerIdentityValidator value) {
            this.identityValidator = value;
            return this;
        }

        public Builder clientId(String value) {
            this.clientId = value;
            return this;
        }

        public Builder deviceId(String value) {
            this.deviceId = value;
            return this;
        }

        /** N-3: handshake device-name self-report; defaults to the host name when unset. */
        public Builder deviceName(String value) {
            this.deviceName = value;
            return this;
        }

        public Builder connectTimeout(Duration value) {
            if (value == null || value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException("connectTimeout must be positive");
            }
            this.connectTimeout = value;
            return this;
        }

        public Builder drainTimeout(Duration value) {
            if (value == null || value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException("drainTimeout must be positive");
            }
            this.drainTimeout = value;
            return this;
        }

        public Builder requestTimeout(Duration value) {
            if (value == null || value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException("requestTimeout must be positive");
            }
            this.requestTimeout = value;
            return this;
        }

        public Builder streamIdleTimeout(Duration value) {
            if (value == null || value.isNegative()) {
                throw new IllegalArgumentException("streamIdleTimeout must be >= 0 (0 disables idle checks)");
            }
            this.streamIdleTimeout = value;
            return this;
        }

        public Builder toolExecutionTimeout(Duration value) {
            if (value != null && (value.isZero() || value.isNegative())) {
                throw new IllegalArgumentException("toolExecutionTimeout must be positive");
            }
            this.toolExecutionTimeout = value;
            return this;
        }

        /** Local run_subtask batch ceiling; the server /config quota can only tighten it. Default 16. */
        public Builder subtaskMaxTasks(int value) {
            if (value < 1) {
                throw new IllegalArgumentException("subtaskMaxTasks must be >= 1");
            }
            this.subtaskMaxTasks = value;
            return this;
        }

        /** Local run_subtask parallelism; merged with server max_parallelism_subtask (0 disables supply). Default 4. */
        public Builder subtaskMaxParallelism(int value) {
            if (value < 1) {
                throw new IllegalArgumentException("subtaskMaxParallelism must be >= 1");
            }
            this.subtaskMaxParallelism = value;
            return this;
        }

        /** Per-subtask completion timeout. Default 1h. */
        public Builder subtaskTimeout(Duration value) {
            if (value == null || value.isZero() || value.isNegative()) {
                throw new IllegalArgumentException("subtaskTimeout must be positive");
            }
            this.subtaskTimeout = value;
            return this;
        }

        /**
         * Local liveness endpoint for container probes (worker.yml {@code health-check:}).
         * Port 0 or null disables the server; the default is disabled.
         */
        public Builder healthCheck(WorkerConfig.HealthCheck value) {
            this.healthCheck = value;
            return this;
        }

        /** First-frame client_type override; null keeps the SDK default "device". */
        public Builder clientType(String value) {
            if (value != null && value.isBlank()) {
                throw new IllegalArgumentException("clientType must not be blank");
            }
            this.clientType = value;
            return this;
        }

        /**
         * Collaboration handshake client-type override (PN-B, D4). null keeps the per-auth-form
         * default: tyac- → assistant, apiKey/jwt → agentbot, persistentToken → text (fixed;
         * assistant/agentbot overrides on the human form are rejected at start).
         */
        public Builder collaborationClientType(String value) {
            if (value != null && value.isBlank()) {
                throw new IllegalArgumentException("collaborationClientType must not be blank");
            }
            this.collaborationClientType = value;
            return this;
        }

        /**
         * Explicit session-ownership principal (worker.yml identity.principal-id). Overrides the
         * form-based default; useful for the persistentToken form when ownership must be pinned.
         */
        public Builder principalId(String value) {
            if (value != null && value.isBlank()) {
                throw new IllegalArgumentException("principalId must not be blank");
            }
            this.configuredPrincipalId = value;
            return this;
        }

        /** Shell command timeout for built-in tools; null keeps the plugin default (30s). */
        public Builder shellCommandTimeout(Duration value) {
            if (value != null && (value.isZero() || value.isNegative())) {
                throw new IllegalArgumentException("shellCommandTimeout must be positive");
            }
            this.shellCommandTimeout = value;
            return this;
        }

        /** Explicit new-chat concurrency limit for flow agents; null defers to the server /config quota. */
        public Builder maxSessionConcurrency(Integer value) {
            if (value != null && value < 0) {
                throw new IllegalArgumentException("maxSessionConcurrency must be >= 0");
            }
            this.maxSessionConcurrency = value;
            return this;
        }

        /**
         * Default-flow fallback for agent-session dispatches whose payload carries no
         * flow_id (worker.yml {@code request.default-flow-id}). An explicit flow id is used
         * as-is; {@link DigitalWorker#USE_SERVER_DEFAULT_FLOW} resolves the server default
         * ({@code /config default_flow_id}) at start(). null (default) keeps the fail-fast
         * behavior. A payload flow_id always wins — this never rewrites platform dispatch.
         */
        public Builder defaultFlowId(String value) {
            if (value != null && value.isBlank()) {
                throw new IllegalArgumentException("defaultFlowId must not be blank");
            }
            this.defaultFlowId = value;
            return this;
        }

        /** Fallback for flow agents when /config is unavailable; -1 means unlimited. */
        public Builder fallbackSessionConcurrency(int value) {
            if (value < -1) {
                throw new IllegalArgumentException("fallbackSessionConcurrency must be >= -1");
            }
            this.fallbackSessionConcurrency = value;
            return this;
        }

        public Builder skillSupplier(io.taiyiflow.sdk.core.skill.SkillSupplier value, List<String> defaultNames) {
            this.skillSupplier = value;
            this.defaultSkillNames = defaultNames == null ? List.of() : List.copyOf(defaultNames);
            return this;
        }

        public Builder requestDefaults(io.taiyiflow.sdk.RequestDefaults value) {
            this.requestDefaults = java.util.Objects.requireNonNull(value, "requestDefaults");
            return this;
        }

        public Builder instructionDirectories(List<Path> value) {
            this.instructionDirectories = value == null ? List.of()
                    : value.stream().map(dir -> dir.toAbsolutePath().normalize()).toList();
            return this;
        }

        public Builder skillManager(io.taiyiflow.sdk.plugins.skill.SkillManager value) {
            this.skillManager = value;
            return this;
        }

        public Builder enableMediaUnderstanding() {
            this.mediaEnabled = true;
            return this;
        }

        /** Test seam: replaces the default platform file uploader of the task file delivery. */
        public Builder fileDelivery(FileDelivery value) {
            this.fileDelivery = value;
            return this;
        }

        /** D9: auto-assemble the flow's platform via-client MCP servers (stdio only). */
        public Builder platformMcp(Duration requestTimeout) {
            this.platformMcp = new PlatformMcpSettings(requestTimeout);
            return this;
        }

        public Builder agentCustomizer(Consumer<TaiyiAgent> value) {
            this.agentCustomizer = java.util.Objects.requireNonNull(value);
            return this;
        }

        public DigitalWorker build() {
            if (baseUrl == null || baseUrl.isBlank() || auth == null || workspace == null) {
                throw new IllegalStateException("baseUrl, auth and workspace are required");
            }
            if (identity == null && workerRegistrar == null) {
                throw new IllegalStateException("identity or workerRegistrar is required");
            }
            if (identity == null && (displayName == null || displayName.isBlank())) {
                throw new IllegalStateException("displayName is required when workerRegistrar supplies the identity");
            }
            if (role == null || recoveryPolicy == null || permissionPolicy == null || approvalChannel == null) {
                throw new IllegalStateException("Worker role and policies must not be null");
            }
            if (identityValidator == null) {
                throw new IllegalStateException(
                        "Third-party identityValidator is required; SDK never self-registers a workerId");
            }
            if (scheduleToolsEnabled && role == WorkerRole.PRIMARY_CLI) {
                // S-7 (D1): primary_cli participates in presence but never receives
                // task.dispatch/schedule_task.dispatch (backend _find_local_worker_connection);
                // schedules created here could not be routed back to this connection.
                throw new IllegalStateException(
                        "enableScheduleTools() requires a COLLABORATION_WORKER role; "
                                + "primary_cli connections do not receive dispatched schedule tasks");
            }
            return new DigitalWorker(this);
        }
    }
}
