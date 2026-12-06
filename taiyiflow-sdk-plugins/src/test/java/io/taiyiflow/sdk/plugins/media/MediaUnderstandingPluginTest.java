package io.taiyiflow.sdk.plugins.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.core.subtask.SubtaskCapabilitySnapshot;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.rest.FlowRunClient;
import io.taiyiflow.sdk.transport.rest.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaUnderstandingPluginTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @Test
    void declaresMaxExecutionTimeForWatchdogDerivation() {
        PluginManager plugins = new PluginManager();
        RestClient rest = new RestClient("http://127.0.0.1:1", () -> "key", Duration.ofSeconds(1), Map.of());
        MediaUnderstandingPlugin.register(plugins, rest);
        assertEquals(Duration.ofMinutes(59), plugins.maxToolExecutionTime());

        PluginManager custom = new PluginManager();
        new MediaUnderstandingPlugin(rest, Duration.ofSeconds(2),
                pollOptions(Duration.ofSeconds(3)), pollOptions(Duration.ofSeconds(5))).register(custom);
        assertEquals(Duration.ofSeconds(5), custom.maxToolExecutionTime());
    }

    @Test
    void routesBusinessUploadsToDefaultUnderstandingFlows() throws Exception {
        Files.writeString(workspace.resolve("doc.pdf"), "document");
        Files.writeString(workspace.resolve("image.png"), "image");
        Files.writeString(workspace.resolve("audio.mp3"), "audio");
        Files.writeString(workspace.resolve("video.mp4"), "video");
        try (TestPlatform platform = new TestPlatform(false)) {
            PluginManager plugins = new PluginManager();
            MediaUnderstandingPlugin plugin = new MediaUnderstandingPlugin(platform.rest(), Duration.ofSeconds(2),
                    pollOptions(Duration.ofSeconds(2)), pollOptions(Duration.ofSeconds(2)));
            plugin.register(plugins);
            assertEquals("document_understanding",
                    plugins.getDefinition("document_unstructured").getRequiredFeature());
            assertEquals("image_understanding",
                    plugins.getDefinition("image_understanding").getRequiredFeature());
            assertEquals("audio_understanding",
                    plugins.getDefinition("audio_understanding").getRequiredFeature());
            assertEquals("video_understanding",
                    plugins.getDefinition("video_understanding").getRequiredFeature());
            ToolExecutionContext context = context(ToolExecutionContext.Cancellation.none());

            ObjectNode documentArguments = arguments("doc.pdf");
            documentArguments.put("flow_id", "forged-flow");
            documentArguments.put("session_id", "forged-session");
            documentArguments.put("input_type", "text");
            documentArguments.put("output_type", "json");
            ToolResult document = plugins.execute(context,
                    new ToolCall("doc-call", "document_unstructured", documentArguments));
            assertTrue(document.isSuccess(), document.getError());
            assertEquals(1, document.getResult().path("count").asInt());
            assertEquals("doc", document.getResult().path("items").get(0).path("text").asText());

            ToolResult image = plugins.execute(context,
                    new ToolCall("image-call", "image_understanding", arguments("image.png")));
            ToolResult audio = plugins.execute(context,
                    new ToolCall("audio-call", "audio_understanding", arguments("audio.mp3")));
            ToolResult video = plugins.execute(context,
                    new ToolCall("video-call", "video_understanding", arguments("video.mp4")));
            assertEquals("image result", image.getResult().path("text").asText());
            assertEquals("audio result", audio.getResult().path("text").asText());
            assertEquals("video result", video.getResult().path("text").asText());

            ObjectNode screenshotArguments = arguments("image.png");
            screenshotArguments.put("screenshot_width_px", 1280);
            screenshotArguments.put("screenshot_height_px", 720);
            screenshotArguments.put("display_origin_x", 10);
            String screenshot = plugin.understandScreenshot(context, screenshotArguments);
            assertEquals("image result", screenshot);

            assertEquals(5, platform.uploads.get());
            assertEquals(5, platform.uploadSessions.stream().filter("session-1"::equals).count());
            JsonNode documentRun = platform.runs.get("doc-flow");
            assertFalse(documentRun.path("async").asBoolean());
            assertEquals("text", documentRun.path("input_type").asText());
            assertEquals("json", documentRun.path("output_type").asText());
            assertEquals("session-1", documentRun.path("session_id").asText());
            assertEquals("/uploads/doc.pdf", documentRun.path("files").get(0).asText());

            JsonNode imageRun = platform.imageRuns.get(0);
            assertTrue(imageRun.path("async").asBoolean());
            assertEquals("text", imageRun.path("tweaks").path("TextOutput-fXIUJ")
                    .path("output_format").asText());
            assertFalse(imageRun.path("tweaks").has("Prompt-d2zsV"));
            assertFalse(platform.runs.containsKey("business-flow"));
            assertFalse(platform.runs.containsKey("forged-flow"));

            JsonNode screenshotRun = platform.imageRuns.get(1);
            assertEquals("passthrough", screenshotRun.path("tweaks")
                    .path("image_compression_strategy").asText());
            assertTrue(screenshotRun.path("tweaks").has("Prompt-d2zsV"));
            assertTrue(screenshotRun.path("tweaks").has("Prompt-GRXIq"));
            assertTrue(screenshotRun.path("input_value").asText().contains("1280 x 720"));
            assertTrue(screenshotRun.path("input_value").asText().contains("display_origin_x=10"));
            assertFalse(platform.audioRuns.get(0).has("tweaks"));
            assertFalse(platform.videoRuns.get(0).has("tweaks"));
        }
    }

    @Test
    void rejectsMixedDocumentInputBeforeUpload() throws Exception {
        Files.writeString(workspace.resolve("doc.pdf"), "document");
        Files.writeString(workspace.resolve("image.png"), "image");
        try (TestPlatform platform = new TestPlatform(false)) {
            PluginManager plugins = new PluginManager();
            MediaUnderstandingPlugin.register(plugins, platform.rest());
            ObjectNode arguments = MAPPER.createObjectNode();
            arguments.putArray("paths").add("doc.pdf").add("image.png");
            ToolResult result = plugins.execute(context(ToolExecutionContext.Cancellation.none()),
                    new ToolCall("call", "document_unstructured", arguments));
            assertFalse(result.isSuccess());
            assertTrue(result.getError().contains("image_understanding"));
            assertEquals(0, platform.uploads.get());
        }
    }

    @Test
    void preUploadValidationFailuresAreStructuredToolErrors() throws Exception {
        // R4 residual V4: oversize / empty / unsupported-extension inputs must return a
        // structured failed ToolResult (failed_stage=validation) instead of letting a raw
        // IllegalArgumentException escape the tool boundary; nothing may be uploaded.
        Files.write(workspace.resolve("empty.png"), new byte[0]);
        Files.writeString(workspace.resolve("payload.xyz"), "not-media");
        Path big = workspace.resolve("big.png");
        try (var channel = java.nio.channels.FileChannel.open(big,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            // TestPlatform max_file_size_upload=1 (MB); make the file 1MB + 1 byte.
            channel.position(1024L * 1024L);
            channel.write(java.nio.ByteBuffer.wrap(new byte[]{0}));
        }
        try (TestPlatform platform = new TestPlatform(false)) {
            PluginManager plugins = new PluginManager();
            MediaUnderstandingPlugin.register(plugins, platform.rest());
            for (String file : List.of("big.png", "empty.png", "payload.xyz")) {
                ToolResult result = plugins.execute(context(ToolExecutionContext.Cancellation.none()),
                        new ToolCall("call-" + file, "image_understanding", arguments(file)));
                assertFalse(result.isSuccess(), file);
                assertEquals("validation", result.getResult().path("failed_stage").asText(), file);
            }
            ToolResult document = plugins.execute(context(ToolExecutionContext.Cancellation.none()),
                    new ToolCall("call-doc", "document_unstructured", arguments("empty.png")));
            assertFalse(document.isSuccess());
            assertEquals("validation", document.getResult().path("failed_stage").asText());
            assertEquals(0, platform.uploads.get());
        }
    }

    @Test
    void unreachablePlatformReturnsStructuredErrorWithoutResubmit() throws Exception {
        // R4 residual V4-6: config endpoint unreachable -> structured failed ToolResult
        // (failed_stage=validation), no raw ConnectException escaping the tool boundary.
        Files.writeString(workspace.resolve("image.png"), "image");
        PluginManager plugins = new PluginManager();
        RestClient dead = new RestClient("http://127.0.0.1:1", "key", Duration.ofSeconds(2));
        MediaUnderstandingPlugin.register(plugins, dead);
        ToolResult result = plugins.execute(context(ToolExecutionContext.Cancellation.none()),
                new ToolCall("dead", "image_understanding", arguments("image.png")));
        assertFalse(result.isSuccess());
        assertEquals("validation", result.getResult().path("failed_stage").asText());
        ToolResult document = plugins.execute(context(ToolExecutionContext.Cancellation.none()),
                new ToolCall("dead-doc", "document_unstructured", arguments("image.png")));
        assertFalse(document.isSuccess());
    }

    @Test
    void cancellationAndTimeoutRequestPlatformCancellation() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "image");
        try (TestPlatform platform = new TestPlatform(true)) {
            PluginManager plugins = new PluginManager();
            MediaUnderstandingPlugin plugin = new MediaUnderstandingPlugin(platform.rest(), Duration.ofSeconds(1),
                    pollOptions(Duration.ofMillis(30)), pollOptions(Duration.ofSeconds(1)));
            plugin.register(plugins);
            ToolExecutionContext.CancellationSource cancellation = new ToolExecutionContext.CancellationSource();
            cancellation.cancel();
            ToolResult cancelled = plugins.execute(context(cancellation),
                    new ToolCall("cancel", "image_understanding", arguments("image.png")));
            assertFalse(cancelled.isSuccess());
            assertTrue(cancelled.getError().contains("cancelled"), cancelled.getError());
            assertEquals(1, platform.cancellations.get());

            ToolResult timedOut = plugins.execute(context(ToolExecutionContext.Cancellation.none()),
                    new ToolCall("timeout", "image_understanding", arguments("image.png")));
            assertFalse(timedOut.isSuccess());
            assertTrue(timedOut.getError().contains("timeout"));
            assertEquals(2, platform.cancellations.get());
        }
    }

    private ToolExecutionContext context(ToolExecutionContext.Cancellation cancellation) {
        return ToolExecutionContext.builder("business-flow", "session-1")
                .workspace(workspace).cancellation(cancellation).build();
    }

    private ToolExecutionContext modelContext(String model) {
        return ToolExecutionContext.builder("business-flow", "session-1").workspace(workspace)
                .capabilities(new SubtaskCapabilitySnapshot(null, null, null, null,
                        List.of(), List.of(), List.of(), Set.of(), model)).build();
    }

    private static ToolCall imageCall() {
        return new ToolCall("image-call", "image_understanding", arguments("image.png"));
    }

    @Test
    void sendsSelectedMultimodalModelAndCachesCatalogPerFlow() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "image");
        Files.writeString(workspace.resolve("audio.mp3"), "audio");
        try (TestPlatform platform = new TestPlatform(false)) {
            PluginManager plugins = new PluginManager();
            MediaUnderstandingPlugin plugin = new MediaUnderstandingPlugin(platform.rest(),
                    Duration.ofSeconds(2), pollOptions(Duration.ofSeconds(2)),
                    pollOptions(Duration.ofSeconds(2)));
            plugin.register(plugins);
            ToolExecutionContext.Cancellation none = ToolExecutionContext.Cancellation.none();

            // First call queries the catalog; later calls reuse it.
            ToolResult vision = plugins.execute(modelContext("vision-model"), imageCall());
            ToolResult again = plugins.execute(modelContext("vision-model"), imageCall());
            assertTrue(vision.isSuccess(), vision.getError());
            assertTrue(again.isSuccess(), again.getError());
            assertEquals("vision-model", platform.imageRuns.get(0).path("model").asText());
            assertEquals("vision-model", platform.imageRuns.get(1).path("model").asText());
            assertEquals(1, platform.catalogRequests.get());

            // A text-only model is not sent; screenshots share the same path.
            ToolResult text = plugins.execute(modelContext("text-model"), imageCall());
            assertTrue(text.isSuccess(), text.getError());
            assertFalse(platform.imageRuns.get(2).has("model"));
            plugin.understandScreenshot(modelContext("vision-model"), arguments("image.png"));
            assertEquals("vision-model", platform.imageRuns.get(3).path("model").asText());

            // Non-image media never sends a model nor queries the catalog.
            ToolResult audio = plugins.execute(modelContext("vision-model"),
                    new ToolCall("audio-call", "audio_understanding", arguments("audio.mp3")));
            assertTrue(audio.isSuccess(), audio.getError());
            assertFalse(platform.audioRuns.get(0).has("model"));
            assertEquals(1, platform.catalogRequests.get());
        }
    }

    @Test
    void unavailableCatalogOmitsModelWithoutCaching() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "image");
        try (TestPlatform platform = new TestPlatform(false)) {
            platform.catalogDown = true;
            PluginManager plugins = new PluginManager();
            MediaUnderstandingPlugin.register(plugins, platform.rest());
            for (int attempt = 0; attempt < 2; attempt++) {
                ToolResult result = plugins.execute(modelContext("vision-model"), imageCall());
                assertTrue(result.isSuccess(), result.getError());
                assertFalse(platform.imageRuns.get(attempt).has("model"));
            }
            // A failed lookup is not cached: the next call asks again.
            assertEquals(2, platform.catalogRequests.get());
        }
    }

    @Test
    void rejectedModelResubmitsOnceWithoutModel() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "image");
        for (String code : List.of("model_key_not_allowed", "model_not_found", "provider_unavailable",
                "api_key_invalid", "api_key_decrypt_failed")) {
            // Rejected synchronously at submission (HTTP 403 + X-TaiyiFlow-Error-Code).
            try (TestPlatform platform = new TestPlatform(false)) {
                platform.rejectModelCode = code;
                platform.rejectAtSubmission = true;
                platform.rejectModelTimes = 1;
                ToolResult result = rejectedOnceResult(platform);
                assertTrue(result.isSuccess(), result.getError());
                assertEquals("image result", result.getResult().path("text").asText());
                assertResubmittedWithoutModel(platform);
            }
            // Rejected later, as a failed task carrying the same code.
            try (TestPlatform platform = new TestPlatform(false)) {
                platform.rejectModelCode = code;
                platform.rejectModelTimes = 1;
                ToolResult result = rejectedOnceResult(platform);
                assertTrue(result.isSuccess(), result.getError());
                assertResubmittedWithoutModel(platform);
            }
        }
    }

    @Test
    void modelFallbackIsBoundedAndSkipsOtherErrors() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "image");
        // Both submissions rejected: the second failure is surfaced, never retried again.
        try (TestPlatform platform = new TestPlatform(false)) {
            platform.rejectModelCode = "model_key_not_allowed";
            platform.rejectAtSubmission = true;
            platform.rejectModelTimes = 10;
            ToolResult result = rejectedOnceResult(platform);
            assertFalse(result.isSuccess());
            assertEquals("understanding", result.getResult().path("failed_stage").asText());
            assertEquals(2, platform.imageRuns.size());
            assertEquals(1, platform.uploads.get());
        }
        // A 403 without the machine-readable code is a real refusal, not a model rejection.
        try (TestPlatform platform = new TestPlatform(false)) {
            platform.rejectAtSubmission = true;
            platform.rejectModelTimes = 1;
            ToolResult result = rejectedOnceResult(platform);
            assertFalse(result.isSuccess());
            assertEquals(1, platform.imageRuns.size());
        }
        // A task failing for another reason keeps its own error.
        try (TestPlatform platform = new TestPlatform(false)) {
            platform.rejectModelCode = "provider_timeout";
            platform.rejectModelTimes = 1;
            ToolResult result = rejectedOnceResult(platform);
            assertFalse(result.isSuccess());
            assertTrue(result.getError().contains("provider_timeout"), result.getError());
            assertEquals(1, platform.imageRuns.size());
        }
    }

    private ToolResult rejectedOnceResult(TestPlatform platform) {
        PluginManager plugins = new PluginManager();
        MediaUnderstandingPlugin.register(plugins, platform.rest());
        return plugins.execute(modelContext("vision-model"), imageCall());
    }

    private static void assertResubmittedWithoutModel(TestPlatform platform) {
        assertEquals(2, platform.imageRuns.size());
        assertEquals("vision-model", platform.imageRuns.get(0).path("model").asText());
        assertFalse(platform.imageRuns.get(1).has("model"));
        // The fallback reuses the uploaded file; nothing is uploaded twice.
        assertEquals(1, platform.uploads.get());
        assertEquals(1, platform.catalogRequests.get());
    }

    private static ObjectNode arguments(String path) {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("path", path);
        result.put("input", "describe");
        return result;
    }

    private static FlowRunClient.PollOptions pollOptions(Duration timeout) {
        return new FlowRunClient.PollOptions(Duration.ofSeconds(1), Duration.ofMillis(5), timeout);
    }

    private static final class TestPlatform implements AutoCloseable {
        private final HttpServer server;
        private final boolean keepRunning;
        private final Map<String, JsonNode> runs = new ConcurrentHashMap<>();
        private final List<JsonNode> imageRuns = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<JsonNode> audioRuns = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<JsonNode> videoRuns = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<String> uploadSessions = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final AtomicInteger uploads = new AtomicInteger();
        private final AtomicInteger tasks = new AtomicInteger();
        private final AtomicInteger cancellations = new AtomicInteger();
        private final java.util.Set<String> cancelledTasks = ConcurrentHashMap.newKeySet();
        private final Map<String, String> rejectedTasks = new ConcurrentHashMap<>();
        private final AtomicInteger catalogRequests = new AtomicInteger();
        private volatile boolean catalogDown;
        private volatile String rejectModelCode;
        private volatile boolean rejectAtSubmission;
        private volatile int rejectModelTimes;

        private TestPlatform(boolean keepRunning) throws IOException {
            this.keepRunning = keepRunning;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/agents/flows/business-flow/models", exchange -> {
                catalogRequests.incrementAndGet();
                if (catalogDown) {
                    respond(exchange, 500, MAPPER.createObjectNode().put("detail", "catalog down"));
                    return;
                }
                ObjectNode catalog = MAPPER.createObjectNode();
                ArrayNode models = catalog.putArray("available_models");
                models.addObject().put("model_key", "vision-model").put("multimodal_supported", true);
                models.addObject().put("model_key", "text-model").put("multimodal_supported", false);
                respond(exchange, 200, catalog);
            });
            server.createContext("/api/v1/config", exchange -> respond(exchange, 200, MAPPER.createObjectNode()
                    .put("doc_unstructured_flow_id", "doc-flow")
                    .put("image_flow_id", "image-flow")
                    .put("audio_flow_id", "audio-flow")
                    .put("video_flow_id", "video-flow")
                    .put("max_file_size_upload", 1)
                    .put("once_max_file_count", 5)
                    .set("doc_exts", MAPPER.createArrayNode().add(".pdf").add("docx"))));
            server.createContext("/api/v1/agents/upload/business-flow", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                // Backend contract: session_id is a query parameter, not a form field.
                String query = String.valueOf(exchange.getRequestURI().getRawQuery());
                String session = query.contains("session_id=session-1") ? "session-1" : "forged-session";
                uploadSessions.add(session);
                String filename = body.contains("doc.pdf") ? "doc.pdf"
                        : body.contains("image.png") ? "image.png"
                        : body.contains("audio.mp3") ? "audio.mp3" : "video.mp4";
                uploads.incrementAndGet();
                // Backend UploadFileResponse serializes camelCase flowId (Pydantic alias).
                respond(exchange, 200, MAPPER.createObjectNode()
                        .put("flowId", "business-flow").put("file_path", "/uploads/" + filename));
            });
            server.createContext("/api/v1/run/", this::run);
            server.start();
        }

        private RestClient rest() {
            return new RestClient("http://127.0.0.1:" + server.getAddress().getPort(), "key",
                    Duration.ofSeconds(2));
        }

        private void run(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            JsonNode body = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            if (path.contains("/tasks/")) {
                if (path.endsWith("/cancel")) {
                    cancellations.incrementAndGet();
                    String taskId = path.substring(path.lastIndexOf("/tasks/") + 7, path.lastIndexOf("/cancel"));
                    cancelledTasks.add(taskId);
                    respond(exchange, 202, MAPPER.createObjectNode()
                            .put("task_id", taskId).put("status", "cancelled"));
                    return;
                }
                String taskId = path.substring(path.lastIndexOf('/') + 1);
                if (keepRunning) {
                    respond(exchange, 200, MAPPER.createObjectNode()
                            .put("task_id", taskId)
                            .put("status", cancelledTasks.contains(taskId) ? "cancelled" : "running"));
                    return;
                }
                String rejectedCode = rejectedTasks.get(taskId);
                if (rejectedCode != null) {
                    respond(exchange, 200, MAPPER.createObjectNode().put("task_id", taskId)
                            .put("status", "failed").put("session_id", "session-1")
                            .set("error", MAPPER.createObjectNode()
                                    .put("code", rejectedCode).put("message", "model refused")));
                    return;
                }
                String media = taskId.split("-", 3)[1];
                respond(exchange, 200, success(taskId, media + " result"));
                return;
            }
            String flow = path.substring(path.lastIndexOf('/') + 1);
            runs.put(flow, body);
            if ("doc-flow".equals(flow)) {
                ObjectNode parsed = MAPPER.createObjectNode();
                parsed.putArray("items").addObject().put("text", "doc");
                ObjectNode runResponse = MAPPER.createObjectNode()
                        .put("session_id", "session-1").put("media_type", "application/json");
                runResponse.putArray("outputs").add(MAPPER.writeValueAsString(parsed));
                respond(exchange, 200, runResponse);
                return;
            }
            String media = flow.substring(0, flow.indexOf('-'));
            if ("image".equals(media)) imageRuns.add(body);
            if ("audio".equals(media)) audioRuns.add(body);
            if ("video".equals(media)) videoRuns.add(body);
            String taskId = "task-" + media + "-" + tasks.incrementAndGet();
            // Refusal fixture: every submission is refused while rejectModelTimes > 0, so a
            // fallback without the model can be refused the same way.
            if (rejectModelTimes > 0) {
                rejectModelTimes--;
                if (rejectAtSubmission) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    if (rejectModelCode != null) {
                        exchange.getResponseHeaders().set("X-TaiyiFlow-Error-Code", rejectModelCode);
                    }
                    respond(exchange, 403, MAPPER.createObjectNode().put("detail", "model refused"));
                    return;
                }
                rejectedTasks.put(taskId, rejectModelCode);
            }
            respond(exchange, 202, MAPPER.createObjectNode().put("task_id", taskId).put("status", "pending"));
        }

        private static ObjectNode success(String taskId, String output) {
            ObjectNode result = MAPPER.createObjectNode()
                    .put("session_id", "session-1").put("media_type", "text/plain");
            result.putArray("outputs").add(output);
            return MAPPER.createObjectNode().put("task_id", taskId).put("status", "success")
                    .put("session_id", "session-1").set("result", result);
        }

        private static void respond(HttpExchange exchange, int status, JsonNode body) throws IOException {
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
