package io.taiyiflow.sdk.worker;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies the shipped deploy/worker.yml template loads cleanly: every environment placeholder
 * carries a default, so the file binds without any environment variable set. The token stays a
 * literal secret name (no placeholder), so no credential value is ever embedded.
 */
class DeployWorkerYamlTest {

    @Test
    void deployTemplateLoadsWithDefaultsAndNoEnvironment() throws Exception {
        Path template = Path.of("..", "deploy", "worker.yml");
        if (!java.nio.file.Files.exists(template)) {
            // Fall back to an absolute path when the test runs from a different working directory.
            template = Path.of(System.getProperty("user.dir"), "deploy", "worker.yml");
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.exists(template),
                "deploy/worker.yml not found");

        // No environment variables at all: every placeholder must resolve via its default.
        WorkerConfigLoader loader = new WorkerConfigLoader(name -> null);
        WorkerConfig loaded = loader.load(template);

        assertNotNull(loaded);
        // String scalars resolve via defaults.
        assertEquals("http://taiyiflow-platform:8080", loaded.baseUrl());
        assertEquals("backend-worker-1", loaded.identity().workerId());
        assertEquals("Backend Digital Worker", loaded.identity().displayName());
        // auth.type placeholder resolves to the API_KEY enum default when no env var is set.
        assertEquals(WorkerConfig.AuthType.API_KEY, loaded.auth().type());
        // Token secret name stays literal (secret indirection), never a placeholder or a value.
        assertEquals("TAIYIFLOW_API_KEY", loaded.auth().tokenSecret());
        // device-id is commented out in the template, so it stays null by default.
        assertEquals(null, loaded.auth().deviceId());
        // Enum / policy placeholders resolve via defaults.
        assertEquals(io.taiyiflow.sdk.RecoveryPolicy.AUTO, loaded.recoveryPolicy());
        assertEquals(io.taiyiflow.sdk.hooks.PermissionPolicy.CONFIRM, loaded.permissionPolicy());
        assertEquals(ApprovalChannel.PLATFORM, loaded.approval().channel());
        // Numeric placeholders coerce to Integer / Long.
        assertEquals(Integer.valueOf(3), loaded.execution().concurrency());
        assertEquals(Integer.valueOf(1000), loaded.outbox().maxEntries());
        assertEquals(Long.valueOf(1048576L), loaded.outbox().maxEntryBytes());
        assertEquals(Integer.valueOf(32), loaded.outbox().maxRetries());
        // Duration placeholders coerce to Duration.
        assertEquals(java.time.Duration.ofSeconds(15), loaded.execution().connectTimeout());
        assertEquals(java.time.Duration.ofSeconds(1200), loaded.execution().streamIdleTimeout());
        // Boolean placeholders coerce to Boolean.
        assertEquals(Boolean.FALSE, loaded.tools().builtinTools());
        assertEquals(Boolean.FALSE, loaded.tools().media());
        assertEquals(Boolean.FALSE, loaded.request().autoLoopEnabled());
        // String-typed enum-like field keeps its default literal.
        assertEquals("AUTO", loaded.request().imageGeneration());
        assertEquals("confirm", loaded.permission().writeConfirmation());
    }
}