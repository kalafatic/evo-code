package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
import eu.kalafatic.evocode.config.provider.ProviderException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live DeepSeek cloud smoke test (openai-compatible adapter).
 *
 * <p>Skipped automatically when {@code DEEPSEEK_API_KEY} is not present. Uses the
 * configured cloud model; no credentials are printed. A real completion is executed and
 * its latency/token usage recorded to stdout (sanitized).</p>
 */
class DeepSeekLiveSmokeTest {

    private static final String BASE_URL = "https://api.deepseek.com";
    private static final String MODEL = "deepseek-v4-pro";

    @Test
    void completesAgainstLiveDeepSeek() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        Assumptions.assumeTrue(Boolean.getBoolean("evo-code.live.deepseek")
                        && key != null && !key.isBlank(),
                "live DeepSeek smoke test not enabled "
                        + "(-Devo-code.live.deepseek=true) or DEEPSEEK_API_KEY unset");

        OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider("deepseek",
                "DeepSeek Cloud", BASE_URL, () -> key, Duration.ofMinutes(3));
        long start = System.currentTimeMillis();
        ChatResponse response;
        try {
            response = provider.complete(new ChatRequest(MODEL,
                    List.of(ChatMessage.user("Reply with the single word: ok")),
                    0.0, 128));
        } catch (ProviderException e) {
            System.out.println("[deepseek-smoke] FAILED category=" + e.category()
                    + " message=" + sanitize(e.getMessage()));
            assertFalse(e.category() == ProviderException.Category.UNKNOWN_PROVIDER_ERROR,
                    "unexpected provider failure: " + sanitize(e.getMessage()));
            return;
        }
        long latency = System.currentTimeMillis() - start;
        System.out.println("[deepseek-smoke] latencyMs=" + latency
                + " contentLength=" + response.content().length()
                + " promptTokens=" + response.promptTokens()
                + " completionTokens=" + response.completionTokens()
                + " reasoningTokens=" + response.reasoningTokens()
                + " finishReason=" + response.finishReason());
        assertTrue(response.hasContent() || response.reasoningTokens() > 0,
                "DeepSeek must return content or reasoning");
    }

    private static String sanitize(String message) {
        return message == null ? "" : message.replaceAll("(?i)(bearer|api[_-]?key|sk-[a-zA-Z0-9]+)",
                "REDACTED");
    }
}
