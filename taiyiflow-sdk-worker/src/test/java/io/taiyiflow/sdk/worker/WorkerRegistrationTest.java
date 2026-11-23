package io.taiyiflow.sdk.worker;

import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkerRegistrationTest {

    @Test
    void registrarReceivesConfiguredIdentityAndValidatorCanRejectIt(@TempDir Path workspace) throws Exception {
        AtomicReference<WorkerRegistrationRequest> registrationRequest = new AtomicReference<>();
        AtomicReference<WorkerIdentity> validatedIdentity = new AtomicReference<>();
        AtomicReference<WorkerRole> validatedRole = new AtomicReference<>();
        AtomicReference<Set<Ability>> validatedAbilities = new AtomicReference<>();
        SecurityException rejection = new SecurityException("identity rejected");
        DigitalWorker worker = DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:1")
                .auth(WorkerAuth.apiKey("test-key"))
                .displayName("Registered Worker")
                .role(WorkerRole.PRIMARY_CLI)
                .abilities(Ability.shell(), Ability.of("research"))
                .workspace(workspace)
                .workerRegistrar(request -> {
                    registrationRequest.set(request);
                    return WorkerRegistrationResult.of(
                            WorkerIdentity.of("registered-worker", request.displayName()));
                })
                .identityValidator((identity, role, abilities) -> {
                    validatedIdentity.set(identity);
                    validatedRole.set(role);
                    validatedAbilities.set(abilities);
                    throw rejection;
                })
                .build();

        try {
            SecurityException error = assertThrows(SecurityException.class, worker::start);

            assertSame(rejection, error);
            assertEquals("Registered Worker", registrationRequest.get().displayName());
            assertEquals(WorkerRole.PRIMARY_CLI, registrationRequest.get().role());
            assertEquals(Set.of(Ability.shell(), Ability.of("research")), registrationRequest.get().abilities());
            assertEquals("registered-worker", validatedIdentity.get().workerId());
            assertEquals(registrationRequest.get().role(), validatedRole.get());
            assertEquals(registrationRequest.get().abilities(), validatedAbilities.get());
            assertEquals(WorkerState.OFFLINE, worker.getState());
        } finally {
            worker.stop();
        }
    }

    @Test
    void registrarFailureStopsBeforeIdentityValidation(@TempDir Path workspace) throws Exception {
        AtomicBoolean validated = new AtomicBoolean();
        IllegalStateException registrationFailure = new IllegalStateException("registry unavailable");
        DigitalWorker worker = DigitalWorker.builder()
                .baseUrl("http://127.0.0.1:1")
                .auth(WorkerAuth.apiKey("test-key"))
                .displayName("Registered Worker")
                .workspace(workspace)
                .workerRegistrar(request -> {
                    throw registrationFailure;
                })
                .identityValidator((identity, role, abilities) -> validated.set(true))
                .build();

        try {
            IllegalStateException error = assertThrows(IllegalStateException.class, worker::start);

            assertSame(registrationFailure, error);
            assertFalse(validated.get());
            assertEquals(WorkerState.OFFLINE, worker.getState());
        } finally {
            worker.stop();
        }
    }
}
