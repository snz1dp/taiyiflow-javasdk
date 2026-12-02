package io.taiyiflow.sdk.transport.rest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillClientTest {

    @Test
    void uploadArchiveUsesBackendPackageFileField() throws Exception {
        // Backend contract (agent_skill.py _resolve_agent_skill_upload_request): the ZIP
        // multipart field is `package_file`; a `file` field is rejected with 422.
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/agents/skills/upload", exchange -> {
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"id\":\"pkg-1\",\"name\":\"probe-skill\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            RestClient rest = new RestClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-key", Duration.ofSeconds(5));
            SkillClient client = new SkillClient(rest);
            var result = client.uploadArchive("probe-skill", "Probe Skill", "probe-skill.zip",
                    new byte[]{0x50, 0x4b, 0x03, 0x04});
            assertEquals("pkg-1", result.path("id").asText());
            assertTrue(contentType.get().startsWith("multipart/form-data;"));
            assertTrue(body.get().contains("name=\"package_file\""), body.get());
            assertTrue(body.get().contains("filename=\"probe-skill.zip\""));
            assertTrue(body.get().contains("name=\"name\""));
            assertTrue(body.get().contains("name=\"display_name\""));
            assertFalse(body.get().contains("name=\"file\""));
        } finally {
            server.stop(0);
        }
    }
}