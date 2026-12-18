package io.taiyiflow.sdk.worker.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.transport.rest.RestClient;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * Authentication for a digital worker. Only access tokens are exposed to callers.
 */
public abstract class WorkerAuth {

    private static final Duration AUTHENTICATION_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Principal credential prefix, mirrored from backend AGENT_PRINCIPAL_TOKEN_PREFIX
     * (services/database/models/agent_app/utils.py). Compared case-insensitively,
     * matching the backend's lowercase normalization.
     */
    public static final String PRINCIPAL_CREDENTIAL_PREFIX = "tyac-";

    /**
     * Independent header carrying the tyac- principal credential alongside the gateway
     * Bearer credential. Backend consumption point: auth/utils.py extract_principal_credential
     * (C-4① verified against the real gateway, 17/17 PASS). Never travels in the URL query.
     */
    public static final String PRINCIPAL_CREDENTIAL_HEADER = "X-Taiyi-Principal-Credential";

    /** Why a deploy ticket was refused; the only way forward is exporting the deploy configuration again. */
    public static final String BOOTSTRAP_REJECTED_DETAIL = "部署票据无效或已过期，请在桌面端重新导出部署配置";
    /** A ticket-bootstrapped worker has no usable ticket any more once its own token is rejected. */
    public static final String STORED_CREDENTIAL_REJECTED_DETAIL = "助理登录凭证已失效，请在桌面端重新导出部署配置";

    private final Object refreshMonitor = new Object();
    private volatile long generation;
    private RefreshOutcome lastRefresh;

    protected WorkerAuth() {
    }

    public static WorkerAuth apiKey(String apiKey) {
        return new StaticWorkerAuth(requireToken(apiKey, "apiKey"));
    }

    public static WorkerAuth jwt(String jwt) {
        return new StaticWorkerAuth(requireToken(jwt, "jwt"));
    }

    /** Lifetime of a self-signed gateway token; the same as the backend's own gateway tokens. */
    static final long PRIVATE_KEY_JWT_LIFETIME_SECONDS = 300;
    /** A token with less than this left is re-signed on use so it cannot expire in flight. */
    static final long PRIVATE_KEY_JWT_REFRESH_MARGIN_SECONDS = 60;
    private static final String PRIVATE_KEY_ERROR =
            "Invalid private key for rs256_private_key: expected an RSA private key in PEM form";

    /**
     * Signs short-lived RS256 gateway tokens with an RSA private key, the same claims as the
     * gateway's ApiHelper tokens ({@code iss} = the application token, {@code exp}). The token
     * is signed once and reused; it is re-signed on use when its remaining lifetime falls below
     * {@link #PRIVATE_KEY_JWT_REFRESH_MARGIN_SECONDS}, and immediately after a 401.
     *
     * @param privateKey PKCS#8 or PKCS#1 PEM, a PEM with literal {@code \n} line breaks, or the
     *                   bare base64 body of a PKCS#8 key
     */
    public static WorkerAuth rs256PrivateKey(String token, String privateKey) {
        return new PrivateKeyWorkerAuth(requireToken(token, "token"), PrivateKeyWorkerAuth.parsePrivateKey(privateKey));
    }

    public static WorkerAuth persistentToken(String persistentToken, String deviceId, CredentialStore store) {
        return new PersistentWorkerAuth(persistentToken, deviceId, Objects.requireNonNull(store, "store"), null);
    }

    /**
     * Bootstraps from a one-time deploy ticket: the worker trades it for a persistent token of its own
     * and keeps that in the store. A stored credential wins over the ticket, so the ticket is only
     * used on first start. The device ID falls back to a generated one.
     */
    public static WorkerAuth ssoTicket(String ticket, CredentialStore store, String deviceId) {
        return new PersistentWorkerAuth(null, deviceId, Objects.requireNonNull(store, "store"),
                isBlank(ticket) ? null : ticket);
    }

    /**
     * Overlays a tyac- principal credential on this gateway credential (PN-B, decision D5).
     * The gateway credential keeps travelling in {@code Authorization: Bearer}; the tyac-
     * credential travels in the independent {@link #PRINCIPAL_CREDENTIAL_HEADER} header,
     * which the gateway passes through and the backend consumes ahead of the gateway
     * identity. This is NOT a fourth auth form: authentication/refresh semantics of the
     * underlying form are unchanged. The credential is static — issuance/reset is an
     * administrative operation outside the SDK surface (D1=A: injected via environment
     * variables or an encrypted secret store only, never inline in worker.yml).
     */
    public final WorkerAuth withPrincipalCredential(String credential) {
        requirePrincipalCredential(credential);
        return new PrincipalCredentialOverlay(this, credential);
    }

