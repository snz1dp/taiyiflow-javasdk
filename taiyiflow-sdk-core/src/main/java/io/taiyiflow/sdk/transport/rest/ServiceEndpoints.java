package io.taiyiflow.sdk.transport.rest;

/**
 * Gateway channel address derivation.
 *
 * <p>The platform gateway exposes the same backend under two ingress routes
 * (backend BUILD.yaml):
 * <ul>
 *   <li>user channel — {@code sso: /taiyi/composer/api}, authenticated with the
 *       composer SSO accessToken;</li>
 *   <li>service channel — {@code jwt: /taiyi/backend/api}, authenticated with a
 *       gateway JWT (or a service-account Bearer behind the Dashserv gateway).</li>
 * </ul>
 * Both routes strip-path to {@code /api}, so SDK base URLs are
 * {@code origin + /taiyi/composer} and {@code origin + /taiyi/backend} respectively.
 *
 * <p>When no explicit service base URL is configured, it is derived from the user
 * base URL by replacing a trailing {@code /taiyi/composer} segment with
 * {@code /taiyi/backend}. Any other base URL (e.g. a direct backend address without
 * a gateway) is reused unchanged — both channels then share the same address.
 */
public final class ServiceEndpoints {

    public static final String USER_PREFIX = "/taiyi/composer";
    public static final String SERVICE_PREFIX = "/taiyi/backend";

    private ServiceEndpoints() {
    }

    /**
     * Resolve the service-channel base URL. An explicit (non-blank) value always
     * wins; otherwise derive from {@code userBaseUrl}. Trailing slashes are
     * normalized away. Only the exact trailing segment is replaced — occurrences
     * of the prefix elsewhere in the URL are never touched.
     */
    public static String resolveServiceBaseUrl(String userBaseUrl, String explicitServiceBaseUrl) {
        if (explicitServiceBaseUrl != null && !explicitServiceBaseUrl.isBlank()) {
            return stripTrailingSlashes(explicitServiceBaseUrl);
        }
        if (userBaseUrl == null || userBaseUrl.isBlank()) {
            return userBaseUrl;
        }
        String normalized = stripTrailingSlashes(userBaseUrl);
        if (normalized.endsWith(USER_PREFIX)) {
            return normalized.substring(0, normalized.length() - USER_PREFIX.length()) + SERVICE_PREFIX;
        }
        return normalized;
    }

    private static String stripTrailingSlashes(String url) {
        return url.replaceAll("/+$", "");
    }
}