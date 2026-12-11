package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * REST client for auxiliary API calls.
 */
public class RestClient {

    private static final ObjectMapper mapper = new ObjectMapper();

    /**
     * Built-in login path fragments used when the caller declares none. {@code /sso/login}
     * and {@code /login.html} are subsumed by {@code /login} under substring matching, so a
     * single fragment reproduces the original hardcoded behaviour exactly.
     */
    static final List<String> DEFAULT_LOGIN_PATH_PATTERNS = List.of("/login");

    private final String baseUrl;
    private final Supplier<String> accessToken;
    private final Map<String, String> credentialHeaders;
    private final Duration requestTimeout;
    private final HttpClient httpClient;
    private final List<String> loginPathPatterns;

    public RestClient(String baseUrl, String apiKey, Duration timeout) {
        this(baseUrl, apiKey, timeout, Map.of());
    }

    public RestClient(String baseUrl, String apiKey, Duration timeout, Map<String, String> credentialHeaders) {
        this(baseUrl, () -> apiKey, timeout, credentialHeaders);
    }

    /** The normalized base URL (no trailing slash); used to resolve server-relative config paths. */
    public String getBaseUrl() {
        return baseUrl;
    }

    public RestClient(String baseUrl, Supplier<String> accessToken, Duration timeout,
                      Map<String, String> credentialHeaders) {
        this(baseUrl, accessToken, timeout, credentialHeaders, null);
    }

    /**
     * @param loginPathPatterns declared gateway login path fragments matched against the
     *     redirect target's pathname (case-insensitive substring). Declaring any pattern
     *     <b>replaces</b> the built-in defaults, mirroring {@code BrowserSettings.loginPathPatterns}
     *     (AT-D7) — so a gateway whose login page does not contain {@code /login} (e.g.
     *     {@code /sso/auth}, {@code /portal/signin}) can be covered without a false-negative.
     *     Null/empty keeps {@link #DEFAULT_LOGIN_PATH_PATTERNS}; blank entries are dropped.
     */
    public RestClient(String baseUrl, Supplier<String> accessToken, Duration timeout,
                      Map<String, String> credentialHeaders, List<String> loginPathPatterns) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.accessToken = accessToken;
        this.credentialHeaders = Map.copyOf(credentialHeaders);
        this.loginPathPatterns = normalizeLoginPathPatterns(loginPathPatterns);
        this.requestTimeout = timeout;
        // Backend (uvicorn) only speaks HTTP/1.1; JDK HttpClient defaults to an h2c
        // upgrade which uvicorn rejects with "Invalid HTTP request received." (400).
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public JsonNode get(String path) throws Exception {
        return sendJson(path, "GET", HttpRequest.BodyPublishers.noBody(), null);
    }

    /** GET without Authorization/credential headers, for unauthenticated probe endpoints. */
    public JsonNode getUnauthenticated(String path) throws Exception {
        HttpResponse<String> response = send(path, "GET", HttpRequest.BodyPublishers.noBody(), null,
                HttpResponse.BodyHandlers.ofString(), requestTimeout, false);
        if (isLoginRedirect(response.statusCode(),
                response.headers().firstValue("Location").orElse(null), baseUrl, loginPathPatterns)) {
            throw loginPageException("网关重定向至登录页");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RestException(response.statusCode(), response.body());
        }
        if (isNonJsonSuccess(response.statusCode(),
                response.headers().firstValue("Content-Type").orElse(null), response.body())) {
            // Probe endpoints expect JSON too; a login page here means the gateway is
            // fronting the path with auth. Keep the 401 semantics but no refresh is
            // attempted by callers of this unauthenticated path.
            throw loginPageException();
        }
        if (response.body() == null || response.body().isBlank()) {
            return mapper.createObjectNode();
        }
        return mapper.readTree(response.body());
    }

    public byte[] getBytes(String path) throws Exception {
        return sendBytes(path);
    }

    public JsonNode post(String path, JsonNode body) throws Exception {
        return sendJson(path, "POST", jsonBody(body), "application/json");
    }

    /**
     * POST with additional per-request headers (e.g. X-Taiyi-Result-Token for external
     * tool result submission). Extra headers never enter the shared credential supplier;
     * callers must keep one-shot secrets out of logs and exception text.
     */
    public JsonNode post(String path, JsonNode body, Map<String, String> extraHeaders) throws Exception {
        return sendJson(path, "POST", jsonBody(body), "application/json", extraHeaders);
    }

