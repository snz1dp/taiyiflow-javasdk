package io.taiyiflow.sdk.worker.auth;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerAuthTest {
    private static final String INITIAL_PERSISTENT_TOKEN = "persistent-/+?=初始";
    private static final String ROTATED_PERSISTENT_TOKEN = "rotated-persistent-token";

    private HttpServer server;
    private String baseUrl;
    private MemoryCredentialStore store;
    private AtomicInteger ssoCalls;
    private AtomicInteger httpStatus;
    private AtomicBoolean rotate;
    private AtomicReference<String> saltQuery;
    private AtomicReference<Map<String, String>> ssoForm;

    @BeforeEach
    void startServer() throws Exception {
        ssoCalls = new AtomicInteger();
        httpStatus = new AtomicInteger(200);
        rotate = new AtomicBoolean(true);
        saltQuery = new AtomicReference<>();
        ssoForm = new AtomicReference<>();
        store = new MemoryCredentialStore();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/xeai/sso/salt", exchange -> {
            saltQuery.set(exchange.getRequestURI().getRawQuery());
            respond(exchange, 200, "{\"code\":0,\"message\":\"ok\",\"data\":{"
                    + "\"ticket\":\"salt-ticket\",\"value\":\"salt-value\"}}");
        });
        server.createContext("/xeai/sso", exchange -> {
            int call = ssoCalls.incrementAndGet();
            ssoForm.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            int status = httpStatus.get();
            if (status != 200) {
                respond(exchange, status, "{\"message\":\"" + INITIAL_PERSISTENT_TOKEN + "\"}");
                return;
            }
            String persistentField = rotate.getAndSet(false)
                    ? ",\"persistent_token\":\"" + ROTATED_PERSISTENT_TOKEN + "\""
                    : "";
            respond(exchange, 200, "{\"code\":0,\"message\":\"ok\",\"data\":{"
                    + "\"access_token\":\"access-" + call + "\"" + persistentField + "}}");
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void exchangesSaltAndSignatureAndRotatesPersistentToken() throws Exception {
        WorkerAuth auth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);

        auth.authenticate(baseUrl);

        assertEquals("access-1", auth.accessToken());
        assertEquals("device-1", auth.deviceId());
        assertEquals(INITIAL_PERSISTENT_TOKEN, decodeQuery(saltQuery.get()).get("persistent_token"));
        Map<String, String> form = ssoForm.get();
        assertEquals(INITIAL_PERSISTENT_TOKEN, form.get("persistent_token"));
        assertEquals("salt-ticket", form.get("salt_ticket"));
        assertEquals("SHA-256", form.get("alg"));
        assertEquals(expectedSign("device-1", "salt-value"), form.get("sign"));
        assertEquals(ROTATED_PERSISTENT_TOKEN, store.credentials.getPersistentToken());

        long oldGeneration = auth.generation();
        assertTrue(auth.refreshAfterUnauthorized(oldGeneration));

        assertEquals("access-2", auth.accessToken());
        assertEquals(ROTATED_PERSISTENT_TOKEN, store.credentials.getPersistentToken(),
                "An omitted replacement token retains the rotated token");
        assertEquals(2, ssoCalls.get());
        assertTrue(auth.refreshAfterUnauthorized(oldGeneration));
        assertEquals(2, ssoCalls.get(), "An old generation must not exchange again");
    }

    @Test
    void concurrentUnauthorizedUsesOneExchangeAndAtMostOneRetry() throws Exception {
        WorkerAuth auth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);
        auth.authenticate(baseUrl);
        int workers = 8;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch release = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        List<AtomicInteger> attempts = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) {
                AtomicInteger attempt = new AtomicInteger();
                attempts.add(attempt);
                futures.add(executor.submit(() -> auth.executeWithRetry(() -> {
                    String token = auth.accessToken();
                    if (attempt.incrementAndGet() == 1) {
                        ready.countDown();
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    }
                    if ("access-1".equals(token)) {
                        throw new RestClient.RestException(401, "unauthorized");
                    }
                    return token;
                })));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (Future<String> future : futures) {
                assertEquals("access-2", future.get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(2, ssoCalls.get(), "Initial authentication plus one shared refresh");
        for (AtomicInteger attempt : attempts) {
            assertTrue(attempt.get() <= 2);
        }
    }

    @Test
    void serverAndNetworkFailuresPreserveCredentialsButRejectionClearsThem() throws Exception {
        WorkerAuth auth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);
        auth.authenticate(baseUrl);
        String accessToken = auth.accessToken();

        httpStatus.set(503);
        Exception unavailable = assertThrows(Exception.class,
                () -> auth.refreshAfterUnauthorized(auth.generation()));
        assertEquals(accessToken, auth.accessToken());
        assertNotNull(store.credentials);
        assertSanitized(unavailable);

        httpStatus.set(401);
        Exception rejected = assertThrows(Exception.class,
                () -> auth.refreshAfterUnauthorized(auth.generation()));
        assertNull(auth.accessToken());
        assertNull(store.credentials);
        assertEquals(1, store.clearCalls.get());
        assertSanitized(rejected);

        httpStatus.set(200);
        WorkerAuth networkAuth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);
        networkAuth.authenticate(baseUrl);
        String networkAccessToken = networkAuth.accessToken();
        server.stop(0);
        Exception network = assertThrows(Exception.class,
                () -> networkAuth.refreshAfterUnauthorized(networkAuth.generation()));
        assertEquals(networkAccessToken, networkAuth.accessToken());
        assertNotNull(store.credentials);
        assertSanitized(network);
    }

    @Test
    void emptyPersistentTokenLoadsStoredCredentials() throws Exception {
        store.credentials = new PersistentCredentials(INITIAL_PERSISTENT_TOKEN, "stored-device", "old-access");
        WorkerAuth auth = WorkerAuth.persistentToken("", "", store);

        assertEquals("old-access", auth.accessToken());
        auth.authenticate(baseUrl);

        assertEquals("stored-device", auth.deviceId());
        assertEquals("access-1", auth.accessToken());
        assertEquals("stored-device", store.credentials.getDeviceId());
    }

    @Test
    void staticAuthenticationNeverRefreshesOrRetries() throws Exception {
        WorkerAuth auth = WorkerAuth.apiKey("static-api-key");
        AtomicInteger attempts = new AtomicInteger();

        assertFalse(auth.refreshAfterUnauthorized(auth.generation()));
        assertNull(auth.deviceId());
        assertThrows(RestClient.RestException.class, () -> auth.executeWithRetry(() -> {
            attempts.incrementAndGet();
            throw new RestClient.RestException(401, "unauthorized");
        }));
        assertEquals(1, attempts.get());
        assertEquals("static-api-key", auth.accessToken());
    }

    @Test
    void principalCredentialOverlayValidatesPrefixWithoutEchoingMaterial() {
        String badCredential = "sk-not-a-principal-credential";
        IllegalArgumentException wrongPrefix = assertThrows(IllegalArgumentException.class,
                () -> WorkerAuth.apiKey("key").withPrincipalCredential(badCredential));
        assertFalse(wrongPrefix.getMessage().contains(badCredential));
        assertTrue(wrongPrefix.getMessage().contains("tyac-"));

        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                () -> WorkerAuth.apiKey("key").withPrincipalCredential(" "));
        assertFalse(blank.getMessage().contains("tyac-secret"));
        assertThrows(IllegalArgumentException.class,
                () -> WorkerAuth.apiKey("key").withPrincipalCredential("tyac-"));
        assertThrows(IllegalArgumentException.class,
                () -> WorkerAuth.apiKey("key").withPrincipalCredential(null));
    }

    @Test
    void principalCredentialOverlayKeepsGatewayAuthSemantics() throws Exception {
        String credential = "tyac-secret-material";
        WorkerAuth overlay = WorkerAuth.apiKey("static-api-key").withPrincipalCredential(credential);

        assertEquals("static-api-key", overlay.accessToken());
        assertEquals(credential, overlay.principalCredential());
        assertEquals(Map.of("X-Taiyi-Principal-Credential", credential), overlay.principalCredentialHeaders());
        assertFalse(overlay.humanAccount());
        assertNull(overlay.deviceId());
        // Static gateway form: no refresh, no retry — identical to the bare form.
        assertFalse(overlay.refreshAfterUnauthorized(overlay.generation()));
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(RestClient.RestException.class, () -> overlay.executeWithRetry(() -> {
            attempts.incrementAndGet();
            throw new RestClient.RestException(401, "unauthorized");
        }));
        assertEquals(1, attempts.get());
        // toString must not leak credential material.
        assertFalse(overlay.toString().contains(credential));
    }

    @Test
    void principalCredentialOverlayDelegatesPersistentRefreshAndGeneration() throws Exception {
        String credential = "tyac-secret-material";
        WorkerAuth overlay = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store)
                .withPrincipalCredential(credential);

        overlay.authenticate(baseUrl);
        assertEquals("access-1", overlay.accessToken());
        assertEquals("device-1", overlay.deviceId());
        assertTrue(overlay.humanAccount());
        assertEquals(credential, overlay.principalCredential());

        long oldGeneration = overlay.generation();
        assertTrue(overlay.refreshAfterUnauthorized(oldGeneration));
        assertEquals("access-2", overlay.accessToken());
        // Generation tracking must observe the delegate, not a detached overlay counter.
        assertTrue(overlay.generation() > oldGeneration);
        assertTrue(overlay.refreshAfterUnauthorized(oldGeneration));
        assertEquals(2, ssoCalls.get(), "An old generation must not exchange again through the overlay");

        // 401 retry coordination flows through the delegate.
        AtomicInteger attempts = new AtomicInteger();
        String result = overlay.executeWithRetry(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new RestClient.RestException(401, "unauthorized");
            }
            return overlay.accessToken();
        });
        assertEquals("access-3", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void explicitAuthBaseUrlDirectsExchangeAndRefreshesAwayFromBusinessBase() throws Exception {
        // D-AUTH-BASE (decision A): a second server stands in for the gateway root
        // hosting /xeai; the business base must receive ZERO exchange traffic.
        AtomicInteger businessHits = new AtomicInteger();
        HttpServer business = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        business.createContext("/", exchange -> {
            businessHits.incrementAndGet();
            respond(exchange, 401, "{\"code\":401,\"message\":\"login required\"}");
        });
        business.start();
        try {
            String businessBase = "http://127.0.0.1:" + business.getAddress().getPort() + "/taiyi/composer";
            WorkerAuth auth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);
            auth.authenticate(businessBase, baseUrl);
            assertEquals("access-1", auth.accessToken());
            assertEquals(0, businessHits.get(), "exchange must not touch the business channel");

            // 401 refresh keeps using the explicit exchange base.
            assertTrue(auth.refreshAfterUnauthorized(auth.generation()));
            assertEquals("access-2", auth.accessToken());
            assertEquals(0, businessHits.get());
            assertEquals(2, ssoCalls.get());
        } finally {
            business.stop(0);
        }
    }

    @Test
    void blankAuthBaseUrlFallsBackToBusinessBaseUnchanged() throws Exception {
        // 缺省行为反证：不传/空白 authBaseUrl 时仍在业务 baseUrl 上换牌（直连部署零变化）。
        WorkerAuth auth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);
        auth.authenticate(baseUrl, "  ");
        assertEquals("access-1", auth.accessToken());
        assertEquals(1, ssoCalls.get());
    }

    @Test
    void staticFormsIgnoreAuthBaseUrlAndNeverExchange() throws Exception {
        WorkerAuth apiKey = WorkerAuth.apiKey("static-key");
        apiKey.authenticate("http://127.0.0.1:1/taiyi/composer", baseUrl);
        assertEquals("static-key", apiKey.accessToken());
        assertEquals(0, ssoCalls.get(), "static forms must not exchange even with an auth base");
    }

    @Test
    void principalOverlayDelegatesExplicitAuthBaseUrl() throws Exception {
        AtomicInteger businessHits = new AtomicInteger();
        HttpServer business = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        business.createContext("/", exchange -> {
            businessHits.incrementAndGet();
            respond(exchange, 401, "{\"code\":401}");
        });
        business.start();
        try {
            String businessBase = "http://127.0.0.1:" + business.getAddress().getPort() + "/taiyi/composer";
            WorkerAuth overlay = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store)
                    .withPrincipalCredential("tyac-secret-material");
            overlay.authenticate(businessBase, baseUrl);
            assertEquals("access-1", overlay.accessToken());
            assertEquals(0, businessHits.get());
            assertTrue(overlay.refreshAfterUnauthorized(overlay.generation()));
            assertEquals("access-2", overlay.accessToken());
            assertEquals(0, businessHits.get());
        } finally {
            business.stop(0);
        }
    }

    @Test
    void gatewayLoginPageShapeRefreshesOnceThroughExisting401Path() throws Exception {
        // XD-B2 (direction A): RestClient converts the gateway's 200 HTML login page into
        // a 401-semantics RestException; executeWithRetry must refresh exactly once and
        // retry — no new branch, the existing 401 coordination covers it end to end.
        AtomicInteger businessCalls = new AtomicInteger();
        HttpServer business = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        business.createContext("/", exchange -> {
            int call = businessCalls.incrementAndGet();
            if (call == 1) {
                byte[] page = "<html><title>系统登录</title></html>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html;charset=UTF-8");
                exchange.sendResponseHeaders(200, page.length);
                exchange.getResponseBody().write(page);
            } else {
                respond(exchange, 200, "{\"ok\":true}");
                return;
            }
            exchange.close();
        });
        business.start();
        try {
            String businessBase = "http://127.0.0.1:" + business.getAddress().getPort() + "/taiyi/composer";
            WorkerAuth auth = WorkerAuth.persistentToken(INITIAL_PERSISTENT_TOKEN, "device-1", store);
            auth.authenticate(businessBase, baseUrl);
            RestClient rest = new RestClient(businessBase, auth::accessToken,
                    java.time.Duration.ofSeconds(5), auth.principalCredentialHeaders());

            String result = auth.executeWithRetry(() -> rest.get("/api/v1/agents/client/principals").toString());

            assertTrue(result.contains("\"ok\":true"));
            assertEquals(2, businessCalls.get(), "one login-page failure plus one successful retry");
            assertEquals(2, ssoCalls.get(), "initial authentication plus exactly one refresh");
        } finally {
            business.stop(0);
        }
    }

    @Test
    void gatewayLoginPageShapeWithApiKeyFailsFastWithoutRetry() throws Exception {
        // 无牌可换边界：apiKey 形态遇登录页 401 语义 → 原样抛一次，零换牌零重试。
        HttpServer business = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger businessCalls = new AtomicInteger();
        business.createContext("/", exchange -> {
            businessCalls.incrementAndGet();
            byte[] page = "<html>login</html>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, page.length);
            exchange.getResponseBody().write(page);
            exchange.close();
        });
        business.start();
        try {
            String businessBase = "http://127.0.0.1:" + business.getAddress().getPort() + "/taiyi/composer";
            WorkerAuth auth = WorkerAuth.apiKey("static-api-key");
            RestClient rest = new RestClient(businessBase, auth::accessToken,
                    java.time.Duration.ofSeconds(5), Map.of());

            RestClient.RestException exception = assertThrows(RestClient.RestException.class,
                    () -> auth.executeWithRetry(() -> rest.get("/api/v1/agents/client/principals")));

            assertEquals(401, exception.getStatusCode());
            assertEquals(1, businessCalls.get(), "no retry for static credentials");
            assertEquals(0, ssoCalls.get(), "no exchange for static credentials");
            assertFalse(exception.getMessage().contains("static-api-key"));
        } finally {
            business.stop(0);
        }
    }

    @Test
    void bareAuthFormsCarryNoPrincipalCredential() {
        assertNull(WorkerAuth.apiKey("key").principalCredential());
        assertNull(WorkerAuth.jwt("jwt").principalCredential());
        assertNull(WorkerAuth.persistentToken("token", "device", store).principalCredential());
        assertTrue(WorkerAuth.apiKey("key").principalCredentialHeaders().isEmpty());
        assertFalse(WorkerAuth.apiKey("key").humanAccount());
        assertTrue(WorkerAuth.persistentToken("token", "device", store).humanAccount());
    }

    private void assertSanitized(Exception exception) {
        String message = exception.getMessage();
        assertNotNull(message);
        assertFalse(message.contains(INITIAL_PERSISTENT_TOKEN));
        assertFalse(message.contains(ROTATED_PERSISTENT_TOKEN));
        assertFalse(message.contains("access-"));
    }

    private static String expectedSign(String deviceId, String value) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest((deviceId + value).getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<String, String> decodeQuery(String query) {
        return parseForm(query);
    }

    private static Map<String, String> parseForm(String form) {
        Map<String, String> values = new HashMap<>();
        for (String pair : form.split("&")) {
            String[] parts = pair.split("=", 2);
            values.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(parts.length == 2 ? parts[1] : "", StandardCharsets.UTF_8));
        }
        return values;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static final class MemoryCredentialStore implements CredentialStore {
        private PersistentCredentials credentials;
        private final AtomicInteger clearCalls = new AtomicInteger();

        @Override
        public synchronized PersistentCredentials load() {
            return credentials;
        }

        @Override
        public synchronized void save(PersistentCredentials credentials) {
            this.credentials = credentials;
        }

        @Override
        public synchronized void clear() {
            credentials = null;
            clearCalls.incrementAndGet();
        }
    }
}
