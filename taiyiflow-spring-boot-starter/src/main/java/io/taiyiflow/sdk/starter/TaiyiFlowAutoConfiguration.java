package io.taiyiflow.sdk.starter;

import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.hooks.SessionHook;
import io.taiyiflow.sdk.hooks.StreamHook;
import io.taiyiflow.sdk.hooks.ToolExecutionHook;
import io.taiyiflow.sdk.plugins.files.FilePlugin;
import io.taiyiflow.sdk.plugins.search.SearchPlugin;
import io.taiyiflow.sdk.plugins.shell.ShellPlugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Spring Boot auto-configuration for TaiyiFlow SDK.
 */
@AutoConfiguration
@EnableConfigurationProperties(TaiyiFlowProperties.class)
@ConditionalOnProperty(prefix = "taiyiflow", name = {"base-url", "api-key"})
public class TaiyiFlowAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TaiyiFlowAutoConfiguration.class);

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean
    public TaiyiAgent taiyiAgent(
            TaiyiFlowProperties properties,
            ObjectProvider<StreamHook> streamHooks,
            ObjectProvider<ToolExecutionHook> toolHooks,
            ObjectProvider<PermissionHook> permissionHooks,
            ObjectProvider<SessionHook> sessionHooks) throws Exception {
        log.info("Auto-configuring TaiyiAgent with flow selection: {}",
                properties.isUseDefaultFlow() || properties.getFlowId() == null || properties.getFlowId().isBlank()
                        ? "server-default" : properties.getFlowId());

        TaiyiAgent.Builder builder = TaiyiAgent.builder()
                .baseUrl(properties.getBaseUrl())
                .serviceBaseUrl(properties.getServiceBaseUrl())
                .apiKey(properties.getApiKey())
                .flowId(properties.getFlowId())
                .connectTimeout(properties.getConnectTimeout())
                .requestTimeout(properties.getRequestTimeout())
                .streamIdleTimeout(properties.getStreamIdleTimeout())
                .toolExecutionTimeout(properties.getToolExecutionTimeout())
                .maxSessions(properties.getMaxSessions())
                .maxSessionConcurrency(properties.getMaxSessionConcurrency())
                .fallbackSessionConcurrency(properties.getRequest().getFallbackSessionConcurrency())
                .eventQueueCapacity(properties.getEventQueueCapacity())
                .sseFallbackEnabled(properties.isSseFallbackEnabled())
                .recoveryPolicy(properties.getRecoveryPolicy())
                .recoveryBackoff(properties.getRecoveryMinBackoff(), properties.getRecoveryMaxBackoff())
                .recoveryMaxAttempts(properties.getRecoveryMaxAttempts())
                .autoRestartOnExecutionLoss(properties.isAutoRestartOnExecutionLoss())
                .permissionTimeout(properties.getPermissionTimeout())
                .permissionPolicy(properties.getPermissionPolicy())
                .permissionSettings(properties.getPermission().toSettings(properties.getPermissionPolicy()))
                .requestDefaults(properties.getRequest().toRequestDefaults())
                .instructionDirectories(properties.getInstructions().toDirectories());
        if (properties.getRequest().getClientType() != null && !properties.getRequest().getClientType().isBlank()) {
            builder.clientType(properties.getRequest().getClientType());
        }

        streamHooks.orderedStream().forEach(builder::onStream);
        toolHooks.orderedStream().forEach(builder::onToolExecution);
        permissionHooks.orderedStream().forEach(builder::onPermission);
        sessionHooks.orderedStream().forEach(builder::onLifecycle);

        if (properties.isCollaborationEnabled()) {
            builder.enableCollaboration();
        }

        Path sandbox = Path.of(properties.getSandboxRoot());
        Files.createDirectories(sandbox);
        builder.workspace(sandbox);
        if (properties.isUseDefaultFlow()) {
            builder.useServerDefaultFlow();
        }
        configureSkills(builder, properties, sandbox);
        TaiyiAgent agent = builder.build();

        // Register built-in plugins

        io.taiyiflow.sdk.plugins.workspace.WorkspaceAudit workspaceAudit =
                properties.getPlugins().isShell() || properties.getPlugins().isFiles()
                        ? new io.taiyiflow.sdk.plugins.workspace.WorkspaceAudit(sandbox) : null;
        if (properties.getPlugins().isShell()) {
            Duration shellTimeout = properties.getPlugins().getShellCommandTimeout();
            ShellPlugin.register(agent.getPluginManager(), sandbox, properties.getAllowedShellCommands(),
                    shellTimeout != null ? shellTimeout.toSeconds() : ShellPlugin.defaultTimeoutSeconds(),
                    workspaceAudit);
        }
        if (properties.getPlugins().isFiles()) {
            FilePlugin.register(agent.getPluginManager(), sandbox, workspaceAudit);
        }
        if (properties.getPlugins().isSearch()) {
            SearchPlugin.register(agent.getPluginManager(), sandbox);
        }
        if (properties.getPlugins().isMedia()) {
            io.taiyiflow.sdk.plugins.BuiltinPlugins.registerMedia(agent.getPluginManager(), agent.getRestClient());
        }
        if (properties.getSkills().isEnabled()) {
            io.taiyiflow.sdk.plugins.BuiltinPlugins.registerSkills(agent.getPluginManager(), agent.getSkillSupplier(),
                    skillManager(agent, properties, sandbox), properties.getSkills().getDefaultNames());
        }

        log.info("TaiyiAgent configured with plugins: shell={}, files={}, search={}",
                properties.getPlugins().isShell(),
                properties.getPlugins().isFiles(),
                properties.getPlugins().isSearch());

        return agent;
    }

    private static void configureSkills(TaiyiAgent.Builder builder, TaiyiFlowProperties properties, Path sandbox) {
        TaiyiFlowProperties.Skills skills = properties.getSkills();
        if (!skills.isEnabled()) return;
        Path workspace = skills.getWorkspaceDir() == null ? sandbox.resolve(".snz1dp/skills")
                : Path.of(skills.getWorkspaceDir());
        var registry = io.taiyiflow.sdk.core.skill.SkillRegistry.builder()
                .directory(workspace, io.taiyiflow.sdk.core.skill.SkillSource.WORKSPACE)
                .directory(skills.getUserDir() == null ? null : Path.of(skills.getUserDir()),
                        io.taiyiflow.sdk.core.skill.SkillSource.USER)
                .directory(skills.getCompatDir() == null ? null : Path.of(skills.getCompatDir()),
                        io.taiyiflow.sdk.core.skill.SkillSource.COMPAT)
                .bundled(TaiyiFlowAutoConfiguration.class.getClassLoader(), skills.getBundledResources());
        if (skills.isPlatformEnabled()) {
            registry.platform(new io.taiyiflow.sdk.transport.rest.SkillClient(
                    new io.taiyiflow.sdk.transport.rest.RestClient(properties.getBaseUrl(), properties.getApiKey(),
                            properties.getRequestTimeout(), java.util.Map.of())));
        }
        builder.skillSupplier(new io.taiyiflow.sdk.core.skill.SkillSupplier(registry.build(),
                new io.taiyiflow.sdk.core.skill.SkillSupplyPolicy(true, skills.isPlatformEnabled(),
                        skills.isToleratePlatformFailure())), skills.getDefaultNames());
    }

    private static io.taiyiflow.sdk.plugins.skill.SkillManager skillManager(
            TaiyiAgent agent, TaiyiFlowProperties properties, Path sandbox) {
        TaiyiFlowProperties.Skills skills = properties.getSkills();
        Path workspace = skills.getWorkspaceDir() == null ? sandbox.resolve(".snz1dp/skills")
                : Path.of(skills.getWorkspaceDir());
        return new io.taiyiflow.sdk.plugins.skill.SkillManager(workspace,
                skills.getUserDir() == null ? null : Path.of(skills.getUserDir()), agent.skills());
    }

}
