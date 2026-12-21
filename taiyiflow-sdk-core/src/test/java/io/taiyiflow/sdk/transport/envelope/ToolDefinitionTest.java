package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolDefinitionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void extrasAreEmittedNextToTheCoreFields() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode extras = MAPPER.createObjectNode().put("waiting_for_response", true);
        ToolDefinition definition = new ToolDefinition("run_code", "runs a script", schema, null, extras);

        ObjectNode json = definition.toJson();
        assertEquals("run_code", json.path("name").asText());
        assertEquals("runs a script", json.path("description").asText());
        assertEquals("object", json.path("input_schema").path("type").asText());
        assertTrue(json.path("waiting_for_response").asBoolean());

        extras.put("waiting_for_response", false);
        assertTrue(json.path("waiting_for_response").asBoolean(), "the definition copies its extras");
    }

    @Test
    void definitionsWithoutExtrasEmitOnlyTheCoreFields() {
        ToolDefinition definition = new ToolDefinition("read_file", "reads", MAPPER.createObjectNode(), null, null);
        ObjectNode json = definition.toJson();
        assertEquals(3, json.size());
        assertFalse(json.has("waiting_for_response"));
    }
}
