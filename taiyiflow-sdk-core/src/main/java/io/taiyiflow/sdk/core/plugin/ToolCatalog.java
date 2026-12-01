package io.taiyiflow.sdk.core.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.transport.envelope.FlowMetadata;
import io.taiyiflow.sdk.transport.envelope.ToolDefinition;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

public final class ToolCatalog {
    /** Default server group for locally registered tools (Electron register-all.js uses 'local'). */
    public static final String LOCAL_SERVER = "local";
    private static final String CLIENT_TOOL_PREFIX = "c_";

    private ToolCatalog() {
    }

    /**
     * Builds the {@code client_mcp_servers} first-frame field: {@code {serverName: [tool definitions]}}.
     * The backend only binds client tools through this field (openaicompatible.py extracts
     * {@code c_{server}_{tool}} names from it); {@code available_tools} alone is a server-side
     * MCP tool-ID selector and silently drops definition objects.
     */
    public static ObjectNode clientMcpServers(List<JsonNode> filteredTools) {
        ObjectNode servers = JsonNodeFactory.instance.objectNode();
        ArrayNode local = servers.putArray(LOCAL_SERVER);
        for (JsonNode tool : filteredTools == null ? List.<JsonNode>of() : filteredTools) {
            if (tool != null && tool.isObject() && tool.path("name").isTextual()) {
                local.add(tool.deepCopy());
            }
        }
        return servers;
    }

    /**
     * Builds the {@code available_tools} first-frame field as client tool names
     * {@code c_{server}_{tool}} (Electron buildAvailableToolsList). Names already carrying
     * the {@code c_} prefix (MCP-registered handlers) pass through unchanged.
     */
    public static List<JsonNode> clientToolNames(JsonNode clientMcpServers) {
        List<JsonNode> names = new ArrayList<>();
        if (clientMcpServers == null || !clientMcpServers.isObject()) {
            return List.of();
        }
        clientMcpServers.fields().forEachRemaining(entry -> {
            String server = entry.getKey();
            JsonNode tools = entry.getValue();
            if (tools == null || !tools.isArray()) {
                return;
            }
            for (JsonNode tool : tools) {
                String name = tool.path("name").asText(null);
                if (name == null || name.isBlank()) {
                    continue;
                }
                String full = name.startsWith(CLIENT_TOOL_PREFIX) ? name
                        : CLIENT_TOOL_PREFIX + server + "_" + name;
                names.add(JsonNodeFactory.instance.textNode(full));
            }
        });
        return List.copyOf(names);
    }

    /**
     * Client-form name for a locally registered tool: {@code c_local_{tool}}
     * (ToolCatalog.clientToolNames / Electron buildAvailableToolsList). The backend
     * dispatches client_tool events with the bare local name (load_client_mcp_tool_meta
     * returns the raw tool name), while the first-frame available_tools snapshot carries
     * the client form; capability checks must accept both.
     */
    public static String localClientToolName(String toolName) {
        return CLIENT_TOOL_PREFIX + LOCAL_SERVER + "_" + toolName;
    }

    /** True when {@code clientForm} is the {@code c_local_} form of {@code localName}. */
    public static boolean isLocalClientForm(String clientForm, String localName) {
        return clientForm != null && localName != null
                && clientForm.equals(localClientToolName(localName));
    }

    public static List<JsonNode> automatic(PluginManager plugins, FlowMetadata metadata, String requestMode,
                                           Set<String> allowedTools, PermissionPolicy permissionPolicy) {
        return plugins.getDefinitions().stream()
                .sorted(Comparator.comparing(ToolDefinition::getName))
                .filter(definition -> visible(definition, metadata, requestMode, allowedTools, permissionPolicy))
                .map(ToolDefinition::toJson).map(JsonNode.class::cast).toList();
    }

    public static List<JsonNode> explicit(PluginManager plugins, List<JsonNode> requested, FlowMetadata metadata,
                                          String requestMode, Set<String> allowedTools,
                                          PermissionPolicy permissionPolicy) {
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode candidate : requested == null ? List.<JsonNode>of() : requested) {
            if (candidate == null || (!candidate.isTextual()
                    && (!candidate.isObject() || !candidate.path("name").isTextual()))) {
                continue;
            }
            String name = candidate.isTextual() ? candidate.asText() : candidate.path("name").asText();
            ToolDefinition local = plugins.getDefinition(name);
            if (local == null) {
                if (!plugins.hasHandler(name)) {
                    result.add(candidate.deepCopy());
                }
                continue;
            }
            if (visible(local, metadata, requestMode, allowedTools, permissionPolicy)) {
                result.add(candidate.isTextual() ? candidate.deepCopy() : local.toJson());
            }
        }
        return List.copyOf(result);
    }

    private static boolean visible(ToolDefinition definition, FlowMetadata metadata, String requestMode,
                                   Set<String> allowedTools, PermissionPolicy permissionPolicy) {
        if (allowedTools != null && !allowedTools.contains(definition.getName())
                && !allowedTools.contains(localClientToolName(definition.getName()))) {
            return false;
        }
        if (definition.getRequiredFeature() != null
                && (metadata == null || !metadata.supports(definition.getRequiredFeature()))) {
            return false;
        }
        boolean readOnlyRequest = "ask".equals(requestMode) || "plan".equals(requestMode);
        if (readOnlyRequest) {
            return !PermissionPolicy.isMutating(definition.getName());
        }
        if (permissionPolicy == PermissionPolicy.READONLY) {
            // Catalog visibility mirrors the gate's fail-closed whitelist (proposal H1):
            // unclassified tools must not be offered to the model under READONLY.
            return PermissionPolicy.isReadOnly(definition.getName());
        }
        return true;
    }
}
