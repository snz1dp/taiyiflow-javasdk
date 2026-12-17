package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.transport.mcp.StdioMcpManager;
import io.taiyiflow.sdk.transport.mcp.StdioMcpPolicy;
import io.taiyiflow.sdk.transport.mcp.StdioMcpServerConfig;
import io.taiyiflow.sdk.transport.rest.McpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Connects the platform's via-client MCP servers for a flow (D9). Each server is connected once
 * per flow; its tools are registered as {@code c_{server}_{tool}} and their definitions grouped
 * by server name for {@code client_mcp_servers}. A failing server is skipped and never blocks
 * the session. Only stdio servers are supported: the Java SDK has no streamable HTTP MCP
 * client, so other server types are skipped with a log.
 */
public final class PlatformMcpConnector {
    /** The Worker replaces the desktop client, so it asks for both desktop and web servers. */
    public static final List<String> CLIENT_TYPES = List.of("desktop", "web");
    private static final Logger log = LoggerFactory.getLogger(PlatformMcpConnector.class);
    private static final Duration LIST_REFRESH = Duration.ofMinutes(10);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @FunctionalInterface
    public interface ListClient {
        JsonNode list(String flowId, String clientType) throws Exception;
    }

    private final ListClient listClient;
    private final StdioMcpManager stdio;
    private final Map<String, Map<String, List<JsonNode>>> groups = new ConcurrentHashMap<>();
    private final Map<String, Long> listedAt = new ConcurrentHashMap<>();

    public PlatformMcpConnector(ListClient listClient, Path workspace, List<String> allowedCommands,
                                Duration requestTimeout) {
        StdioMcpPolicy.Builder policy = StdioMcpPolicy.builder(workspace);
        allowedCommands.forEach(policy::allowCommand);
        this.stdio = new StdioMcpManager(policy.build(), requestTimeout);
        this.listClient = listClient;
    }

    public static PlatformMcpConnector forAgent(McpClient client, Path workspace,
                                               List<String> allowedCommands, Duration requestTimeout) {
        return new PlatformMcpConnector(client::list, workspace, allowedCommands, requestTimeout);
    }

    /** Server name -> tool definitions ({@code name} is the raw tool name; the platform prefixes it). */
    public Map<String, List<JsonNode>> connect(String flowId, PluginManager plugins) throws Exception {
        synchronized (groups.computeIfAbsent(flowId, ignored -> new ConcurrentHashMap<>())) {
            if (System.currentTimeMillis() - listedAt.getOrDefault(flowId, 0L) >= LIST_REFRESH.toMillis()) {
                reload(flowId, plugins);
            }
            Map<String, List<JsonNode>> snapshot = new LinkedHashMap<>();
            groups.get(flowId).forEach((name, group) -> snapshot.put(name, List.copyOf(group)));
            return snapshot;
        }
    }

    private void reload(String flowId, PluginManager plugins) {
        listedAt.put(flowId, System.currentTimeMillis());
        Map<String, JsonNode> servers = new LinkedHashMap<>();
        for (String clientType : CLIENT_TYPES) {
            JsonNode listed;
            try {
                listed = listClient.list(flowId, clientType);
            } catch (Exception exception) {
                log.warn("Platform MCP server list unavailable: {}", exception.getMessage());
                continue;
            }
            if (listed == null || !listed.isArray()) {
                continue;
            }
            for (JsonNode server : listed) {
                String id = server.path("id").asText(null);
                if (server.isObject() && id != null && !servers.containsKey(id)) {
                    servers.put(id, server);
                }
            }
        }
        Map<String, List<JsonNode>> groups = this.groups.get(flowId);
        for (JsonNode server : servers.values()) {
            String name = server.path("name").asText("");
            if (name.isBlank() || groups.containsKey(name)) {
                continue;
            }
            if (server.path("default_enabled").isBoolean() && !server.path("default_enabled").asBoolean()) {
                log.info("Platform MCP server {} is disabled by default; skipped", name);
                continue;
            }
            String serverType = server.path("server_type").asText(null);
            if (!"stdio".equals(serverType)) {
                log.info("Platform MCP server {} has unsupported type {}; skipped", name, serverType);
                continue;
            }
            try {
                groups.put(name, connectServer(name, server, plugins));
            } catch (Exception exception) {
                log.warn("Platform MCP server {} skipped: {}", name, exception.getMessage());
            }
        }
    }

    private List<JsonNode> connectServer(String name, JsonNode server, PluginManager plugins) throws Exception {
        String url = server.path("server_url").asText(null);
        List<String> registered = url == null ? List.of()
                : stdio.registerTools(name, StdioMcpServerConfig.parse(url), plugins);
        String prefix = "c_" + name + "_";
        Set<String> live = new HashSet<>();
        for (String toolName : registered) {
            live.add(toolName.substring(prefix.length()));
        }
        List<JsonNode> definitions = new ArrayList<>();
        JsonNode tools = server.get("tools");
        if (tools != null && tools.isArray()) {
            for (JsonNode tool : tools) {
                String toolName = tool.path("name").asText(null);
                if (toolName == null || !live.contains(toolName)
                        || (tool.path("enabled").isBoolean() && !tool.path("enabled").asBoolean())) {
                    continue;
                }
                ObjectNode definition = MAPPER.createObjectNode();
                definition.put("name", toolName);
                definition.put("description", tool.path("description").asText(toolName));
                JsonNode schema = tool.get("input_schema");
                definition.set("input_schema", schema != null && schema.isObject() ? schema.deepCopy()
                        : defaultSchema());
                definitions.add(definition);
            }
        }
        return definitions;
    }

    public void close() {
        stdio.close();
    }

    private static ObjectNode defaultSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        return schema;
    }
}
