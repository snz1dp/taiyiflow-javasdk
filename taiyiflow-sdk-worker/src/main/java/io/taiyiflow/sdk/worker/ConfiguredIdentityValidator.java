package io.taiyiflow.sdk.worker;

import java.util.Set;

/**
 * Built-in lower-bound identity validator (worker.yml
 * {@code extensions.identity-validator: io.taiyiflow.sdk.worker.ConfiguredIdentityValidator}).
 *
 * <p>Semantics: when {@code identity.worker-id} is configured, an identity whose workerId differs from
 * it is rejected; when it is not configured, every identity is allowed. The config entry point
 * ({@link DigitalWorkerMain}) pins the configured {@code identity.worker-id} on the instance it
 * instantiates. Rejection is signalled by throwing, like any other {@link WorkerIdentityValidator}.
 *
 * <p>This is a floor, not a replacement for an operator's own identity governance: deployments that
 * must bind workerId to a local identity system still configure their own implementation.
 */
public final class ConfiguredIdentityValidator implements WorkerIdentityValidator {
    private volatile String configuredWorkerId;

    public ConfiguredIdentityValidator() {
    }

    public ConfiguredIdentityValidator(String configuredWorkerId) {
        this.configuredWorkerId = configuredWorkerId;
    }

    /** Pins the expected workerId; null or blank disables the check. */
    public ConfiguredIdentityValidator configuredWorkerId(String workerId) {
        this.configuredWorkerId = workerId;
        return this;
    }

    @Override
    public void validate(WorkerIdentity identity, WorkerRole role, Set<Ability> abilities) {
        String expected = configuredWorkerId;
        if (expected == null || expected.isBlank()) {
            return;
        }
        if (!expected.equals(identity.workerId())) {
            // workerId is an identifier, not credential material; naming both sides aids diagnosis.
            throw new SecurityException("workerId does not match identity.worker-id configured for this worker"
                    + " (configured: " + expected + ", presented: " + identity.workerId() + ")");
        }
    }
}
