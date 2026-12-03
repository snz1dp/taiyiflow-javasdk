package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.nio.file.Path;

public final class WorkerConfigLoader {
    private final ObjectMapper mapper;

    public WorkerConfigLoader() {
        this.mapper = new ObjectMapper(new YAMLFactory())
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE)
                // D1=A (PN-B): unknown keys are rejected so an inline credential field
                // (e.g. auth.principal-credential / auth.token) can never be silently
                // ignored — secrets must come from *-secret indirection only.
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public WorkerConfig load(Path path) throws IOException {
        try {
            return mapper.readValue(path.toFile(), WorkerConfig.class);
        } catch (com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException exception) {
            // Sanitized: Jackson's default message (and cause chain) embeds a source snippet
            // that could contain an inline credential value (D1=A). Report the property name
            // only and drop the cause so no raw material escapes through stack traces.
            throw new IOException("Unknown configuration field: " + exception.getPropertyName()
                    + "; credentials must be provided via *-secret indirection, never inline");
        }
    }
}
