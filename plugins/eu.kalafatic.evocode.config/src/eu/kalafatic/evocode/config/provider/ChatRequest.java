package eu.kalafatic.evocode.config.provider;

import java.util.List;
import java.util.Objects;

/**
 * A completion request addressed to one provider.
 *
 * <p>{@code tools} carries the normalized tool schemas for providers that support
 * native function calling. It is empty for providers that only support the text-based
 * tool protocol; adapters must never send a {@code tools} array when it is empty.</p>
 */
public record ChatRequest(
        String model,
        List<ChatMessage> messages,
        double temperature,
        int maxTokens,
        List<ToolSchema> tools
) {
    public ChatRequest {
        Objects.requireNonNull(model, "model");
        messages = messages == null ? List.of() : List.copyOf(messages);
        if (maxTokens < 0) {
            maxTokens = 0;
        }
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public ChatRequest(String model, List<ChatMessage> messages, double temperature,
                       int maxTokens) {
        this(model, messages, temperature, maxTokens, List.of());
    }

    public boolean hasTools() {
        return !tools.isEmpty();
    }
}
