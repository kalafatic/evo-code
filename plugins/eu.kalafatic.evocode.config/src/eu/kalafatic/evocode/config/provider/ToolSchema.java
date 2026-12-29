package eu.kalafatic.evocode.config.provider;

import java.util.Objects;

/**
 * A normalized tool/function schema sent to providers that support native function
 * calling (OpenAI-compatible {@code tools} array). Provider-independent: built from the
 * shared tool registry, translated per provider inside the adapter.
 *
 * @param name          the tool/function name
 * @param description   human-readable purpose (shown to the model)
 * @param parametersJson JSON-schema of the arguments ({@code {"type":"object",...}})
 */
public record ToolSchema(
        String name,
        String description,
        String parametersJson
) {
    public ToolSchema {
        Objects.requireNonNull(name, "name");
        description = description == null ? "" : description;
        parametersJson = parametersJson == null
                ? "{\"type\":\"object\",\"properties\":{}}" : parametersJson;
    }
}