    public JsonNode patch(String path, JsonNode body) throws Exception {
        return sendJson(path, "PATCH", jsonBody(body), "application/json");
    }

    public JsonNode put(String path, JsonNode body) throws Exception {
        return sendJson(path, "PUT", jsonBody(body), "application/json");
    }

    public RestResponse postRaw(String path, JsonNode body, Duration timeout) throws Exception {
        HttpResponse<byte[]> response = send(path, "POST", jsonBody(body), "application/json",
                HttpResponse.BodyHandlers.ofByteArray(), timeout);
        return new RestResponse(response.statusCode(), response.headers().map(), response.body());
    }

    public RestResponse getRaw(String path, Duration timeout) throws Exception {
        HttpResponse<byte[]> response = send(path, "GET", HttpRequest.BodyPublishers.noBody(), null,
                HttpResponse.BodyHandlers.ofByteArray(), timeout);
        return new RestResponse(response.statusCode(), response.headers().map(), response.body());
    }

    public JsonNode postForm(String path, Map<String, String> form) throws Exception {
        StringJoiner body = new StringJoiner("&");
        form.forEach((key, value) -> body.add(encode(key) + "=" + encode(value)));
        return sendJson(path, "POST", HttpRequest.BodyPublishers.ofString(body.toString()),
                "application/x-www-form-urlencoded");
    }

