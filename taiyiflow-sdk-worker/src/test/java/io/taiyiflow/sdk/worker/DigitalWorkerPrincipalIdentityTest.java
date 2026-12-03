package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.collaboration.CollaborationPlugin;
import io.taiyiflow.sdk.worker.auth.CredentialStore;
import io.taiyiflow.sdk.worker.auth.PersistentCredentials;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PN-B: auth-form client-type defaults, principal ownership and credential-kick semantics. */
class DigitalWorkerPrincipalIdentityTest {

    private static final String CREDENTIAL = "tyac-test-credential";

    @Test
    void apiKeyFormDefaultsToAgentbotAndAllowsAssistantOverride(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = baseBuilder(workspace, WorkerAuth.apiKey("key")).build();
        try {
            assertEquals("agentbot", resolveClientType(worker));
        } finally {
            worker.stop();
        }
        DigitalWorker overridden = baseBuilder(workspace, WorkerAuth.apiKey("key"))
                .collaborationClientType("assistant").build();
        try {
            assertEquals("assistant", resolveClientType(overridden));
        } finally {
            overridden.stop();
        }
    }

    @Test
    void principalCredentialFormDefaultsToAssistantAndAllowsAgentbotOverride(@TempDir Path workspace)
            throws Exception {
        WorkerAuth auth = WorkerAuth.apiKey("key").withPrincipalCredential(CREDENTIAL);
        DigitalWorker worker = baseBuilder(workspace, auth).build();
        try {
            assertEquals("assistant", resolveClientType(worker));
        } finally {
            worker.stop();
        }
        DigitalWorker overridden = baseBuilder(workspace, auth)
                .collaborationClientType("agentbot").build();
        try {
            assertEquals("agentbot", resolveClientType(overridden));
        } finally {
            overridden.stop();
        }
    }

    @Test
    void persistentTokenFormIsFixedTextAndRejectsAgentSelfReports(@TempDir Path workspace) throws Exception {
        WorkerAuth human = WorkerAuth.persistentToken("persistent", "device-1", new MemoryStore());
        DigitalWorker worker = baseBuilder(workspace, human).build();
        try {
            assertEquals("text", resolveClientType(worker));
        } finally {
            worker.stop();
        }
        for (String forbidden : List.of("assistant", "agentbot")) {
            DigitalWorker rejected = baseBuilder(workspace, human)
                    .collaborationClientType(forbidden).build();
            try {
                // 反证：拒绝发生在建连之前——start 抛错且零协同连接发起。
                assertThrows(IllegalArgumentException.class, rejected::start);
                assertNull(collaborationField(rejected));
            } finally {
                rejected.stop();
            }
        }
        // A tyac- overlay on the human gateway credential lifts the restriction (credential adjudicates).
        DigitalWorker overlaid = baseBuilder(workspace, human.withPrincipalCredential(CREDENTIAL))
                .collaborationClientType("agentbot").build();
        try {
            assertEquals("agentbot", resolveClientType(overlaid));
        } finally {
            overlaid.stop();
        }
    }

    @Test
    void sessionPrincipalIdIsLazyAndFormAware(@TempDir Path workspace) throws Exception {
        // apiKey form: null before ready, ready principal afterwards (lazy read, no snapshot).
        DigitalWorker service = baseBuilder(workspace, WorkerAuth.apiKey("key")).build();
        try {
            assertNull(service.principalId());
            assertNull(service.sessionPrincipalId());
            installReadyPlugin(service, "principal-service");
            assertEquals("principal-service", service.principalId());
            assertEquals("principal-service", service.sessionPrincipalId());
        } finally {
            service.stop();
        }

        // persistentToken human form: ready principal is a desktop terminal — no ownership injection.
        DigitalWorker human = baseBuilder(workspace,
                WorkerAuth.persistentToken("persistent", "device-1", new MemoryStore())).build();
        try {
            installReadyPlugin(human, "principal-desktop");
            assertEquals("principal-desktop", human.principalId());
            assertNull(human.sessionPrincipalId());
        } finally {
            human.stop();
        }

        // Explicit identity.principal-id wins for every form.
        DigitalWorker pinned = baseBuilder(workspace,
                WorkerAuth.persistentToken("persistent", "device-1", new MemoryStore()))
                .principalId("principal-explicit").build();
        try {
            assertEquals("principal-explicit", pinned.sessionPrincipalId());
        } finally {
            pinned.stop();
        }
    }

