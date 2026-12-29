package eu.kalafatic.evocode.config.provider;

import java.util.Objects;

/**
 * A provider-independent, normalized tool invocation.
 *
 * <p>Provider adapters translate their native tool-call dialect (OpenAI
 * {@code tool_calls}, DeepSeek DSML, the EVO-Code JSON text protocol, …) into this
 * single shape, so the coding agent loop never needs to understand a provider dialect.
 *
 * @param id            provider-assigned call id; may be {@code null}/empty for
 *                      text-protocol calls where the harness assigns its own id
 * @param name          the tool/function name
 * @param argumentsJson a JSON object string of the call arguments (never {@code null};
 *                      {@code "{}"} when absent)
 */
public record ToolCallSpec(
        String id,
        String name,
        String argumentsJson
) {
    public ToolCallSpec {
        Objects.requireNonNull(name, "name");
        argumentsJson = argumentsJson == null ? "{}" : argumentsJson;
    }

    public static ToolCallSpec of(String name, String argumentsJson) {
        return new ToolCallSpec(null, name, argumentsJson);
    }
}
