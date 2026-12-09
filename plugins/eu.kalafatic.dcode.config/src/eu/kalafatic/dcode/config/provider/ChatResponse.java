package eu.kalafatic.dcode.config.provider;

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
 */
public record ChatResponse(
        String content,
        String finishReason,
        int promptTokens,
        int completionTokens,
        int reasoningTokens,
        boolean incomplete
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
    }

    /** Backward-compatible constructor (no reasoning, complete). */
    public ChatResponse(String content, String finishReason, int promptTokens,
                        int completionTokens) {
        this(content, finishReason, promptTokens, completionTokens, 0, false);
    }

    /** True when the response carries usable assistant text. */
    public boolean hasContent() {
        return content != null && !content.isBlank();
    }

    public ChatResponse withIncomplete(boolean value) {
        return new ChatResponse(content, finishReason, promptTokens, completionTokens,
                reasoningTokens, value);
    }
}
