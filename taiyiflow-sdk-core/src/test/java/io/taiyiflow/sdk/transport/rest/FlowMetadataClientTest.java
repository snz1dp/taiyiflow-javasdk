package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.core.plugin.ToolCatalog;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.transport.envelope.FlowMetadata;
import io.taiyiflow.sdk.transport.envelope.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowMetadataClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parsesMetadataAndToleratesUnknownFeaturesAndFields() throws Exception {
        StubRestClient rest = new StubRestClient();
        String path = "/api/v1/run/flow%20one/metadata";
        rest.responses.put(path, MAPPER.readTree("{\"id\":\"flow-one\",\"owner_appid\":\"app-one\","
                + "\"features\":[\"image_understanding\",\"future_feature\"],"
                + "\"knowledges\":[{\"code\":\"knowledge-1\",\"name\":\"Knowledge\",\"type\":\"shared\"}],"
                + "\"future_field\":{\"enabled\":true}}"));

        FlowMetadata metadata = new FlowMetadataClient(rest).get("flow one");

        assertEquals(List.of(path), rest.requests);
        assertEquals("flow-one", metadata.getId());
        assertEquals("app-one", metadata.getOwnerAppId());
        assertTrue(metadata.supports("image_understanding"));
        assertTrue(metadata.supports("future_feature"));
        assertEquals("knowledge-1", metadata.getKnowledges().get(0).code());
        assertTrue(metadata.getAdditionalProperties().containsKey("future_field"));
    }

    @Test
    void agentCachesMetadataWithinEachFlowWithoutCrossFlowReuse() throws Exception {
        StubRestClient rest = new StubRestClient();
        rest.responses.put("/api/v1/run/flow-a/metadata",
                MAPPER.readTree("{\"id\":\"flow-a\",\"features\":[]}"));
        rest.responses.put("/api/v1/run/flow-b/metadata",
                MAPPER.readTree("{\"id\":\"flow-b\",\"features\":[]}"));
        TaiyiAgent agentA = agent(rest, "flow-a");
        TaiyiAgent agentB = agent(rest, "flow-b");
        try {
            assertEquals("flow-a", agentA.getFlowMetadata().getId());
            assertEquals("flow-a", agentA.getFlowMetadata().getId());
            assertEquals("flow-b", agentB.getFlowMetadata().getId());
            assertEquals(List.of("/api/v1/run/flow-a/metadata", "/api/v1/run/flow-b/metadata"), rest.requests);
        } finally {
            agentA.shutdown();
            agentB.shutdown();
        }
    }

    @Test
    void metadataTimeoutDoesNotFallBackToAllTools() throws Exception {
        StubRestClient rest = new StubRestClient();
        rest.failure = new HttpTimeoutException("metadata timeout");
        FlowMetadataClient client = new FlowMetadataClient(rest);

        assertThrows(HttpTimeoutException.class, () -> client.get("flow-a"));

        PluginManager plugins = new PluginManager();
        JsonNode schema = MAPPER.createObjectNode().put("type", "object");
        plugins.register(new ToolDefinition("document_unstructured", "Parse documents", schema,
                "document_understanding"), call -> null);
        plugins.register(new ToolDefinition("read_file", "Read files", schema), call -> null);
        List<JsonNode> availableTools = ToolCatalog.automatic(plugins, null, "agent", null,
                PermissionPolicy.CONFIRM);

        assertEquals(List.of("read_file"), availableTools.stream()
                .map(tool -> tool.path("name").asText()).toList());
    }

    private static TaiyiAgent agent(RestClient rest, String flowId) {
        return TaiyiAgent.builder()
                .baseUrl("http://localhost")
                .apiKey("key")
                .flowId(flowId)
                .restClient(rest)
                .build();
    }

    private static final class StubRestClient extends RestClient {
        private final Map<String, JsonNode> responses = new HashMap<>();
        private final List<String> requests = new ArrayList<>();
        private Exception failure;

        private StubRestClient() {
            super("http://localhost", "key", Duration.ofSeconds(1));
        }

        @Override
        public JsonNode get(String path) throws Exception {
            requests.add(path);
            if (failure != null) {
                throw failure;
            }
            JsonNode response = responses.get(path);
            if (response == null) {
                throw new AssertionError("Unexpected GET " + path);
            }
            return response.deepCopy();
        }
    }
}