    /** The overlaid tyac- credential, or null when this auth carries none. Never log this value. */
    public String principalCredential() {
        return null;
    }

    /**
     * Whether the underlying gateway credential is a human account (persistentToken form).
     * apiKey/jwt resolve to service accounts at the gateway (auth/utils.py:210/219).
     * Used by the worker to pick the collaboration client-type default (PN-B, D4).
     */
    public boolean humanAccount() {
        return false;
    }

    /**
     * Credential headers derived from this auth (currently the principal credential header).
     * Callers merge these into REST/WS credential headers; explicit caller headers win.
     */
    public final Map<String, String> principalCredentialHeaders() {
        String credential = principalCredential();
        return credential == null ? Map.of() : Map.of(PRINCIPAL_CREDENTIAL_HEADER, credential);
    }

    private static void requirePrincipalCredential(String credential) {
        if (credential == null || credential.isBlank()) {
            throw new IllegalArgumentException("principal credential must not be blank");
        }
        if (!credential.regionMatches(true, 0, PRINCIPAL_CREDENTIAL_PREFIX, 0, PRINCIPAL_CREDENTIAL_PREFIX.length())
                || credential.length() <= PRINCIPAL_CREDENTIAL_PREFIX.length()) {
            // Sanitized: never echo credential material into exception messages.
            throw new IllegalArgumentException(
                    "principal credential must start with the " + PRINCIPAL_CREDENTIAL_PREFIX + " prefix");
        }
    }

    /**
     * Authenticates against the supplied platform base URL.
     */
    public void authenticate(String baseUrl) throws Exception {
        authenticate(baseUrl, null);
    }

    /**
     * Authenticates with an optional credential-exchange base URL
     * (D-AUTH-BASE, decision A). The persistentToken SSO exchange
     * ({@code /sso/salt} → {@code /sso}) calls the routes under the xeai
     * service, NOT under the business channel ({@code /taiyi/composer});
     * mirroring Electron ({@code 服务器根地址 + /xeai}). When
     * {@code authBaseUrl} is non-blank it must be the xeai service's own URL
     * (ending with {@code /xeai}), however deep a parent path it is mounted
     * under, and is used for the initial exchange and all subsequent 401
     * refreshes; otherwise xeai is assumed at the origin of the business
     * {@code baseUrl}. Static apiKey/jwt forms ignore {@code authBaseUrl} —
     * they never exchange.
     */
    public void authenticate(String baseUrl, String authBaseUrl) throws Exception {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        String exchangeBase = authBaseUrl == null || authBaseUrl.isBlank()
                ? defaultAuthBaseUrl(baseUrl)
                : authBaseUrl;
        if (!supportsRefresh()) {
            doAuthenticate(exchangeBase);
            return;
        }
        synchronized (refreshMonitor) {
            try {
                doAuthenticate(exchangeBase);
            } finally {
                generation++;
                lastRefresh = null;
            }
        }
    }

    public abstract String accessToken();

    public long generation() {
        return generation;
    }

    /**
     * Refreshes once for an observed generation. Callers holding an older generation
     * reuse the completed refresh instead of issuing another exchange.
     */
    public boolean refreshAfterUnauthorized(long observedGeneration) throws Exception {
        if (!supportsRefresh()) {
            return false;
        }
        synchronized (refreshMonitor) {
            if (observedGeneration != generation) {
                RefreshOutcome completed = lastRefresh;
                if (completed != null && completed.sourceGeneration == observedGeneration) {
                    if (completed.failure != null) {
                        throw completed.failure;
                    }
                    return completed.refreshed;
                }
                return accessToken() != null;
            }
            try {
                boolean refreshed = doRefresh();
                lastRefresh = new RefreshOutcome(observedGeneration, refreshed, null);
                generation++;
                return refreshed;
            } catch (Exception exception) {
                lastRefresh = new RefreshOutcome(observedGeneration, false, exception);
                generation++;
                throw exception;
            }
        }
    }

    public String deviceId() {
        return null;
    }