    @Test
    void agentRequestsCarryPrincipalCredentialHeaderAndLazyOwnership(@TempDir Path workspace) throws Exception {
        DigitalWorker worker = baseBuilder(workspace,
                WorkerAuth.apiKey("key").withPrincipalCredential(CREDENTIAL)).build();
        Method newAgent = DigitalWorker.class.getDeclaredMethod("newAgent", String.class);
        newAgent.setAccessible(true);
        io.taiyiflow.sdk.TaiyiAgent agent = (io.taiyiflow.sdk.TaiyiAgent) newAgent.invoke(worker, "flow-1");
        try {
            assertEquals(CREDENTIAL,
                    agent.getCredentialHeaders().get("X-Taiyi-Principal-Credential"));
            var request = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s-1");
            agent.applyRequestDefaults(request);
            assertNull(request.getPrincipalId(), "no ownership before connection.ready");

            installReadyPlugin(worker, "principal-ready");
            var later = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s-2");
            agent.applyRequestDefaults(later);
            assertEquals("principal-ready", later.getPrincipalId());

            // Explicit per-request value wins over the lazy default.
            var explicit = new io.taiyiflow.sdk.transport.envelope.ChatRequest("hi", "s-3");
            explicit.setPrincipalId("principal-explicit");
            agent.applyRequestDefaults(explicit);
            assertEquals("principal-explicit", explicit.getPrincipalId());
        } finally {
            agent.shutdown();
            worker.stop();
        }
    }

    @Test
    void credentialKickStopsWorkerAndSurfacesCredentialError(@TempDir Path workspace) throws Exception {
        List<String> errorStages = new CopyOnWriteArrayList<>();
        AtomicReference<String> errorMessage = new AtomicReference<>();
        DigitalWorker worker = baseBuilder(workspace,
                WorkerAuth.apiKey("key").withPrincipalCredential(CREDENTIAL))
                .onWorker(new WorkerHook() {
                    @Override
                    public void onError(String stage, Throwable error) {
                        errorStages.add(stage);
                        errorMessage.set(error.getMessage());
                    }
                })
                .build();
        CollaborationPlugin plugin = installReadyPlugin(worker, "principal-1");
        try {
            deliver(plugin, """
                    {"type":"collaboration","event":"connection.kicked","payload":{"reason":"接入凭证已重置"}}
                    """);
            worker.await();
            assertEquals(WorkerState.OFFLINE, worker.getState());
            assertFalse(plugin.isRunning(), "kicked must not schedule reconnects");
            assertTrue(errorStages.contains("credential"));
            assertFalse(errorMessage.get().contains(CREDENTIAL));
        } finally {
            worker.stop();
        }
    }

    @Test
    void nonCredentialKickKeepsExistingOfflineSemantics(@TempDir Path workspace) throws Exception {
        List<String> errorStages = new CopyOnWriteArrayList<>();
        DigitalWorker worker = baseBuilder(workspace,
                WorkerAuth.apiKey("key").withPrincipalCredential(CREDENTIAL))
                .onWorker(new WorkerHook() {
                    @Override
                    public void onError(String stage, Throwable error) {
                        errorStages.add(stage);
                    }
                })
                .build();
        CollaborationPlugin plugin = installReadyPlugin(worker, "principal-1");
        try {
            deliver(plugin, """
                    {"type":"collaboration","event":"connection.kicked","payload":{"reason":"another instance"}}
                    """);
            worker.await();
            assertEquals(WorkerState.OFFLINE, worker.getState());
            assertFalse(errorStages.contains("credential"));
        } finally {
            worker.stop();
        }
    }

