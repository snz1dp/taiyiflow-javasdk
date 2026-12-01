package io.taiyiflow.sdk.transport.rest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Gateway channel derivation contract (backend BUILD.yaml):
 * user channel sso /taiyi/composer/api, service channel jwt /taiyi/backend/api,
 * both strip-path to /api. Explicit service base URL always wins; derivation
 * only replaces the exact trailing /taiyi/composer segment.
 */
class ServiceEndpointsTest {

    @Test
    void derivesServicePrefixFromComposerTail() {
        assertEquals("http://gw/taiyi/backend",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/taiyi/composer", null));
    }

    @Test
    void normalizesTrailingSlashesOnBothInputs() {
        assertEquals("http://gw/taiyi/backend",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/taiyi/composer/", null));
        assertEquals("http://other/taiyi/backend",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/taiyi/composer", "http://other/taiyi/backend//"));
    }

    @Test
    void explicitServiceBaseUrlWinsOverDerivation() {
        assertEquals("https://svc.example.com/taiyi/backend",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/taiyi/composer",
                        "https://svc.example.com/taiyi/backend"));
    }

    @Test
    void blankExplicitFallsBackToDerivation() {
        assertEquals("http://gw/taiyi/backend",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/taiyi/composer", "  "));
    }

    @Test
    void directBackendBaseUrlIsReusedUnchanged() {
        assertEquals("http://localhost:7860",
                ServiceEndpoints.resolveServiceBaseUrl("http://localhost:7860", null));
        assertEquals("http://localhost:7860",
                ServiceEndpoints.resolveServiceBaseUrl("http://localhost:7860/", null));
    }

    @Test
    void onlyTrailingSegmentIsReplaced() {
        // /taiyi/composer in the middle of the path must not be touched.
        assertEquals("http://gw/taiyi/composer/proxy",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/taiyi/composer/proxy", null));
    }

    @Test
    void customGatewayPrefixIsReusedUnlessExplicitlyConfigured() {
        assertEquals("http://gw/custom/user",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/custom/user", null));
        assertEquals("http://gw/custom/service",
                ServiceEndpoints.resolveServiceBaseUrl("http://gw/custom/user", "http://gw/custom/service"));
    }

    @Test
    void nullOrBlankUserBaseUrlPassesThrough() {
        assertNull(ServiceEndpoints.resolveServiceBaseUrl(null, null));
        assertEquals("", ServiceEndpoints.resolveServiceBaseUrl("", null));
    }
}