    /**
     * Executes an operation, retrying it once only when a 401 causes a refresh
     * (or joins a refresh already completed for the same generation).
     */
    public <T> T executeWithRetry(Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation, "operation");
        long observedGeneration = generation();
        try {
            return operation.call();
        } catch (RestClient.RestException exception) {
            if (exception.getStatusCode() != 401 || !refreshAfterUnauthorized(observedGeneration)) {
                throw exception;
            }
            return operation.call();
        }
    }

    protected abstract void doAuthenticate(String baseUrl) throws Exception;

    protected abstract boolean doRefresh() throws Exception;

    protected abstract boolean supportsRefresh();

    private static String requireToken(String token, String name) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return token;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Unset authBaseUrl means the xeai service sits at the origin of the business base URL. */
    private static String defaultAuthBaseUrl(String baseUrl) {
        URI base = URI.create(baseUrl);
        return base.getScheme() + "://" + base.getRawAuthority() + "/xeai";
    }

    /**
     * Dual-credential overlay (PN-B): delegates every authentication/refresh behavior to the
     * underlying gateway credential and only adds the static tyac- principal credential.
     * Generation tracking delegates too, so executeWithRetry's 401-refresh coordination keeps
     * observing the underlying auth's generation.
     */
    private static final class PrincipalCredentialOverlay extends WorkerAuth {
        private final WorkerAuth delegate;
        private final String credential;

        private PrincipalCredentialOverlay(WorkerAuth delegate, String credential) {
            this.delegate = delegate;
            this.credential = credential;
        }

        @Override
        public String accessToken() {
            return delegate.accessToken();
        }

        @Override
        public String deviceId() {
            return delegate.deviceId();
        }

        @Override
        public String principalCredential() {
            return credential;
        }

        @Override
        public boolean humanAccount() {
            return delegate.humanAccount();
        }

        @Override
        public void authenticate(String baseUrl) throws Exception {
            delegate.authenticate(baseUrl);
        }

        @Override
        public void authenticate(String baseUrl, String authBaseUrl) throws Exception {
            delegate.authenticate(baseUrl, authBaseUrl);
        }

        @Override
        public long generation() {
            return delegate.generation();
        }

        @Override
        public boolean refreshAfterUnauthorized(long observedGeneration) throws Exception {
            return delegate.refreshAfterUnauthorized(observedGeneration);
        }

        @Override
        public <T> T executeWithRetry(Callable<T> operation) throws Exception {
            return delegate.executeWithRetry(operation);
        }

        @Override
        protected void doAuthenticate(String baseUrl) throws Exception {
            throw new UnsupportedOperationException("overlay delegates authenticate");
        }

        @Override
        protected boolean doRefresh() {
            throw new UnsupportedOperationException("overlay delegates refresh");
        }

        @Override
        protected boolean supportsRefresh() {
            return false;
        }
    }

    private static final class PrivateKeyWorkerAuth extends WorkerAuth {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final Object signLock = new Object();
        private final String token;
        private final RSAPrivateKey key;
        private volatile String accessToken;
        private volatile long expiresAt;
        private LongSupplier clock = () -> Instant.now().getEpochSecond();

        private PrivateKeyWorkerAuth(String token, RSAPrivateKey key) {
            this.token = token;
            this.key = key;
        }

        @Override
        public String accessToken() {
            synchronized (signLock) {
                if (accessToken == null
                        || expiresAt - clock.getAsLong() < PRIVATE_KEY_JWT_REFRESH_MARGIN_SECONDS) {
                    accessToken = sign();
                }
                return accessToken;
            }
        }

        @Override
        protected void doAuthenticate(String baseUrl) {
            accessToken();
        }

        @Override
        protected boolean doRefresh() {
            synchronized (signLock) {
                accessToken = sign();
            }
            return true;
        }

        @Override
        protected boolean supportsRefresh() {
            return true;
        }

        private String sign() {
            long now = clock.getAsLong();
            String header = base64Url("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload;
            try {
                payload = base64Url(JSON.writeValueAsBytes(Map.of(
                        "iss", token, "exp", now + PRIVATE_KEY_JWT_LIFETIME_SECONDS)));
            } catch (IOException exception) {
                throw new IllegalStateException("Unable to serialize the worker token claims");
            }
            String input = header + "." + payload;
            try {
                Signature signature = Signature.getInstance("SHA256withRSA");
                signature.initSign(key);
                signature.update(input.getBytes(StandardCharsets.US_ASCII));
                byte[] signed = signature.sign();
                expiresAt = now + PRIVATE_KEY_JWT_LIFETIME_SECONDS;
                return input + "." + base64Url(signed);
            } catch (GeneralSecurityException exception) {
                throw new IllegalStateException("Unable to sign the worker token", exception);
            }
        }

        private static String base64Url(byte[] value) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
        }

        private static RSAPrivateKey parsePrivateKey(String value) {
            String text = value == null ? "" : value.replace("\\n", "\n").trim();
            if (!text.isEmpty() && !text.contains("-----BEGIN")) {
                text = "-----BEGIN PRIVATE KEY-----\n" + text + "\n-----END PRIVATE KEY-----";
            }
            boolean pkcs1 = text.contains("-----BEGIN RSA PRIVATE KEY-----");
            int begin = text.indexOf("-----");
            int headerEnd = begin < 0 ? -1 : text.indexOf("-----", begin + 5);
            int end = headerEnd < 0 ? -1 : text.indexOf("-----", headerEnd + 5);
            String body = begin < 0 || end < 0 ? "" : text.substring(headerEnd + 5, end);
            try {
                byte[] der = Base64.getMimeDecoder().decode(body);
                if (pkcs1) {
                    der = wrapPkcs1(der);
                }
                return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (IllegalArgumentException | java.security.spec.InvalidKeySpecException
                    | NoSuchAlgorithmException | ClassCastException exception) {
                // Sanitized: the key material never reaches the message.
                throw new IllegalArgumentException(PRIVATE_KEY_ERROR);
            }
        }

        /** Wraps a PKCS#1 RSAPrivateKey in the PKCS#8 structure Java's KeyFactory needs. */
        private static byte[] wrapPkcs1(byte[] pkcs1) {
            int contentLength = pkcs1.length + 22;
            if (contentLength > 0xFFFF) {
                throw new IllegalArgumentException(PRIVATE_KEY_ERROR);
            }
            byte[] out = new byte[contentLength + 4];
            int index = 0;
            out[index++] = 0x30;
            out[index++] = (byte) 0x82;
            out[index++] = (byte) (contentLength >>> 8);
            out[index++] = (byte) contentLength;
            out[index++] = 0x02;
            out[index++] = 0x01;
            out[index++] = 0x00;
            out[index++] = 0x30;
            out[index++] = 0x0d;
            out[index++] = 0x06;
            out[index++] = 0x09;
            for (byte b : new byte[] {0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01}) {
                out[index++] = b;
            }
            out[index++] = 0x05;
            out[index++] = 0x00;
            out[index++] = 0x04;
            out[index++] = (byte) 0x82;
            out[index++] = (byte) (pkcs1.length >>> 8);
            out[index++] = (byte) pkcs1.length;
            System.arraycopy(pkcs1, 0, out, index, pkcs1.length);
            return out;
        }
    }

    private static final class StaticWorkerAuth extends WorkerAuth {
        private final String token;

        private StaticWorkerAuth(String token) {
            this.token = token;
        }

        @Override
        public String accessToken() {
            return token;
        }

        @Override
        protected void doAuthenticate(String baseUrl) {
            // Static API keys and JWTs do not require an exchange.
        }

        @Override
        protected boolean doRefresh() {
            return false;
        }

        @Override
        protected boolean supportsRefresh() {
            return false;
        }
    }

    private static final class PersistentWorkerAuth extends WorkerAuth {
        private final CredentialStore store;
        private volatile String persistentToken;
        private volatile String deviceId;
        private volatile String accessToken;
        private volatile String baseUrl;
        /** The one-time deploy ticket, held only until it has been traded for a persistent token. */
        private final String bootstrapTicket;

        private PersistentWorkerAuth(String persistentToken, String deviceId, CredentialStore store,
                String bootstrapTicket) {
            this.store = store;
            this.bootstrapTicket = bootstrapTicket;
            this.deviceId = isBlank(deviceId) ? null : deviceId;
            if (bootstrapTicket == null) {
                this.persistentToken = isBlank(persistentToken) ? null : persistentToken;
                if (this.persistentToken == null) {
                    loadStoredCredentials(false);
                }
                return;
            }
            loadStoredCredentials(true);
            if (this.deviceId == null) {
                this.deviceId = UUID.randomUUID().toString().replace("-", "");
            }
        }

        private void loadStoredCredentials(boolean storedDeviceWins) {
            final PersistentCredentials stored;
            try {
                stored = store.load();
            } catch (Exception exception) {
                throw new IllegalStateException("Unable to load stored worker credentials");
            }
            if (stored == null) {
                return;
            }
            persistentToken = isBlank(stored.getPersistentToken()) ? null : stored.getPersistentToken();
            if ((deviceId == null || storedDeviceWins) && !isBlank(stored.getDeviceId())) {
                deviceId = stored.getDeviceId();
            }
            accessToken = isBlank(stored.getAccessToken()) ? null : stored.getAccessToken();
        }

        @Override
        public String accessToken() {
            return accessToken;
        }

        @Override
        public String deviceId() {
            return deviceId;
        }

        @Override
        public boolean humanAccount() {
            return true;
        }

        @Override
        protected void doAuthenticate(String baseUrl) throws Exception {
            this.baseUrl = baseUrl;
            exchange();
        }

        @Override
        protected boolean doRefresh() throws Exception {
            exchange();
            return true;
        }

        @Override
        protected boolean supportsRefresh() {
            return true;
        }

        private void exchange() throws Exception {
            String currentPersistentToken = persistentToken;
            String currentDeviceId = deviceId;
            String currentBaseUrl = baseUrl;
            if (isBlank(currentDeviceId)) {
                throw new IllegalStateException("Persistent token and deviceId are required");
            }
            if (isBlank(currentBaseUrl)) {
                throw new IllegalStateException("authenticate must be called before refreshing credentials");
            }
            if (isBlank(currentPersistentToken)) {
                if (bootstrapTicket == null) {
                    throw new AuthenticationFailureException("A deploy ticket or stored credentials are required");
                }
                bootstrap();
                return;
            }

            try {
                RestClient client = new RestClient(currentBaseUrl, null, AUTHENTICATION_TIMEOUT);
                String saltPath = RestClient.appendQuery("/sso/salt",
                        Map.of("persistent_token", currentPersistentToken));
                JsonNode saltData = successfulData(client.get(saltPath));
                String ticket = requiredText(saltData, "ticket");
                String value = requiredText(saltData, "value");
                String sign = sign(currentDeviceId, value);

                Map<String, String> form = new LinkedHashMap<>();
                form.put("persistent_token", currentPersistentToken);
                form.put("salt_ticket", ticket);
                form.put("sign", sign);
                form.put("alg", "SHA-256");
                JsonNode tokenData = successfulData(client.postForm("/sso", form));
                String newAccessToken = requiredText(tokenData, "access_token");
                String rotatedPersistentToken = tokenData.path("persistent_token").isTextual()
                        && !tokenData.path("persistent_token").asText().isBlank()
                        ? tokenData.path("persistent_token").asText()
                        : currentPersistentToken;

                PersistentCredentials updated = new PersistentCredentials(
                        rotatedPersistentToken, currentDeviceId, newAccessToken);
                store.save(updated);
                persistentToken = rotatedPersistentToken;
                accessToken = newAccessToken;
            } catch (RestClient.RestException exception) {
                int status = exception.getStatusCode();
                if (isDefinitiveRejection(status)) {
                    clearAfterRejection();
                    throw new AuthenticationFailureException(rejectedDetail()
                            + rejectionSuffix(rejectionReason(status, exception.getDetail()), currentPersistentToken));
                }
                throw new AuthenticationFailureException(
                        "Credential exchange failed (HTTP " + status + ")");
            } catch (RejectedException exception) {
                clearAfterRejection();
                throw new AuthenticationFailureException(rejectedDetail()
                        + rejectionSuffix(exception.reason, currentPersistentToken));
            } catch (Exception exception) {
                if (exception instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new AuthenticationFailureException("Persistent credential exchange failed");
            }
        }

        /** A ticket-bootstrapped worker cannot fall back to its ticket, so it must say to export again. */
        private String rejectedDetail() {
            return bootstrapTicket == null
                    ? "Persistent credentials were rejected"
                    : STORED_CREDENTIAL_REJECTED_DETAIL;
        }

        /**
         * Trades the one-time deploy ticket for a session token and then for a persistent token of
         * this worker's own, and stores it. A rejected ticket leaves the store untouched.
         */
        private void bootstrap() throws Exception {
            String ticket = bootstrapTicket;
            String currentDeviceId = deviceId;
            String currentBaseUrl = baseUrl;
            try {
                RestClient client = new RestClient(currentBaseUrl, null, AUTHENTICATION_TIMEOUT);
                JsonNode sessionData = successfulData(client.postForm("/sso",
                        Map.of("websso_token", ticket)));
                String sessionToken = requiredText(sessionData, "access_token");
                RestClient sessionClient = new RestClient(currentBaseUrl, sessionToken, AUTHENTICATION_TIMEOUT);
                JsonNode issued = successfulData(sessionClient.postForm("/logged/persistent_token",
                        Map.of("device_id", currentDeviceId)));
                String issuedPersistentToken = requiredText(issued, "ticket");
                store.save(new PersistentCredentials(issuedPersistentToken, currentDeviceId, sessionToken));
                persistentToken = issuedPersistentToken;
                accessToken = sessionToken;
            } catch (RestClient.RestException exception) {
                int status = exception.getStatusCode();
                if (isDefinitiveRejection(status)) {
                    throw new AuthenticationFailureException(BOOTSTRAP_REJECTED_DETAIL
                            + rejectionSuffix(rejectionReason(status, exception.getDetail()), ticket));
                }
                throw new AuthenticationFailureException("SSO ticket exchange failed (HTTP " + status + ")");
            } catch (RejectedException exception) {
                throw new AuthenticationFailureException(BOOTSTRAP_REJECTED_DETAIL
                        + rejectionSuffix(exception.reason, ticket));
            } catch (Exception exception) {
                if (exception instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new AuthenticationFailureException("SSO ticket exchange failed");
            }
        }

        private static JsonNode successfulData(JsonNode response) throws Exception {
            if (response == null || !response.path("code").isIntegralNumber()
                    || response.path("code").asInt() != 0) {
                throw new RejectedException(rejectionReason(-1, response));
            }
            JsonNode data = response.get("data");
            if (data == null || !data.isObject()) {
                throw new IOException("Authentication response did not contain data");
            }
            return data;
        }

        private static String requiredText(JsonNode data, String field) throws IOException {
            JsonNode value = data.get(field);
            if (value == null || !value.isTextual() || value.asText().isBlank()) {
                throw new IOException("Authentication response was incomplete");
            }
            return value.asText();
        }

        private static String sign(String deviceId, String value) throws NoSuchAlgorithmException {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] signature = digest.digest((deviceId + value).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature);
        }

        private static boolean isDefinitiveRejection(int status) {
            return status == 400 || status == 401 || status == 403 || status == 410;
        }

        private void clearAfterRejection() throws AuthenticationFailureException {
            persistentToken = null;
            accessToken = null;
            try {
                store.clear();
            } catch (Exception exception) {
                throw new AuthenticationFailureException("Unable to clear rejected worker credentials");
            }
        }
    }

    private static final class RefreshOutcome {
        private final long sourceGeneration;
        private final boolean refreshed;
        private final Exception failure;

        private RefreshOutcome(long sourceGeneration, boolean refreshed, Exception failure) {
            this.sourceGeneration = sourceGeneration;
            this.refreshed = refreshed;
            this.failure = failure;
        }
    }

    private static final class RejectedException extends Exception {
        private final String reason;

        private RejectedException(String reason) {
            this.reason = reason;
        }
    }

    /**
     * The upstream status, code and message behind a rejection (status &lt; 0 when only the
     * envelope is known); never the request itself.
     */
    private static String rejectionReason(int status, JsonNode detail) {
        StringBuilder reason = new StringBuilder();
        if (status >= 0) {
            reason.append("HTTP ").append(status);
        }
        if (detail != null && detail.isObject()) {
            JsonNode code = detail.get("code");
            if (code != null && !code.isNull() && code.asInt(-1) != 0) {
                if (reason.length() > 0) {
                    reason.append("，");
                }
                reason.append("code=").append(code.asText());
            }
            String message = rejectionMessage(detail);
            if (!message.isEmpty()) {
                if (reason.length() > 0) {
                    reason.append("，");
                }
                reason.append(message);
            }
        }
        return reason.toString();
    }

    private static String rejectionMessage(JsonNode detail) {
        for (String field : new String[] {"msg", "message", "data"}) {
            JsonNode value = detail.get(field);
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                String message = value.asText().trim().replaceAll("\\s+", " ");
                return message.length() > 200 ? message.substring(0, 200) : message;
            }
        }
        return "";
    }

    private static String rejectionSuffix(String reason, String secret) {
        // xeai may echo the ticket in its message; keep it out of logs and conversations
        String detail = secret == null || secret.isEmpty() ? reason : reason.replace(secret, "***");
        return detail.isEmpty() ? "" : "（拒绝原因：" + detail + "）";
    }

    /** An authentication failure whose message never contains credential material. */
    public static final class AuthenticationFailureException extends IOException {
        public AuthenticationFailureException(String message) {
            super(message);
        }
    }
}
