package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

public final class WorkerConfigLoader {
    private final ObjectMapper mapper;
    private final UnaryOperator<String> environment;

    public WorkerConfigLoader() {
        this(System::getenv);
    }

    /** Test seam: injects the environment resolver so ${ENV_VAR} lookups are deterministic. */
    WorkerConfigLoader(UnaryOperator<String> environment) {
        this.environment = environment == null ? System::getenv : environment;
        this.mapper = new ObjectMapper(new YAMLFactory())
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE)
                // D1=A (PN-B): unknown keys are rejected so an inline credential field
                // (e.g. auth.principal-credential / auth.token) can never be silently
                // ignored — secrets must come from *-secret indirection or the
                // auth.secrets-file reference (D8), never inline.
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public WorkerConfig load(Path path) throws IOException {
        JsonNode tree;
        try {
            tree = mapper.readTree(path.toFile());
        } catch (com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException exception) {
            // Sanitized: Jackson's default message (and cause chain) embeds a source snippet
            // that could contain an inline credential value (D1=A). Report the property name
            // only and drop the cause so no raw material escapes through stack traces.
            throw new IOException("Unknown configuration field: " + exception.getPropertyName()
                    + "; credentials must be provided via *-secret indirection or auth.secrets-file, never inline");
        }
        resolveEnvironmentVariables(tree);
        return mapper.treeToValue(tree, WorkerConfig.class);
    }

    /**
     * Replaces {@code ${ENV_VAR}} / {@code ${ENV_VAR:default}} placeholders inside every string
     * scalar of the parsed configuration tree. A placeholder whose variable is unset and which
     * carries no default fails fast, reporting only the variable name — never its value — so a
     * misconfigured deployment cannot leak a secret through the error message.
     */
    private void resolveEnvironmentVariables(JsonNode node) throws IOException {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (Map.Entry<String, JsonNode> entry : object.properties()) {
                JsonNode value = entry.getValue();
                if (value.isTextual()) {
                    entry.setValue(object.textNode(resolvePlaceholder(value.asText())));
                } else {
                    resolveEnvironmentVariables(value);
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int index = 0; index < array.size(); index++) {
                JsonNode value = array.get(index);
                if (value.isTextual()) {
                    array.set(index, resolvePlaceholder(value.asText()));
                } else {
                    resolveEnvironmentVariables(value);
                }
            }
        }
    }

    /**
     * Expands every placeholder occurrence within a single string. Supports {@code ${NAME}} and
     * {@code ${NAME:default}}; the default may itself contain further placeholders. A literal
     * {@code $${...}} escapes to {@code ${...}} without lookup. Unresolved placeholders are
     * collected and reported together by variable name only.
     */
    private String resolvePlaceholder(String raw) throws IOException {
        if (raw == null || raw.indexOf('$') < 0 || raw.indexOf('{') < 0) {
            return raw;
        }
        StringBuilder result = new StringBuilder(raw.length());
        List<String> unresolved = new ArrayList<>();
        int index = 0;
        while (index < raw.length()) {
            char character = raw.charAt(index);
            if (character != '$') {
                result.append(character);
                index++;
                continue;
            }
            // "$${" escapes to a literal "${" without any environment lookup.
            if (index + 2 < raw.length() && raw.charAt(index + 1) == '$' && raw.charAt(index + 2) == '{') {
                result.append("${");
                index += 3;
                continue;
            }
            // "${NAME}" or "${NAME:default}" placeholder.
            if (index + 1 < raw.length() && raw.charAt(index + 1) == '{') {
                int closing = findClosingBrace(raw, index + 2);
                if (closing < 0) {
                    // Unclosed placeholder: keep verbatim, no lookup.
                    result.append(character);
                    index++;
                    continue;
                }
                String expression = raw.substring(index + 2, closing);
                String resolved = resolveExpression(expression, unresolved);
                result.append(resolved);
                index = closing + 1;
                continue;
            }
            // A lone "$" not followed by "{" or "${": keep verbatim.
            result.append(character);
            index++;
        }
        if (!unresolved.isEmpty()) {
            throw new IOException("Missing required environment variable(s) for worker configuration: "
                    + String.join(", ", unresolved)
                    + "; set them or provide a ${VAR:default} fallback");
        }
        return result.toString();
    }

    private String resolveExpression(String expression, List<String> unresolved) throws IOException {
        int colon = expression.indexOf(':');
        String name = colon < 0 ? expression : expression.substring(0, colon);
        String inlineDefault = colon < 0 ? null : expression.substring(colon + 1);
        String value = environment.apply(name);
        if (value != null) {
            // The resolved value is itself scanned so a default may nest further placeholders.
            return resolvePlaceholder(value);
        }
        if (inlineDefault != null) {
            return resolvePlaceholder(inlineDefault);
        }
        if (!unresolved.contains(name)) {
            unresolved.add(name);
        }
        return "";
    }

    /** Returns the index of the brace closing the placeholder that opens at {@code from}, or -1. */
    private static int findClosingBrace(String raw, int from) {
        int depth = 1;
        for (int index = from; index < raw.length(); index++) {
            char character = raw.charAt(index);
            if (character == '{') {
                depth++;
            } else if (character == '}') {
                depth--;
                if (depth == 0) {
                    return index;
                }
            }
        }
        return -1;
    }
}