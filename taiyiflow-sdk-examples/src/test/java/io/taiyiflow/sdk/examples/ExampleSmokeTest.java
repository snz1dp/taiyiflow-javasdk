package io.taiyiflow.sdk.examples;

import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.browser.BrowserSettings;
import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.core.skill.SkillQuery;
import io.taiyiflow.sdk.core.skill.SkillSelection;
import io.taiyiflow.sdk.core.skill.SkillSupplier;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.plugins.BuiltinPlugins;
import io.taiyiflow.sdk.plugins.interaction.UserInteractionHandler;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.worker.TaskExecutor;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExampleSmokeTest {
    private static final String BASE_URL = "http://127.0.0.1:1";
    private static final String API_KEY = "smoke-key";
    private static final String FLOW_ID = "smoke-flow";

    @Test
    void minimalExampleConstructsAgent() {
        TaiyiAgent agent = MinimalExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        agent.shutdown();
    }

    @Test
    void toolTakeoverExampleConstructsAgentAndHooks() {
        TaiyiAgent agent = ToolTakeoverExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        assertEquals(1, agent.getGlobalToolHooks().size());
        assertEquals(1, agent.getGlobalPermissionHooks().size());
        agent.shutdown();
    }

    @Test
    void multiSessionExampleConstructsIndependentSessions() {
        TaiyiAgent agent = MultiSessionExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        AgentSession first = agent.newSession("smoke-a");
        AgentSession second = agent.newSession("smoke-b");
        assertNotNull(first);
        assertNotNull(second);
        assertFalse(first == second);
        agent.shutdown();
    }

    @Test
    void collaborationExampleConstructsExecutorAndPluginWithoutStarting() {
        TaskExecutor executor = CollaborationExample.createTaskExecutor(BASE_URL, WorkerAuth.apiKey(API_KEY));
        CollaborationPlugin collaboration = CollaborationExample.createCollaboration(BASE_URL, API_KEY, executor);
        assertNotNull(executor);
        assertNotNull(collaboration);
        assertFalse(collaboration.isRunning());
        assertFalse(collaboration.isConnected());
    }

    @Test
    void pauseResumeExampleConstructsAgentAndSession() {
        TaiyiAgent agent = PauseResumeExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        assertNotNull(agent.newSession("pause-resume-smoke"));
        agent.shutdown();
    }

    @Test
    void retryRepeatExampleConstructsAgentAndSession() {
        TaiyiAgent agent = RetryRepeatExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        assertNotNull(agent.newSession("retry-repeat-smoke"));
        agent.shutdown();
    }

    @Test
    void localApprovalExampleConstructsConfirmationPolicy() {
        TaiyiAgent agent = LocalApprovalExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        assertEquals(PermissionPolicy.CONFIRM, agent.getPermissionPolicy());
        assertEquals(Duration.ofMinutes(5), agent.getPermissionTimeout());
        agent.shutdown();
    }

    @Test
    void flowMetadataExampleConstructsAgentWithoutFetchingMetadata() {
        TaiyiAgent agent = FlowMetadataExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        agent.shutdown();
    }

    @Test
    void headlessBrowserExampleRegistersToolsWithoutLaunchingBrowser() {
        TaiyiAgent agent = HeadlessBrowserExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        HeadlessBrowserExample.registerBrowserTools(agent, "example.com");
        assertTrueBrowserTools(agent);
        agent.shutdown();
    }

    @Test
    void remoteCdpBrowserExampleBuildsSettingsAndRegistersWithoutConnecting() {
        BrowserSettings settings = RemoteCdpBrowserExample.browserSettings(
                "ws://127.0.0.1:9222", "example.com", "Bearer smoke");
        assertEquals(BrowserSettings.Mode.REMOTE_CDP, settings.getMode());
        assertEquals("ws://127.0.0.1:9222", settings.redactedRemoteHost());
        assertEquals(Set.of("example.com"), settings.getAllowedHosts());

        TaiyiAgent agent = RemoteCdpBrowserExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        RemoteCdpBrowserExample.registerBrowserTools(agent, settings);
        assertTrueBrowserTools(agent);
        agent.shutdown();
    }

    @Test
    void skillSupplyExampleConstructsLocalSupplierAndLoadsSkill(@TempDir Path workspace) throws Exception {
        Path skill = workspace.resolve("demo");
        Files.createDirectories(skill);
        Files.writeString(skill.resolve("SKILL.md"),
                "---\nname: demo\n---\nUse this skill for smoke tests.\n");
        SkillSupplier supplier = SkillSupplyExample.createSkillSupplier(workspace);
        TaiyiAgent agent = SkillSupplyExample.createAgent(BASE_URL, API_KEY, FLOW_ID, supplier);
        assertAgentIdentity(agent);
        assertSame(supplier, agent.getSkillSupplier());

        SkillQuery query = new SkillQuery(FLOW_ID, "skill-smoke", "agent", "smoke", Set.of());
        SkillSelection selection = new SkillSelection(List.of("demo"), List.of(), true, null);
        assertEquals(1, supplier.supply(query, selection).packages().size());
        assertNotNull(supplier.fetch(query, selection, "demo"));
        agent.shutdown();
    }

    @Test
    void mediaUnderstandingExampleRegistersToolsWithoutCallingPlatform() {
        TaiyiAgent agent = MediaUnderstandingExample.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        MediaUnderstandingExample.registerMediaTools(agent);
        assertTrue(agent.getPluginManager().hasHandler("document_unstructured"));
        agent.shutdown();
    }

    @Test
    void toolSuspendApprovalExampleDeclaresSuspendWithQuorumRule() {
        TaiyiAgent agent = ToolSuspendApproval.createAgent(BASE_URL, API_KEY, FLOW_ID);
        assertAgentIdentity(agent);
        assertEquals(1, agent.getGlobalToolHooks().size());

        ToolResult suspended = agent.getGlobalToolHooks().get(0).takeover("suspend-smoke",
                new ToolCall("call-1", ToolSuspendApproval.TOOL_NAME, null));
        assertNotNull(suspended);
        assertTrue(suspended.isSuspended());
        assertEquals("call-1", suspended.getToolCallId());
        assertNotNull(suspended.getSuspend().getResult());
        assertEquals(ToolSuspendApproval.CORRELATION_ID.get(),
                suspended.getSuspend().getResult().path("correlation_id").asText());
        assertNotNull(suspended.getSuspend().getDeadline());
        assertNotNull(ToolSuspendApproval.RESULT_TOKEN.get());

        // Other tools are not taken over by this hook.
        assertNull(agent.getGlobalToolHooks().get(0).takeover("suspend-smoke",
                new ToolCall("call-2", "some_other_tool", null)));
        agent.shutdown();
    }

    @Test
    void consoleInteractionReferenceReadsStructuredAnswersAndRegistersTool() throws Exception {
        BufferedReader input = new BufferedReader(new StringReader("yes\nred, blue\n"));
        PrintStream output = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        ConsoleUserInteractionHandler handler = new ConsoleUserInteractionHandler(input, output);
        UserInteractionHandler.Request request = new UserInteractionHandler.Request(
                FLOW_ID, "interaction-smoke", "run-smoke", null,
                List.of(new UserInteractionHandler.Question("continue", "Continue?", List.of(), false),
                        new UserInteractionHandler.Question("colors", "Colors?", List.of(), true)),
                List.of(), Duration.ofSeconds(5));

        UserInteractionHandler.Response response = handler.ask(request, ToolExecutionContext.Cancellation.none())
                .toCompletableFuture().get();
        assertFalse(response.cancelled());
        assertEquals(List.of("yes"), response.answers().get("continue"));
        assertEquals(List.of("red", "blue"), response.answers().get("colors"));

        PluginManager plugins = new PluginManager();
        BuiltinPlugins.registerAskUser(plugins, handler);
        assertTrue(plugins.hasHandler("ask_user"));
    }

    private static void assertAgentIdentity(TaiyiAgent agent) {
        assertNotNull(agent);
        assertEquals(BASE_URL, agent.getBaseUrl());
        assertEquals(API_KEY, agent.getApiKey());
        assertEquals(FLOW_ID, agent.getFlowId());
    }

    private static void assertTrueBrowserTools(TaiyiAgent agent) {
        assertTrue(agent.getPluginManager().hasHandler("taiyiflow-in-chrome__tabs_create"));
        assertTrue(agent.getPluginManager().hasHandler("taiyiflow-in-chrome__read_text"));
    }
}
