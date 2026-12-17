package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.dispatch.ToolExecutionContext;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileDeliveryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Upload(String flowId, String sessionId, Path file) {
    }

    @Test
    void collectsWrittenFilesOnceAndDropsFailedUploads(@TempDir Path workspace) throws Exception {
        Path report = Files.writeString(workspace.resolve("report.md"), "done");
        Path outside = Files.writeString(workspace.getParent().resolve("outside.txt"), "x");
        List<Upload> uploads = new ArrayList<>();
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> {
            uploads.add(new Upload(flowId, sessionId, file));
            if (file.getFileName().toString().equals("bad.txt")) {
                throw new IllegalStateException("upload failed");
            }
            return "/remote/" + file.getFileName();
        });
        delivery.begin("session-1", "flow-1", workspace);

        assertEquals(uploads.size(), 0);
        delivery.after("session-1", call("c_local_write_file", report), written(report, true));
        delivery.after("session-1", call("c_local_write_file", outside), written(outside, true));
        delivery.after("session-1", call("c_local_write_file", report), written(report, false));
        delivery.after("session-1", call("c_local_file_edit", report), ToolResult.success("c",
                MAPPER.createObjectNode().put("path", report.toString()).put("status", "applied")
                        .put("changed", true)));
        delivery.after("session-1", call("c_local_read_file", report), written(report, true));
        Path bad = Files.writeString(workspace.resolve("bad.txt"), "bad");
        delivery.after("session-1", call("c_local_write_file", bad), written(bad, true));
        // A failed tool result never counts as a produced file.
        delivery.after("session-1", call("c_local_write_file", report),
                ToolResult.error("c", "boom"));

        ArrayNode files = delivery.flush("session-1");
        assertEquals(1, files.size());
        assertEquals("/remote/report.md", files.get(0).required("file_path").asText());
        assertEquals("report.md", files.get(0).required("name").asText());
        assertEquals(4, files.get(0).required("size").asLong());
        // The failed upload (bad.txt) is attempted once and then dropped from the result.
        assertEquals(2, uploads.size());
        assertEquals(report.toRealPath(), uploads.get(0).file());
        assertEquals(bad.toRealPath(), uploads.get(1).file());
        assertEquals(0, delivery.flush("session-1").size());
    }

    @Test
    void reusesMediaUploadRemotePaths(@TempDir Path workspace) throws Exception {
        Path clip = Files.writeString(workspace.resolve("clip.mp4"), "video");
        List<Upload> uploads = new ArrayList<>();
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> {
            uploads.add(new Upload(flowId, sessionId, file));
            return "/remote/clip.mp4";
        });
        delivery.begin("session-1", "flow-1", workspace);
        ObjectNode data = MAPPER.createObjectNode();
        data.putArray("uploaded_files").addObject()
                .put("local_path", clip.toString()).put("remote_path", "/remote/clip.mp4");
        delivery.after("session-1", call("c_local_video_understanding", clip),
                ToolResult.success("c", data));

        assertEquals("/remote/clip.mp4", delivery.flush("session-1").get(0).required("file_path").asText());
        assertEquals(0, uploads.size());
    }

    @Test
    void capsDeliveredFiles(@TempDir Path workspace) throws Exception {
        List<Upload> uploads = new ArrayList<>();
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> {
            uploads.add(new Upload(flowId, sessionId, file));
            return "/remote/" + file.getFileName();
        });
        delivery.begin("session-1", "flow-1", workspace);
        for (int index = 0; index < FileDelivery.MAX_DELIVERED_FILES + 2; index++) {
            Path file = Files.writeString(workspace.resolve("file-" + index + ".txt"), "x");
            delivery.after("session-1", call("c_local_write_file", file), written(file, true));
        }
        assertEquals(FileDelivery.MAX_DELIVERED_FILES, delivery.flush("session-1").size());
        assertEquals(FileDelivery.MAX_DELIVERED_FILES, uploads.size());
    }

    @Test
    void deliverFileToolUploadsImmediatelyAndDedupesWithFlush(@TempDir Path workspace) throws Exception {
        Path target = Files.writeString(workspace.resolve("out.md"), "hello");
        List<Upload> uploads = new ArrayList<>();
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> {
            uploads.add(new Upload(flowId, sessionId, file));
            return "/remote/" + file.getFileName();
        });
        PluginManager plugins = new PluginManager();
        delivery.register(plugins);
        assertNotNull(plugins.getDefinition("deliver_file"));
        assertTrue(PermissionPolicy.isReadOnly("deliver_file"));
        assertFalse(PermissionPolicy.isMutating("deliver_file"));
        delivery.begin("session-1", "flow-1", workspace);

        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.putArray("paths").add("out.md").add("missing.txt");
        ToolResult result = plugins.execute(
                ToolExecutionContext.builder("flow-1", "session-1").workspace(workspace).build(),
                new ToolCall("call-1", "deliver_file", arguments));

        JsonNode data = result.getResult();
        assertEquals("/remote/out.md", data.required("delivered").get(0).required("file_path").asText());
        assertEquals("missing.txt", data.required("failed").get(0).required("path").asText());
        assertEquals(1, uploads.size());

        delivery.after("session-1", call("c_local_write_file", target), written(target, true));
        assertEquals(1, delivery.flush("session-1").size());
        assertEquals(1, uploads.size());

        ToolResult invalid = plugins.execute(ToolExecutionContext.builder("flow-1", "session-1").build(),
                new ToolCall("call-2", "deliver_file", MAPPER.createObjectNode()));
        assertFalse(invalid.isSuccess());
    }

    @Test
    void symbolicLinksLeavingTheWorkspaceAreNotDelivered(@TempDir Path workspace) throws Exception {
        Path outside = Files.createDirectories(workspace.getParent().resolve("ty-delivery-outside"));
        Path secret = Files.writeString(outside.resolve("secret.txt"), "secret");
        Files.createSymbolicLink(workspace.resolve("link.txt"), secret);
        Files.createSymbolicLink(workspace.resolve("linked-dir"), outside);
        List<Upload> uploads = new ArrayList<>();
        FileDelivery delivery = new FileDelivery((flowId, sessionId, file) -> {
            uploads.add(new Upload(flowId, sessionId, file));
            return "/remote/" + file.getFileName();
        });
        delivery.begin("session-1", "flow-1", workspace);

        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.putArray("paths").add("link.txt").add("linked-dir/secret.txt");
        PluginManager plugins = new PluginManager();
        delivery.register(plugins);
        ToolResult result = plugins.execute(
                ToolExecutionContext.builder("flow-1", "session-1").workspace(workspace).build(),
                new ToolCall("call-1", "deliver_file", arguments));
        assertEquals(0, result.getResult().required("delivered").size());
        assertEquals("link.txt", result.getResult().required("failed").get(0).required("path").asText());
        assertEquals("linked-dir/secret.txt", result.getResult().required("failed").get(1).required("path").asText());

        delivery.after("session-1", call("c_local_write_file", workspace.resolve("link.txt")),
                written(workspace.resolve("link.txt"), true));
        assertTrue(delivery.flush("session-1").isEmpty());
        assertTrue(uploads.isEmpty());
    }

    @Test
    void runOptionsDropInvalidValues() throws Exception {
        ObjectNode options = MAPPER.createObjectNode().put("reasoning", true).put("thinking_effort", "high")
                .put("model", " gpt-x ").put("internet_search", false);
        options.putArray("knowledge_scopes").add("kb-1");
        options.putArray("knowledge_docs").add("doc-1");
        assertEquals(java.util.Set.of("reasoning", "thinking_effort", "model", "internet_search",
                "knowledge_scopes", "knowledge_docs"), FileDelivery.runOptions(options).keySet());
        assertEquals("gpt-x", FileDelivery.runOptions(options).get("model").asText());

        ObjectNode invalid = MAPPER.createObjectNode().put("reasoning", "yes")
                .put("thinking_effort", "extreme").put("model", " ").put("internet_search", 1);
        invalid.putArray("knowledge_scopes").add("kb-1").add("");
        // thinking_effort is passed through verbatim; the backend validates its vocabulary.
        assertEquals(java.util.Set.of("thinking_effort"), FileDelivery.runOptions(invalid).keySet());
        assertTrue(FileDelivery.runOptions(MAPPER.createObjectNode().textNode("model")).isEmpty());
        assertNull(FileDelivery.runOptions(null).get("reasoning"));
    }

    private static ToolCall call(String name, Path file) {
        return new ToolCall("call-1", name, MAPPER.createObjectNode().put("path", file.toString()));
    }

    private static ToolResult written(Path file, boolean written) {
        return ToolResult.success("c", writtenData(file, written));
    }

    private static ObjectNode writtenData(Path file, boolean written) {
        return MAPPER.createObjectNode().put("path", file.toString()).put("written", written);
    }
}
