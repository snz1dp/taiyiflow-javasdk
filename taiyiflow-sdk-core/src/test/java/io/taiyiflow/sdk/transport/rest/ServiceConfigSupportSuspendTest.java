package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AT-A (AT-D2): feature_flags.support_suspend consumption. Backend FeatureFlags
 * defaults support_suspend=false; missing/invalid values must conservatively report
 * false so request_user_action degrades instead of suspending.
 */
class ServiceConfigSupportSuspendTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ServiceConfig config(String json) throws Exception {
        return new ServiceConfig(MAPPER.readTree(json));
    }

    @Test
    void explicitTrueEnablesSuspend() throws Exception {
        assertTrue(config("{\"feature_flags\":{\"support_suspend\":true}}").supportSuspend());
    }

    @Test
    void explicitFalseDisablesSuspend() throws Exception {
        assertFalse(config("{\"feature_flags\":{\"support_suspend\":false}}").supportSuspend());
    }

    @Test
    void missingFeatureFlagsDefaultsFalse() throws Exception {
        assertFalse(config("{}").supportSuspend());
    }

    @Test
    void missingFlagInsideFeatureFlagsDefaultsFalse() throws Exception {
        assertFalse(config("{\"feature_flags\":{}}").supportSuspend());
    }

    @Test
    void nonBooleanFlagConservativelyFalse() throws Exception {
        // Counter-proof: a truthy-looking string must not enable suspend.
        assertFalse(config("{\"feature_flags\":{\"support_suspend\":\"true\"}}").supportSuspend());
        assertFalse(config("{\"feature_flags\":{\"support_suspend\":1}}").supportSuspend());
        assertFalse(config("{\"feature_flags\":null}").supportSuspend());
    }
}