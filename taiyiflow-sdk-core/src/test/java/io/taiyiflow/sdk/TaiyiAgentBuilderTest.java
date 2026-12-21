package io.taiyiflow.sdk;

import io.taiyiflow.sdk.core.dispatch.ToolRuntime;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.hooks.SessionHook;
import io.taiyiflow.sdk.hooks.StreamHook;
import io.taiyiflow.sdk.hooks.ToolExecutionHook;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TaiyiAgentBuilderTest {

    @Test
    void codeModeIsOffUnlessTheBuilderEnablesIt() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://localhost:8080")
                .apiKey("key-123")
                .flowId("flow-abc")
                .build();
        assertFalse(agent.isCodeModeEnabled());
        assertTrue(TaiyiAgent.builder()
                .baseUrl("http://localhost:8080")
                .apiKey("key-123")
                .flowId("flow-abc")
                .codeModeEnabled(true)
                .build()
                .isCodeModeEnabled());
    }

    @Test
    void buildWithRequiredFields() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://localhost:8080")
                .apiKey("key-123")
                .flowId("flow-abc")
                .build();

        assertEquals("http://localhost:8080", agent.getBaseUrl());
        assertEquals("key-123", agent.getApiKey());
        assertEquals("flow-abc", agent.getFlowId());
    }

    @Test
    void dynamicAccessTokenIsReadForEachUse() {
        AtomicReference<String> token = new AtomicReference<>("old-token");
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://localhost:8080")
                .accessToken(token::get)
                .flowId("flow-abc")
                .build();

        assertEquals("old-token", agent.getApiKey());
        token.set("new-token");
        assertEquals("new-token", agent.getApiKey());
        assertEquals("new-token", agent.getAccessToken().get());
        agent.shutdown();
    }

    @Test
    void principalDefaultsAndLazySupplierFollowPrecedence() {
        AtomicReference<String> lazy = new AtomicReference<>();
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://localhost:8080")
                .apiKey("key")
                .flowId("flow-1")
                .actorPrincipalId("actor-static")
                .principalIdSupplier(lazy::get)
                .build();
        try {
            // No static principal, supplier still null → field stays unset.
            var before = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s");
            agent.applyRequestDefaults(before);
            assertNull(before.getPrincipalId());
            assertEquals("actor-static", before.getActorPrincipalId());

            // Supplier value is read lazily per request.
            lazy.set("principal-ready");
            var after = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s");
            agent.applyRequestDefaults(after);
            assertEquals("principal-ready", after.getPrincipalId());

            // Explicit per-request value wins over the supplier.
            var explicit = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s");
            explicit.setPrincipalId("principal-explicit");
            agent.applyRequestDefaults(explicit);
            assertEquals("principal-explicit", explicit.getPrincipalId());
        } finally {
            agent.shutdown();
        }

        // Static principal default wins over the supplier (RequestDefaults precedence).
        TaiyiAgent pinned = TaiyiAgent.builder()
                .baseUrl("http://localhost:8080")
                .apiKey("key")
                .flowId("flow-1")
                .principalId("principal-static")
                .principalIdSupplier(() -> "principal-lazy")
                .build();
        try {
            var request = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s");
            pinned.applyRequestDefaults(request);
            assertEquals("principal-static", request.getPrincipalId());
        } finally {
            pinned.shutdown();
        }
    }

    @Test
    void missingBaseUrlThrows() {
        assertThrows(IllegalArgumentException.class, () ->
                TaiyiAgent.builder().apiKey("k").flowId("f").build());
    }

    @Test
    void missingApiKeyThrows() {
        assertThrows(IllegalArgumentException.class, () ->
                TaiyiAgent.builder().baseUrl("http://x").flowId("f").build());
    }

    @Test
    void missingFlowIdThrows() {
        assertThrows(IllegalArgumentException.class, () ->
                TaiyiAgent.builder().baseUrl("http://x").apiKey("k").build());
    }

    @Test
    void blankBaseUrlThrows() {
        assertThrows(IllegalArgumentException.class, () ->
                TaiyiAgent.builder().baseUrl("  ").apiKey("k").flowId("f").build());
    }

    @Test
    void customClientIdentityIsSharedWithExecutionControl() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .clientId("client-1")
                .deviceId("device-1")
                .build();

        assertEquals("client-1", agent.getClientId());
        assertEquals("device-1", agent.getDeviceId());
        assertNotNull(agent.executionControl());
        agent.shutdown();
    }

    @Test
    void defaultTimeouts() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();
        assertEquals(Duration.ofSeconds(10), agent.getConnectTimeout());
        assertEquals(Duration.ofSeconds(30), agent.getRequestTimeout());
    }

    @Test
    void customTimeouts() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .connectTimeout(Duration.ofSeconds(5))
                .requestTimeout(Duration.ofSeconds(60))
                .build();
        assertEquals(Duration.ofSeconds(5), agent.getConnectTimeout());
        assertEquals(Duration.ofSeconds(60), agent.getRequestTimeout());
    }

    @Test
    void permissionPolicyDefaultsToReadOnly() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();

        assertEquals(PermissionPolicy.READONLY, agent.getPermissionPolicy());
        assertEquals(PermissionPolicy.READONLY, agent.getPermissionGate().getSettings().getPolicy());
        agent.shutdown();
    }

    @Test
    void permissionGateReflectsPolicyAndExplicitSettings() {
        TaiyiAgent auto = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .permissionPolicy(PermissionPolicy.AUTO)
                .build();
        assertEquals(PermissionPolicy.AUTO, auto.getPermissionGate().getSettings().getPolicy());
        auto.shutdown();

        var settings = io.taiyiflow.sdk.core.security.PermissionSettings.builder()
                .policy(PermissionPolicy.CONFIRM)
                .addRule(io.taiyiflow.sdk.core.security.PermissionRule.of("deny", null, "rm"))
                .writeConfirmation(io.taiyiflow.sdk.core.security.WriteConfirmation.DIRECT)
                .build();
        TaiyiAgent configured = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .permissionPolicy(PermissionPolicy.AUTO)
                .permissionSettings(settings)
                .build();
        assertEquals(PermissionPolicy.CONFIRM, configured.getPermissionGate().getSettings().getPolicy());
        assertEquals(1, configured.getPermissionGate().getSettings().getRules().size());
        assertEquals(io.taiyiflow.sdk.core.security.WriteConfirmation.DIRECT,
                configured.getPermissionGate().getSettings().getWriteConfirmation());
        configured.shutdown();
    }

    @Test
    void permissionTimeoutDefaultsAndValidation() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();
        assertEquals(Duration.ofSeconds(300), agent.getPermissionTimeout());
        agent.shutdown();

        TaiyiAgent infinite = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .permissionTimeout(Duration.ZERO)
                .build();
        assertEquals(Duration.ZERO, infinite.getPermissionTimeout());
        infinite.shutdown();

        TaiyiAgent.Builder builder = TaiyiAgent.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.permissionTimeout(Duration.ofSeconds(9)));
        assertThrows(IllegalArgumentException.class, () -> builder.permissionTimeout(Duration.ofSeconds(6001)));
        assertThrows(IllegalArgumentException.class, () -> builder.permissionTimeout(null));
    }

    @Test
    void recoveryDefaultsToManual() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();

        assertEquals(RecoveryPolicy.MANUAL, agent.getRecoveryPolicy());
        assertEquals(Duration.ofSeconds(2), agent.getRecoveryMinBackoff());
        assertEquals(Duration.ofSeconds(60), agent.getRecoveryMaxBackoff());
        assertEquals(8, agent.getRecoveryMaxAttempts());
        assertTrue(agent.isAutoRestartOnExecutionLoss());
        agent.shutdown();
    }

    @Test
    void customRecoveryConfiguration() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .recoveryPolicy(RecoveryPolicy.AUTO)
                .recoveryBackoff(Duration.ofMillis(10), Duration.ofSeconds(2))
                .recoveryMaxAttempts(3)
                .autoRestartOnExecutionLoss(false)
                .build();

        assertEquals(RecoveryPolicy.AUTO, agent.getRecoveryPolicy());
        assertEquals(Duration.ofMillis(10), agent.getRecoveryMinBackoff());
        assertEquals(Duration.ofSeconds(2), agent.getRecoveryMaxBackoff());
        assertEquals(3, agent.getRecoveryMaxAttempts());
        assertFalse(agent.isAutoRestartOnExecutionLoss());
        agent.shutdown();
    }

    @Test
    void invalidRecoveryConfigurationThrows() {
        TaiyiAgent.Builder builder = TaiyiAgent.builder();
        assertThrows(NullPointerException.class, () -> builder.recoveryPolicy(null));
        assertThrows(IllegalArgumentException.class, () ->
                builder.recoveryBackoff(Duration.ZERO, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () ->
                builder.recoveryBackoff(Duration.ofSeconds(2), Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> builder.recoveryMaxAttempts(0));
    }

    @Test
    void globalHooksRegistered() {
        StreamHook streamHook = new StreamHook() {};
        ToolExecutionHook toolHook = new ToolExecutionHook() {};
        PermissionHook permHook = (s, t) ->
                CompletableFuture.completedFuture(PermissionHook.Decision.ALLOW);
        SessionHook sessionHook = new SessionHook() {};

        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .onStream(streamHook)
                .onToolExecution(toolHook)
                .onPermission(permHook)
                .onLifecycle(sessionHook)
                .build();

        assertEquals(1, agent.getGlobalStreamHooks().size());
        assertEquals(1, agent.getGlobalToolHooks().size());
        assertEquals(1, agent.getGlobalPermissionHooks().size());
        assertEquals(1, agent.getGlobalSessionHooks().size());
    }

    @Test
    void collaborationIsDisabledByDefault() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://localhost").apiKey("k").flowId("f").build();

        assertNull(agent.getCollaborationPlugin());
        agent.shutdown();
    }

    @Test
    void enabledCollaborationStartsAndStopsWithAgent() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:1").apiKey("k").flowId("f")
                .collaborationClientId("client-1")
                .enableCollaboration()
                .build();

        assertNotNull(agent.getCollaborationPlugin());
        assertTrue(agent.getCollaborationPlugin().isRunning());
        agent.shutdown();
        assertFalse(agent.getCollaborationPlugin().isRunning());
    }

    @Test
    void standaloneAgentCreatesConfiguredRuntimeAndClosesIt() {
        ToolRuntime.Config config = ToolRuntime.Config.builder()
                .globalConcurrency(3)
                .perSessionConcurrency(1)
                .queueCapacity(7)
                .executionTimeout(Duration.ofSeconds(9))
                .build();
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f")
                .toolRuntimeConfig(config)
                .build();

        assertSame(config, agent.getToolRuntime().getConfig());
        assertEquals(3, agent.getToolRuntime().getConfig().getGlobalConcurrency());
        assertEquals(7, agent.getToolRuntime().getConfig().getQueueCapacity());
        agent.shutdown();
        assertTrue(agent.getToolRuntime().isClosed());
    }

    @Test
    void injectedRuntimeIsSharedAcrossFlowsAndNotClosedByAgents() {
        ToolRuntime runtime = new ToolRuntime();
        TaiyiAgent first = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("flow-a")
                .toolRuntime(runtime)
                .build();
        TaiyiAgent second = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("flow-b")
                .toolRuntime(runtime)
                .build();
        try {
            assertSame(runtime, first.getToolRuntime());
            assertSame(runtime, second.getToolRuntime());
            first.shutdown();
            assertFalse(runtime.isClosed());
            second.shutdown();
            assertFalse(runtime.isClosed());
        } finally {
            first.shutdown();
            second.shutdown();
            runtime.close();
        }
    }

    @Test
    void injectedRuntimeAndStandaloneConfigAreMutuallyExclusive() {
        ToolRuntime runtime = new ToolRuntime();
        try {
            TaiyiAgent.Builder builder = TaiyiAgent.builder()
                    .baseUrl("http://x").apiKey("k").flowId("f")
                    .toolRuntime(runtime)
                    .toolRuntimeConfig(ToolRuntime.Config.defaults());
            assertThrows(IllegalArgumentException.class, builder::build);
        } finally {
            runtime.close();
        }
    }

    @Test
    void newSessionCreatesUniqueSession() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();
        AgentSession s1 = agent.newSession();
        AgentSession s2 = agent.newSession();
        assertNotEquals(s1.getSessionId(), s2.getSessionId());
        agent.shutdown();
    }

    @Test
    void newSessionWithCustomId() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();
        AgentSession session = agent.newSession("custom-id");
        assertEquals("custom-id", session.getSessionId());
        agent.shutdown();
    }

    @Test
    void suspendedToolCallFacadesAreExposed() {
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://x").apiKey("k").flowId("f").build();
        assertNotNull(agent.suspendedToolCalls());
        assertNotNull(agent.externalToolResults());
        agent.shutdown();
    }

    @Test
    void externalCredentialSupplierOverridesAgentCredentialForExternalBackfill() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> auth = new java.util.concurrent.atomic.AtomicReference<>();
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/external/agent-loop/tool-results", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = "{\"status\":\"ready\",\"changed\":true,\"ready\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("sso-access-token").flowId("f")
                .externalCredential(() -> "gateway-jwt")
                .build();
        try {
            agent.externalToolResults().submitWithResultToken(
                    new io.taiyiflow.sdk.transport.rest.SubmitRequest("sub-1", java.util.List.of(
                            io.taiyiflow.sdk.transport.rest.SubmitItem.byCorrelationId("corr-1", true, null, null))),
                    "one-time-secret");
            // The dedicated gateway JWT wins over the agent's SSO credential.
            assertEquals("Bearer gateway-jwt", auth.get());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }

    @Test
    void externalCredentialDefaultsToAgentCredentialSupplier() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> auth = new java.util.concurrent.atomic.AtomicReference<>();
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/external/agent-loop/tool-results", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = "{\"status\":\"ready\",\"changed\":true,\"ready\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .apiKey("agent-key").flowId("f").build();
        try {
            agent.externalToolResults().submitWithResultToken(
                    new io.taiyiflow.sdk.transport.rest.SubmitRequest("sub-1", java.util.List.of(
                            io.taiyiflow.sdk.transport.rest.SubmitItem.byCorrelationId("corr-1", true, null, null))),
                    "token");
            assertEquals("Bearer agent-key", auth.get());
        } finally {
            agent.shutdown();
            server.stop(0);
        }
    }
}