    public JsonNode postMultipart(String path, Map<String, String> fields, MultipartFile file) throws Exception {
        String boundary = "taiyiflow-" + UUID.randomUUID();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            writeAscii(output, "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + quote(field.getKey()) + "\"\r\n\r\n"
                    + field.getValue() + "\r\n");
        }
        writeAscii(output, "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + quote(file.fieldName())
                + "\"; filename=\"" + quote(file.filename()) + "\"\r\n"
                + "Content-Type: " + file.contentType().replace("\r", "").replace("\n", "") + "\r\n\r\n");
        output.write(file.content());
        writeAscii(output, "\r\n--" + boundary + "--\r\n");
        return sendJson(path, "POST", HttpRequest.BodyPublishers.ofByteArray(output.toByteArray()),
                "multipart/form-data; boundary=" + boundary);
    }

    public JsonNode postMultipart(String path, Map<String, String> fields, PathMultipartFile file) throws Exception {
        if (!Files.isRegularFile(file.path(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Upload must be a regular, non-symbolic-link file");
        }
        String boundary = "taiyiflow-" + UUID.randomUUID();
        ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            writeAscii(prefix, "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + quote(field.getKey()) + "\"\r\n\r\n"
                    + field.getValue() + "\r\n");
        }
        writeAscii(prefix, "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + quote(file.fieldName())
                + "\"; filename=\"" + quote(file.filename()) + "\"\r\n"
                + "Content-Type: " + file.contentType().replace("\r", "").replace("\n", "") + "\r\n\r\n");
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(prefix.toByteArray()),
                HttpRequest.BodyPublishers.ofFile(file.path()),
                HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        return sendJson(path, "POST", body, "multipart/form-data; boundary=" + boundary);
    }

    public void delete(String path) throws Exception {
        HttpResponse<String> response = send(path, "DELETE", HttpRequest.BodyPublishers.noBody(), null,
                HttpResponse.BodyHandlers.ofString());
        if (isLoginRedirect(response.statusCode(),
                response.headers().firstValue("Location").orElse(null), baseUrl, loginPathPatterns)) {
            // Same credential semantics as sendJson: WorkerRestClient.delete runs inside
            // executeWithRetry, so a raw 302 here would skip the persistentToken exchange.
            throw loginPageException("网关重定向至登录页");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RestException(response.statusCode(), response.body(), response.headers().map());
        }
    }

    public static String appendQuery(String path, Map<String, ?> parameters) {
        StringJoiner query = new StringJoiner("&");
        new TreeMap<>(parameters).forEach((key, value) -> {
            if (value == null) {
                return;
            }
            if (value instanceof Iterable<?> values) {
                values.forEach(item -> {
                    if (item != null) {
                        query.add(encode(key) + "=" + encode(String.valueOf(item)));
                    }
                });
            } else {
                query.add(encode(key) + "=" + encode(String.valueOf(value)));
            }
        });
        String encoded = query.toString();
        if (encoded.isEmpty()) {
            return path;
        }
        return path + (path.contains("?") ? "&" : "?") + encoded;
    }

    public static String pathSegment(String value) {
        return encode(value).replace("+", "%20");
    }

    private JsonNode sendJson(String path, String method, HttpRequest.BodyPublisher body, String contentType)
            throws Exception {
        return sendJson(path, method, body, contentType, Map.of());
    }

    private JsonNode sendJson(String path, String method, HttpRequest.BodyPublisher body, String contentType,
                              Map<String, String> extraHeaders) throws Exception {
        HttpResponse<String> response = send(path, method, body, contentType, HttpResponse.BodyHandlers.ofString(),
                requestTimeout, true, extraHeaders);
        if (isLoginRedirect(response.statusCode(),
                response.headers().firstValue("Location").orElse(null), baseUrl, loginPathPatterns)) {
            // 401 semantics so WorkerAuth.executeWithRetry refreshes persistentToken once.
            throw loginPageException("网关重定向至登录页");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RestException(response.statusCode(), response.body(), response.headers().map());
        }
        if (isNonJsonSuccess(response.statusCode(),
                response.headers().firstValue("Content-Type").orElse(null), response.body())) {
            throw loginPageException();
        }
        if (response.body() == null || response.body().isBlank()) {
            return mapper.createObjectNode();
        }
        return mapper.readTree(response.body());
    }

    /**
     * XD-B2 (direction A, XD-B1 evidence 2026-12-10): the fusion gateway negotiates the
     * unauthenticated response by Accept — {@code application/json} yields 401 JSON (already
     * covered by WorkerAuth's 401 refresh), while HTML/{@code *}{@code /*} yields a 200 login
     * page served directly. A 2xx non-JSON response on an authenticated JSON call can only be
     * such a page; surface it as a 401-semantics credential error instead of letting it escape
     * as a Jackson parse failure.
     *
     * <p>Scope widened per review directive: <em>any</em> non-JSON 2xx is abnormal here, not
     * just {@code text/html} (a login page may be served as text/plain or with no Content-Type
     * at all). An empty body stays tolerated so 204/empty-200 endpoints keep working.
     */
    static boolean isNonJsonSuccess(int statusCode, String contentType, String body) {
        if (statusCode < 200 || statusCode >= 300) {
            return false;
        }
        // Empty 2xx (204 / empty 200) is legitimate — several control endpoints return no body.
        if (body == null || body.isBlank()) {
            return false;
        }
        // Judge the payload, not the header: a mislabeled Content-Type must not turn a valid
        // JSON answer into a credential error. Anything that is not a JSON document here is
        // the gateway's login page (HTML, plain text, …).
        return !isJsonPayload(body);
    }

    /** Whether the body is a JSON document; a login page never is. */
    private static boolean isJsonPayload(String body) {
        String trimmed = body.strip();
        if (trimmed.isEmpty()) {
            return false;
        }
        char first = trimmed.charAt(0);
        if (first == '{' || first == '[') {
            // Shape is necessary but not sufficient — confirm it actually parses.
            try {
                return mapper.readTree(trimmed) != null;
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    /**
     * A redirect to the gateway's <em>login page</em> means the credential was rejected. The
     * JDK HttpClient default redirect policy is NEVER, so these arrive as raw 3xx and would
     * otherwise surface as RestException(302) — which WorkerAuth does not treat as a credential
     * failure, leaving persistentToken workers stuck without a token exchange (N-2).
     *
     * <p><b>Not every 3xx is a login bounce.</b> Real-gateway evidence (2026-12-11) shows the
     * backend also emits legitimate 307 trailing-slash canonicalization redirects on valid
     * credentials (e.g. {@code /client/principals/} → {@code /client/principals},
     * {@code /download/x.txt} → {@code /download/x.txt/}). Treating those as credential errors
     * would break working calls and trigger pointless token exchanges, so the Location target
     * must actually leave the API surface for a login page.
     *
     * <p>The login surface is <b>configurable</b> (worker.yml {@code login-path-patterns}):
     * the built-in {@code /login} fragment only reflects the gateway shape observed locally,
     * and a production gateway may serve its login page at e.g. {@code /sso/auth} or
     * {@code /portal/signin}. Declaring patterns replaces the defaults rather than extending
     * them, so operators can also narrow matching to avoid false positives.
     */
    static boolean isLoginRedirect(int statusCode, String location, String baseUrl) {
        return isLoginRedirect(statusCode, location, baseUrl, DEFAULT_LOGIN_PATH_PATTERNS);
    }

    /**
     * Same classification with caller-declared login path fragments. An empty pattern list
     * falls back to the defaults so a misconfigured empty value cannot silently disable
     * credential detection.
     */
    static boolean isLoginRedirect(int statusCode, String location, String baseUrl,
                                   List<String> loginPathPatterns) {
        if (statusCode != 301 && statusCode != 302 && statusCode != 303
                && statusCode != 307 && statusCode != 308) {
            return false;
        }
        if (location == null || location.isBlank()) {
            // A redirect with no target cannot be proven to be a login bounce; keep the raw
            // status rather than inventing a credential failure.
            return false;
        }
        String path;
        try {
            String resolved = baseUrl == null || baseUrl.isBlank()
                    ? location
                    : URI.create(baseUrl).resolve(location).toString();
            path = URI.create(resolved).getPath();
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = path.toLowerCase(java.util.Locale.ROOT);
        for (String pattern : normalizeLoginPathPatterns(loginPathPatterns)) {
            if (normalized.contains(pattern)) {
                return true;
            }
        }
        return false;
    }

    /** Lowercased, trimmed, blank-filtered fragments; empty input falls back to the defaults. */
    private static List<String> normalizeLoginPathPatterns(List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) {
            return DEFAULT_LOGIN_PATH_PATTERNS;
        }
        List<String> normalized = patterns.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(value -> value.strip().toLowerCase(java.util.Locale.ROOT))
                .toList();
        return normalized.isEmpty() ? DEFAULT_LOGIN_PATH_PATTERNS : normalized;
    }

    /** Sanitized 401-semantics error for the gateway login-page shape; never carries tokens or page content. */
    static RestException loginPageException() {
        return loginPageException("网关返回登录页");
    }

    static RestException loginPageException(String shape) {
        return new RestException(401,
                "{\"detail\":\"凭证已失效（" + shape + "），请更新凭证或检查 persistentToken 换牌配置\"}");
    }

    private byte[] sendBytes(String path) throws Exception {
        HttpResponse<byte[]> response = send(path, "GET", HttpRequest.BodyPublishers.noBody(), null,
                HttpResponse.BodyHandlers.ofByteArray());
        if (isLoginRedirect(response.statusCode(),
                response.headers().firstValue("Location").orElse(null), baseUrl, loginPathPatterns)) {
            // Download/artifact GETs hit the same gateway auth front as JSON GETs (evidence
            // 2026-12-11: /agents/download/... + Accept */* -> 302 login). Surface 401 so the
            // worker's executeWithRetry exchanges the persistentToken instead of failing raw.
            throw loginPageException("网关重定向至登录页");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RestException(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8),
                    response.headers().map());
        }
        return response.body();
    }

    private <T> HttpResponse<T> send(String path, String method, HttpRequest.BodyPublisher body, String contentType,
                                     HttpResponse.BodyHandler<T> bodyHandler) throws Exception {
        return send(path, method, body, contentType, bodyHandler, requestTimeout);
    }

    private <T> HttpResponse<T> send(String path, String method, HttpRequest.BodyPublisher body, String contentType,
                                     HttpResponse.BodyHandler<T> bodyHandler, Duration timeout) throws Exception {
        return send(path, method, body, contentType, bodyHandler, timeout, true);
    }

    private <T> HttpResponse<T> send(String path, String method, HttpRequest.BodyPublisher body, String contentType,
                                     HttpResponse.BodyHandler<T> bodyHandler, Duration timeout,
                                     boolean authenticate) throws Exception {
        return send(path, method, body, contentType, bodyHandler, timeout, authenticate, Map.of());
    }

    private <T> HttpResponse<T> send(String path, String method, HttpRequest.BodyPublisher body, String contentType,
                                     HttpResponse.BodyHandler<T> bodyHandler, Duration timeout,
                                     boolean authenticate, Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(timeout == null ? requestTimeout : timeout)
                .header("Accept", "application/json");
        if (authenticate) {
            String token = accessToken.get();
            if (token != null && !token.isBlank()) {
                requestBuilder.header("Authorization", "Bearer " + token);
            }
            credentialHeaders.forEach(requestBuilder::header);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach((name, value) -> {
                if (name != null && !name.isBlank() && value != null) {
                    requestBuilder.header(name, value);
                }
            });
        }
        if (contentType != null) {
            requestBuilder.header("Content-Type", contentType);
        }
        return httpClient.send(requestBuilder.method(method, body).build(), bodyHandler);
    }

    private static HttpRequest.BodyPublisher jsonBody(JsonNode body) throws Exception {
        return HttpRequest.BodyPublishers.ofString(body == null ? "" : mapper.writeValueAsString(body));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String quote(String value) {
        return value.replace("\\", "_").replace("\"", "_").replace("\r", "_").replace("\n", "_");
    }

    private static void writeAscii(ByteArrayOutputStream output, String value) throws IOException {
        output.write(value.getBytes(StandardCharsets.UTF_8));
    }

    public record PathMultipartFile(String fieldName, String filename, String contentType, Path path) {
        public PathMultipartFile {
            path = path.toAbsolutePath().normalize();
        }
    }

    public static final class RestResponse {
        private final int statusCode;
        private final Map<String, List<String>> headers;
        private final byte[] body;

        private RestResponse(int statusCode, Map<String, List<String>> headers, byte[] body) {
            this.statusCode = statusCode;
            this.headers = headers.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                    entry -> entry.getKey().toLowerCase(java.util.Locale.ROOT),
                    entry -> List.copyOf(entry.getValue())));
            this.body = body.clone();
        }

        public int statusCode() { return statusCode; }
        public Map<String, List<String>> headers() { return headers; }
        public String header(String name) {
            List<String> values = headers.get(name.toLowerCase(java.util.Locale.ROOT));
            return values == null || values.isEmpty() ? null : values.get(0);
        }
        public String mediaType() { return header("content-type"); }
        public byte[] body() { return body.clone(); }
        public String text() { return new String(body, StandardCharsets.UTF_8); }
        public JsonNode json() throws Exception { return mapper.readTree(body); }

        public RestResponse requireSuccess() {
            if (statusCode < 200 || statusCode >= 300) {
                throw new RestException(statusCode, text(), headers);
            }
            return this;
        }
    }

    public record MultipartFile(String fieldName, String filename, String contentType, byte[] content) {
        public MultipartFile {
            content = content.clone();
        }

        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    public static class RestException extends RuntimeException {
        private static final String ERROR_CODE_HEADER = "x-taiyiflow-error-code";

        private final int statusCode;
        private final JsonNode detail;
        private final String errorCode;

        public RestException(int statusCode, String body) {
            this(statusCode, body, null);
        }

        public RestException(int statusCode, String body, Map<String, List<String>> headers) {
            super("REST error " + statusCode);
            this.statusCode = statusCode;
            this.detail = parseDetail(body);
            this.errorCode = header(headers, ERROR_CODE_HEADER);
        }

        public int getStatusCode() {
            return statusCode;
        }

        /** Machine-readable refusal code from the X-TaiyiFlow-Error-Code response header, or null. */
        public String getErrorCode() {
            return errorCode;
        }

        private static String header(Map<String, List<String>> headers, String name) {
            if (headers == null) {
                return null;
            }
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (!entry.getKey().toLowerCase(java.util.Locale.ROOT).equals(name)
                        || entry.getValue() == null) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    if (value != null && !value.isBlank()) {
                        return value.trim();
                    }
                }
            }
            return null;
        }

        /** Structured backend detail; never requires matching localized response text. */
        public JsonNode getDetail() {
            return detail == null ? null : detail.deepCopy();
        }

        public String getDetailCode() {
            if (detail == null) {
                return null;
            }
            if (detail.isTextual()) {
                return detail.asText();
            }
            JsonNode code = detail.get("code");
            if (code == null) {
                code = detail.get("detail");
            }
            return code != null && code.isTextual() ? code.asText() : null;
        }

        private static JsonNode parseDetail(String body) {
            if (body == null || body.isBlank()) {
                return null;
            }
            try {
                JsonNode parsed = mapper.readTree(body);
                return parsed != null && parsed.has("detail") ? parsed.get("detail") : parsed;
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
