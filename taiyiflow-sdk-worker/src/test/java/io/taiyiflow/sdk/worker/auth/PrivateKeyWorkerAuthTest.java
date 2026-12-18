package io.taiyiflow.sdk.worker.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivateKeyWorkerAuthTest {
    private static final String APP_TOKEN = "app-token-1";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void signsFiveMinuteRs256TokensWithTheApplicationTokenAsIssuer() throws Exception {
        KeyPair pair = generate();
        WorkerAuth auth = WorkerAuth.rs256PrivateKey(APP_TOKEN, pem(pair));
        auth.authenticate("https://example.test");

        String token = auth.accessToken();

        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);
        JsonNode header = JSON.readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertEquals("RS256", header.required("alg").asText());
        JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals(APP_TOKEN, claims.required("iss").asText());
        long remaining = claims.required("exp").asLong() - System.currentTimeMillis() / 1000;
        assertTrue(remaining > 0 && remaining <= WorkerAuth.PRIVATE_KEY_JWT_LIFETIME_SECONDS);
        assertEquals(2, claims.size());
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));
        // 签一次后复用
        assertEquals(token, auth.accessToken());
    }

    @Test
    void reSignsWhenLessThanAMinuteRemains() throws Exception {
        KeyPair pair = generate();
        WorkerAuth auth = WorkerAuth.rs256PrivateKey(APP_TOKEN, pem(pair));
        long now = System.currentTimeMillis() / 1000;
        freeze(auth, now);
        String before = auth.accessToken();

        // 剩余恰好一分钟：仍复用
        freeze(auth, now + WorkerAuth.PRIVATE_KEY_JWT_LIFETIME_SECONDS - WorkerAuth.PRIVATE_KEY_JWT_REFRESH_MARGIN_SECONDS);
        assertEquals(before, auth.accessToken());
        // 剩余不足一分钟：重签
        long later = now + WorkerAuth.PRIVATE_KEY_JWT_LIFETIME_SECONDS - WorkerAuth.PRIVATE_KEY_JWT_REFRESH_MARGIN_SECONDS + 1;
        freeze(auth, later);
        String after = auth.accessToken();

        assertNotEquals(before, after);
        JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(after.split("\\.")[1]));
        assertEquals(later + WorkerAuth.PRIVATE_KEY_JWT_LIFETIME_SECONDS, claims.required("exp").asLong());
        assertEquals(after, auth.accessToken());
    }

    @Test
    void reSignsOnceAndRetriesAfterA401() throws Exception {
        int threads = 8;
        WorkerAuth auth = WorkerAuth.rs256PrivateKey(APP_TOKEN, pem(generate()));
        long now = System.currentTimeMillis() / 1000;
        freeze(auth, now);
        String stale = auth.accessToken();
        // 每读一次时钟前进一秒，重签出的令牌才会不同。
        AtomicInteger ticks = new AtomicInteger();
        freeze(auth, () -> now + ticks.incrementAndGet());
        // 每个线程都拿到旧令牌后才允许抛 401：否则先完成的重签会让后来者第一次就读到新令牌。
        CountDownLatch tokensRead = new CountDownLatch(threads);
        List<String> rejected = Collections.synchronizedList(new ArrayList<>());
        List<String> accepted = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> attempts = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        String renewed;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int index = 0; index < threads; index++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return auth.executeWithRetry(() -> {
                        int attempt = attempts.merge(Thread.currentThread().getName(), 1, Integer::sum);
                        String token = auth.accessToken();
                        if (attempt == 1) {
                            tokensRead.countDown();
                            tokensRead.await();
                        }
                        if (attempt == 1 && token.equals(stale)) {
                            rejected.add(token);
                            throw new RestClient.RestException(401, "{}");
                        }
                        accepted.add(token);
                        return token;
                    });
                }));
            }
            start.countDown();
            renewed = results.get(0).get(30, TimeUnit.SECONDS);
            for (Future<String> result : results) {
                assertEquals(renewed, result.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(Collections.nCopies(threads, stale), rejected);
        assertEquals(Collections.nCopies(threads, renewed), accepted);
        assertNotEquals(stale, renewed);
        assertEquals(threads, attempts.size());
        assertTrue(attempts.values().stream().allMatch(count -> count == 2), attempts.toString());
        // 8 个并发调用失败后只重签一次
        assertEquals(1, auth.generation());
    }

    @Test
    void concurrentCallersShareOneSignedToken() throws Exception {
        WorkerAuth auth = WorkerAuth.rs256PrivateKey(APP_TOKEN, pem(generate()));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int index = 0; index < 32; index++) {
                results.add(pool.submit(auth::accessToken));
            }
            Set<String> tokens = new HashSet<>();
            for (Future<String> result : results) {
                tokens.add(result.get());
            }
            assertEquals(1, tokens.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void acceptsEverySupportedPrivateKeyForm() throws Exception {
        KeyPair pair = generate();
        String pem = pem(pair);
        String body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                .replace("\n", "");
        List<String> forms = List.of(
                pem,
                pem.replace("\n", "\\n"),
                body,
                "-----BEGIN RSA PRIVATE KEY-----\n" + Base64.getEncoder()
                        .encodeToString(pkcs1((RSAPrivateCrtKey) pair.getPrivate()))
                        + "\n-----END RSA PRIVATE KEY-----");
        for (String form : forms) {
            WorkerAuth auth = WorkerAuth.rs256PrivateKey(APP_TOKEN, form);
            String[] parts = auth.accessToken().split("\\.");
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pair.getPublic());
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])), form);
        }
    }

    @Test
    void aFailedSignatureLeavesNoTokenAndNoExpiry() throws Exception {
        // A key that cannot be used for signing reaches the private class past input validation.
        java.security.interfaces.RSAPrivateKey broken = new java.security.interfaces.RSAPrivateKey() {
            @Override
            public java.math.BigInteger getModulus() {
                throw new IllegalStateException("broken key");
            }

            @Override
            public java.math.BigInteger getPrivateExponent() {
                throw new IllegalStateException("broken key");
            }

            @Override
            public String getAlgorithm() {
                return "RSA";
            }

            @Override
            public String getFormat() {
                return null;
            }

            @Override
            public byte[] getEncoded() {
                return null;
            }
        };
        Class<?> type = Class.forName("io.taiyiflow.sdk.worker.auth.WorkerAuth$PrivateKeyWorkerAuth");
        java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        WorkerAuth auth = (WorkerAuth) constructor.newInstance(APP_TOKEN, broken);
        java.lang.reflect.Field token = type.getDeclaredField("accessToken");
        java.lang.reflect.Field expiresAt = type.getDeclaredField("expiresAt");
        token.setAccessible(true);
        expiresAt.setAccessible(true);

        assertThrows(IllegalStateException.class, auth::accessToken);

        // 没有签名成功就没有令牌，也不能留下过期时间，否则下一次调用会以为令牌仍然有效
        assertNull(token.get(auth));
        assertEquals(0L, expiresAt.getLong(auth));
        assertEquals(0, auth.generation());
    }

    @Test
    void rejectsUnusablePrivateKeysAndBlankTokens() throws Exception {
        KeyPairGenerator ed25519 = KeyPairGenerator.getInstance("Ed25519");
        String notRsa = "-----BEGIN PRIVATE KEY-----\n" + Base64.getEncoder()
                .encodeToString(ed25519.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----";
        for (String key : List.of("", "not a key", notRsa)) {
            assertThrows(IllegalArgumentException.class, () -> WorkerAuth.rs256PrivateKey(APP_TOKEN, key));
        }
        assertThrows(IllegalArgumentException.class, () -> WorkerAuth.rs256PrivateKey("  ", "unused"));
    }

    private static void freeze(WorkerAuth auth, long epochSecond) throws Exception {
        freeze(auth, () -> epochSecond);
    }

    private static void freeze(WorkerAuth auth, java.util.function.LongSupplier clock) throws Exception {
        java.lang.reflect.Field field = auth.getClass().getDeclaredField("clock");
        field.setAccessible(true);
        field.set(auth, clock);
    }

    private static KeyPair generate() throws NoSuchAlgorithmException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String pem(KeyPair pair) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----";
    }

    private static byte[] pkcs1(RSAPrivateCrtKey key) {
        byte[] pkcs8 = key.getEncoded();
        // Skip the PKCS#8 header (SEQUENCE, INTEGER 0, AlgorithmIdentifier, OCTET STRING header).
        int index = 22;
        assertEquals(0x04, pkcs8[index] & 0xFF);
        int length = ((pkcs8[index + 2] & 0xFF) << 8) | (pkcs8[index + 3] & 0xFF);
        byte[] pkcs1 = new byte[length];
        System.arraycopy(pkcs8, index + 4, pkcs1, 0, length);
        return pkcs1;
    }
}
