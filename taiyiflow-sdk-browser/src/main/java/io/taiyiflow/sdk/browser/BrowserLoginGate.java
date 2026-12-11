package io.taiyiflow.sdk.browser;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * AT-B (decision AT-D7): read-only login-gate classification, mirroring Electron
 * inapp-browser-manager.js isLoginRedirectUrl (the URL branch of detectLoginGate).
 *
 * <p>Decision order (Electron parity):
 * <ol>
 *   <li>URL carries a one-time {@code ticket} query parameter → the SSO login flow
 *       itself; skip (never flag the recovery/login redirect as a gate).</li>
 *   <li>Declared login path fragments (pathname+hash contains) → gate; declaring any
 *       pattern disables the fallback heuristics (prevents /login-records false hits).</li>
 *   <li>Configured SSO login URL with the same origin and pathname → gate.</li>
 *   <li>Fallback heuristics: lowercase pathname contains /login, /signin or /logout.</li>
 * </ol>
 *
 * <p>The DOM-probe branch and the session-expired error-page branch of Electron's
 * detectLoginGate are desktop-panel specific and intentionally not ported (AT-D7).
 */
final class BrowserLoginGate {

    /** Mirrors Electron LOGIN_PATH_HEURISTIC_SEGMENTS. */
    private static final List<String> HEURISTIC_SEGMENTS = List.of("/login", "/signin", "/logout");

    private BrowserLoginGate() {
    }

    /**
     * @param url             current page URL
     * @param declaredPatterns explicit login path fragments (may be empty)
     * @param ssoLoginUrl     resolved absolute SSO login URL (may be null)
     * @return true when the page looks like a login/authorization gate
     */
    static boolean isLoginGate(String url, List<String> declaredPatterns, String ssoLoginUrl) {
        if (url == null || url.isBlank() || "about:blank".equals(url)) {
            return false;
        }
        URI parsed;
        try {
            parsed = URI.create(url);
        } catch (IllegalArgumentException exception) {
            return false;
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return false;
        }
        // 1. The SSO login flow itself (one-time ticket): never flag it.
        if (hasTicketParameter(parsed.getRawQuery())) {
            return false;
        }
        String path = parsed.getPath() == null ? "" : parsed.getPath();
        String fragment = parsed.getRawFragment() == null ? "" : "#" + parsed.getRawFragment();
        String pathAndHash = path + fragment;

        // 2. Declared patterns win and disable the fallback heuristics.
        if (declaredPatterns != null && !declaredPatterns.isEmpty()) {
            for (String pattern : declaredPatterns) {
                if (pattern != null && !pattern.isBlank() && pathAndHash.contains(pattern)) {
                    return true;
                }
            }
            return false;
        }

        // 3. Configured SSO login URL: same origin + same pathname.
        if (ssoLoginUrl != null && !ssoLoginUrl.isBlank()) {
            try {
                URI login = URI.create(ssoLoginUrl);
                if (login.getHost() != null && origin(parsed).equals(origin(login))
                        && normalizedPath(parsed).equals(normalizedPath(login))) {
                    return true;
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid configuration is ignored (Electron parity).
            }
        }

        // 4. Fallback heuristics on the lowercase pathname.
        String pathLower = path.toLowerCase(Locale.ROOT);
        return HEURISTIC_SEGMENTS.stream().anyMatch(pathLower::contains);
    }

    private static boolean hasTicketParameter(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return false;
        }
        for (String pair : rawQuery.split("&")) {
            int equals = pair.indexOf('=');
            String name = equals < 0 ? pair : pair.substring(0, equals);
            if ("ticket".equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String origin(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port < 0) {
            port = scheme.equals("https") ? 443 : 80;
        }
        return scheme + "://" + host + ":" + port;
    }

    private static String normalizedPath(URI uri) {
        String path = uri.getPath() == null || uri.getPath().isEmpty() ? "/" : uri.getPath();
        return path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
    }
}