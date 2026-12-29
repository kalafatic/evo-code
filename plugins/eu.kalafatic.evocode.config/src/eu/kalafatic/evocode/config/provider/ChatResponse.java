package eu.kalafatic.evocode.config.provider;

import java.util.List;
import java.util.Objects;

/**
 * A completed assistant response.
 *
 * <p>{@code reasoningTokens} records reasoning/thinking activity so the harness can tell
 * a reasoning-only pass apart from an empty answer, without ever exposing private
 * chain-of-thought text. Its exact unit is provider-dependent: the provider's reasoning
 * token count when reported, otherwise the number of reasoning chunks.</p>
 *
 * <p>{@code incomplete} is true when the stream ended without a finish reason (a
 * prematurely terminated generation). Such a response must never be reported as success.</p>
 *
 * <p>{@code toolCalls} carries normalized {@link ToolCallSpec}s when the provider returned
 * native tool calls (OpenAI {@code tool_calls}, DSML normalized by the adapter). It is
 * empty for plain text responses; the text protocol (JSON/DSML inside {@code content}) is
 * then parsed by the agent loop.</p>
 */
public record ChatResponse(
        String content,
        String finishReason,
        int promptTokens,
        int completionTokens,
        int reasoningTokens,
        boolean incomplete,
        List<ToolCallSpec> toolCalls
) {
    public ChatResponse {
        content = content == null ? "" : content;
        if (promptTokens < 0) {
            promptTokens = 0;
        }
        if (completionTokens < 0) {
            completionTokens = 0;
        }
        if (reasoningTokens < 0) {
            reasoningTokens = 0;
        }
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /** Backward-compatible constructor (no reasoning, complete, no tool calls). */
    public ChatResponse(String content, String finishReason, int promptTokens,
                        int completionTokens) {
        this(content, finishReason, promptTokens, completionTokens, 0, false, List.of());
    }

    public ChatResponse(String content, String finishReason, int promptTokens,
                        int completionTokens, int reasoningTokens, boolean incomplete) {
        this(content, finishReason, promptTokens, completionTokens, reasoningTokens,
                incomplete, List.of());
    }

    /** True when the response carries usable assistant text. */
    public boolean hasContent() {
        return content != null && !content.isBlank();
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public ChatResponse withIncomplete(boolean value) {
        return new ChatResponse(content, finishReason, promptTokens, completionTokens,
                reasoningTokens, value, toolCalls);
    }

    public ChatResponse withToolCalls(List<ToolCallSpec> calls) {
        return new ChatResponse(content, finishReason, promptTokens, completionTokens,
                reasoningTokens, incomplete, calls);
    }

    /** Convenience: a response carrying tool calls (possibly without text content). */
    public static ChatResponse toolCalls(String content, String finishReason,
                                         int promptTokens, int completionTokens,
                                         List<ToolCallSpec> calls) {
        Objects.requireNonNull(calls, "calls");
        return new ChatResponse(content == null ? "" : content, finishReason,
                promptTokens, completionTokens, 0, false, calls);
    }
}
