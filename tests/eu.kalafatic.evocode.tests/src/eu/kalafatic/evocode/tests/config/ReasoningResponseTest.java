package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
import eu.kalafatic.evocode.config.runtime.StreamListener;
import eu.kalafatic.evocode.config.runtime.StreamResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reasoning/thinking response handling: reasoning metadata is captured without exposing
 * chain-of-thought text, and a reasoning-only or empty completion is never reported as a
 * usable answer.
 */
class ReasoningResponseTest {

    private MockHttpServer mock;

    @BeforeEach
    void setUp() throws IOException {
        mock = MockHttpServer.start();
    }

    @AfterEach
    void tearDown() {
        mock.close();
    }

    @Test
    void openAiCompleteReportsReasoningTokensFromUsage() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"reasoning_content\":\"secret thinking\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,"
                        + "\"completion_tokens_details\":{\"reasoning_tokens\":7}}}"));
        OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider("deepseek",
                "DeepSeek", mock.baseUrl(), () -> "sk-test", Duration.ofSeconds(5));
        ChatResponse response = provider.complete(new ChatRequest("deepseek-v4-pro",
                List.of(ChatMessage.user("hi")), 0, 0));
        assertEquals("", response.content());
        assertEquals(7, response.reasoningTokens());
        assertFalse(response.incomplete(), "finish_reason=stop means the stream completed");
    }

    @Test
    void openAiCompleteMarksUnfinishedEmptyAsIncomplete() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"},"
                        + "\"finish_reason\":null}]}"));
        OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider("deepseek",
                "DeepSeek", mock.baseUrl(), () -> "sk-test", Duration.ofSeconds(5));
        ChatResponse response = provider.complete(new ChatRequest("deepseek-v4-pro",
                List.of(ChatMessage.user("hi")), 0, 0));
        assertTrue(response.incomplete());
        assertFalse(response.hasContent());
    }

    @Test
    void openAiStreamCapturesReasoningThenContent() throws Exception {
        mock.on("POST", "/chat/completions", exchange -> mock.respondSse(exchange,
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"r1\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n"));
        OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider("deepseek",
                "DeepSeek", mock.baseUrl(), () -> "sk-test", Duration.ofSeconds(5));
        StringBuilder tokens = new StringBuilder();
        AtomicReference<StreamResult> result = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        provider.stream(new ChatRequest("deepseek-v4-pro",
                List.of(ChatMessage.user("hi")), 0, 0), listener(tokens, result, latch));
        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertEquals("Hi", tokens.toString());
        assertEquals("Hi", result.get().response().content());
        assertTrue(result.get().response().reasoningTokens() >= 1);
        assertFalse(result.get().response().incomplete());
    }

    @Test
    void ollamaThinkingIsReportedButNotExposed() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"answer\","
                        + "\"thinking\":\"secret reasoning\"},\"done\":true,"
                        + "\"done_reason\":\"stop\",\"prompt_eval_count\":3,\"eval_count\":1}"));
        OllamaProvider provider = new OllamaProvider("ollama", "Ollama", mock.baseUrl(),
                Duration.ofSeconds(5));
        ChatResponse response = provider.complete(new ChatRequest("m",
                List.of(ChatMessage.user("hi")), 0, 0));
        assertEquals("answer", response.content());
        assertEquals(1, response.reasoningTokens());
        assertFalse(response.incomplete());
    }

    private static StreamListener listener(StringBuilder tokens,
                                           AtomicReference<StreamResult> result,
                                           CountDownLatch latch) {
        return new StreamListener() {
            @Override
            public void onToken(String text) {
                tokens.append(text);
            }

            @Override
            public void onComplete(StreamResult streamResult) {
                result.set(streamResult);
                latch.countDown();
            }

            @Override
            public void onError(eu.kalafatic.evocode.config.provider.ProviderException error) {
                latch.countDown();
            }
        };
    }
}
