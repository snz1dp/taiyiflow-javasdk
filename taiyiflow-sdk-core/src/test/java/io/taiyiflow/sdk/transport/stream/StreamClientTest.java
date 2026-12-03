package io.taiyiflow.sdk.transport.stream;

import org.junit.jupiter.api.Test;

import java.net.http.WebSocket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StreamClientTest {

    /** Records header() calls so handshake auth can be asserted without a live connection. */
    private static WebSocket.Builder recordingBuilder(Map<String, String> headers) {
        return (WebSocket.Builder) java.lang.reflect.Proxy.newProxyInstance(
                StreamClientTest.class.getClassLoader(),
                new Class<?>[]{WebSocket.Builder.class},
                (proxy, method, args) -> {
                    if ("header".equals(method.getName())) {
                        headers.put((String) args[0], (String) args[1]);
                        return proxy;
                    }
                    if ("toString".equals(method.getName())) {
                        return "RecordingBuilder";
                    }
                    return proxy;
                });
    }

    @Test
    void wsUrlFromHttps() throws Exception {
        StreamClient client = new StreamClient("https://api.example.com", "key", "flow-1");
        var method = StreamClient.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(client);
        assertEquals("wss://api.example.com/api/v1/run/flow-1/websocket", url);
    }

    @Test
    void wsUrlFromHttp() throws Exception {
        StreamClient client = new StreamClient("http://localhost:8080", "key", "flow-2");
        var method = StreamClient.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(client);
        assertEquals("ws://localhost:8080/api/v1/run/flow-2/websocket", url);
    }

    @Test
    void wsUrlFromBareHost() throws Exception {
        StreamClient client = new StreamClient("api.example.com", "key", "flow-3");
        var method = StreamClient.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(client);
        assertEquals("wss://api.example.com/api/v1/run/flow-3/websocket", url);
    }

    @Test
    void wsUrlAlreadyWs() throws Exception {
        StreamClient client = new StreamClient("ws://localhost:9000", "key", "flow-4");
        var method = StreamClient.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(client);
        assertEquals("ws://localhost:9000/api/v1/run/flow-4/websocket", url);
    }

    @Test
    void wsUrlCarriesNoTokenQueryAndAvoidsDoubleSlash() throws Exception {
        StreamClient client = new StreamClient("http://localhost:8080/", "key +/&=", "flow-5");
        var method = StreamClient.class.getDeclaredMethod("buildWebSocketUrl");
        method.setAccessible(true);
        String url = (String) method.invoke(client);
        assertEquals("ws://localhost:8080/api/v1/run/flow-5/websocket", url);
        assertFalse(url.contains("key"));
        assertFalse(url.contains("__TOKEN__"));
    }

    @Test
    void handshakeSendsBearerHeaderWithLatestDynamicToken() {
        AtomicReference<String> token = new AtomicReference<>("old-token");
        StreamClient client = new StreamClient("http://localhost:8080", token::get, "flow-1", Map.of());

        Map<String, String> headers = new LinkedHashMap<>();
        client.applyHandshakeHeaders(recordingBuilder(headers));
        assertEquals("Bearer old-token", headers.get("Authorization"));

        token.set("new-token");
        headers.clear();
        client.applyHandshakeHeaders(recordingBuilder(headers));
        assertEquals("Bearer new-token", headers.get("Authorization"));
    }

    @Test
    void handshakeSkipsBlankTokenAndKeepsCredentialHeaders() {
        StreamClient blank = new StreamClient("http://localhost:8080", () -> " ", "flow-1",
                Map.of("X-Credential-Username", "svc"));
        Map<String, String> headers = new LinkedHashMap<>();
        blank.applyHandshakeHeaders(recordingBuilder(headers));
        assertFalse(headers.containsKey("Authorization"));
        assertEquals("svc", headers.get("X-Credential-Username"));
    }

    @Test
    void explicitCredentialAuthorizationWinsOverBearerToken() {
        StreamClient client = new StreamClient("http://localhost:8080", () -> "access-token", "flow-1",
                Map.of("Authorization", "Bearer external-jwt"));
        Map<String, String> headers = new LinkedHashMap<>();
        client.applyHandshakeHeaders(recordingBuilder(headers));
        assertEquals("Bearer external-jwt", headers.get("Authorization"));
    }
}