    @Test
    void mainResolvesPrincipalCredentialSecretAndRejectsMissingSecret(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace);
        WorkerConfig.Auth auth = new WorkerConfig.Auth(WorkerConfig.AuthType.API_KEY, "API_KEY_SECRET",
                null, null, null, "PRINCIPAL_SECRET");
        WorkerConfig configured = withAuth(base, auth);
        Map<String, String> secrets = Map.of(
                "API_KEY_SECRET", "gateway-key", "PRINCIPAL_SECRET", CREDENTIAL);
        DigitalWorker worker = DigitalWorkerMain.build(configured, secrets::get);
        try {
            assertEquals("assistant", resolveClientType(worker));
        } finally {
            worker.stop();
        }

        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> DigitalWorkerMain.build(configured,
                        name -> "API_KEY_SECRET".equals(name) ? "gateway-key" : null));
        assertTrue(missing.getMessage().contains("PRINCIPAL_SECRET"));
        assertFalse(missing.getMessage().contains(CREDENTIAL));
    }

    @Test
    void mainPropagatesIdentityPrincipalId(@TempDir Path workspace) throws Exception {
        WorkerConfig base = config(workspace);
        WorkerConfig.Identity identity = new WorkerConfig.Identity(
                "worker-1", "Test Worker", null, List.of(), "principal-pinned");
        WorkerConfig configured = new WorkerConfig(
                base.baseUrl(), base.auth(), identity, base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions());
        DigitalWorker worker = DigitalWorkerMain.build(configured, name -> "gateway-key");
        try {
            assertEquals("principal-pinned", worker.sessionPrincipalId());
        } finally {
            worker.stop();
        }
    }

    private static String resolveClientType(DigitalWorker worker) throws Exception {
        Method method = DigitalWorker.class.getDeclaredMethod("resolveCollaborationClientType");
        method.setAccessible(true);
        return (String) method.invoke(worker);
    }

    /** Installs a collaboration plugin that already received connection.ready with a principal. */
    private static CollaborationPlugin installReadyPlugin(DigitalWorker worker, String principalId)
            throws Exception {
        CollaborationPlugin plugin = new CollaborationPlugin(
                "http://127.0.0.1:1", () -> "token", CollaborationPlugin.ROLE_COLLABORATION_WORKER,
                "client-1", "device-1", null, Map.of());
        // Wire the production kicked handler (same package): the handler is what drives the
        // worker offline; a bare plugin would only stop itself.
        plugin.onKicked(worker::onKicked);
        deliver(plugin, "{\"type\":\"collaboration\",\"event\":\"connection.ready\",\"payload\":"
                + "{\"client_id\":\"client-1\",\"principal_id\":\"" + principalId + "\"}}");
        collaborationField().set(worker, plugin);
        return plugin;
    }

    private static Object collaborationField(DigitalWorker worker) throws Exception {
        return collaborationField().get(worker);
    }

    private static Field collaborationField() throws Exception {
        Field field = DigitalWorker.class.getDeclaredField("collaboration");
        field.setAccessible(true);
        return field;
    }

    /** handleMessage is package-private to the collaboration module; deliver via reflection. */
    private static void deliver(CollaborationPlugin plugin, String json) throws Exception {
        Method method = CollaborationPlugin.class.getDeclaredMethod("handleMessage", String.class);
        method.setAccessible(true);
        method.invoke(plugin, json);
    }

    private static WorkerConfig config(Path workspace) {
        return new WorkerConfig(
                "http://127.0.0.1:1",
                new WorkerConfig.Auth(WorkerConfig.AuthType.API_KEY, "API_KEY_SECRET", null, null, null),
                new WorkerConfig.Identity("worker-1", "Test Worker", null, List.of()),
                workspace, null, null, null, null, null,
                new WorkerConfig.Execution(2, null, null, null),
                new WorkerConfig.Extensions(DigitalWorkerMainTest.TestValidator.class.getName(),
                        null, null, null, List.of()));
    }

    private static WorkerConfig withAuth(WorkerConfig base, WorkerConfig.Auth auth) {
        return new WorkerConfig(
                base.baseUrl(), auth, base.identity(), base.workspace(), base.clientId(),
                base.deviceId(), base.recoveryPolicy(), base.permissionPolicy(), base.approval(),
                base.execution(), base.extensions());
    }

    private static DigitalWorker.Builder baseBuilder(Path workspace, WorkerAuth auth) {
        return DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:1")
                .auth(auth)
                .identity(WorkerIdentity.of("worker-1", "Test Worker"))
                .workspace(workspace)
                .identityValidator((identity, role, abilities) -> { });
    }

    private static final class MemoryStore implements CredentialStore {
        @Override
        public PersistentCredentials load() {
            return null;
        }

        @Override
        public void save(PersistentCredentials credentials) {
        }

        @Override
        public void clear() {
        }
    }
}