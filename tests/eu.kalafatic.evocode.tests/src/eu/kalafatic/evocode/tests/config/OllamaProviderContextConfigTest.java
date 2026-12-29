package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.runtime.StreamListener;
import eu.kalafatic.evocode.config.runtime.StreamResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Regression coverage for explicit num_ctx configuration (Qwen3.8 context mismatch fix). */
class OllamaProviderContextConfigTest {
    private MockHttpServer mock;
    private OllamaProvider provider;

    @BeforeEach
    void setUp() throws IOException {
        mock = MockHttpServer.start();
        provider = new OllamaProvider("ollama", "Ollama Test", mock.baseUrl(),
                Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        mock.close();
    }

    @Test
    void configuredNumCtxDrivesEffectiveContextAndChatOptions() throws Exception {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"qwen3.8:latest\",\"size\":1,"
                        + "\"details\":{\"family\":\"qwen35\",\"context_length\":262144}}]}"));
        mock.on("POST", "/api/show", exchange -> mock.respond(exchange, 200,
                "{\"parameters\":\"\",\"model_info\":{\"qwen35.context_length\":262144}}"));
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":2,\"eval_count\":1}"));
        provider.updateConfiguration(Map.of("num_ctx", "8192"));
        var models = provider.listModels();
        assertEquals(8192, models.get(0).contextWindowTokens(),
                "configured num_ctx must be the effective context window");

        provider.complete(new ChatRequest("qwen3.8:latest",
                List.of(ChatMessage.user("hi")), 0.2, 32));
        boolean blockingHasCtx = mock.requests().stream().anyMatch(r ->
                r.path().equals("/api/chat") && r.body().contains("\"stream\":false")
                        && r.body().contains("\"num_ctx\":8192"));
        assertTrue(blockingHasCtx, "blocking chat request must include configured num_ctx");

        CountDownLatch latch = new CountDownLatch(1);
        provider.stream(new ChatRequest("qwen3.8:latest",
                List.of(ChatMessage.user("hi")), 0.2, 32), new StreamListener() {
            @Override public void onToken(String token) { }
            @Override public void onComplete(StreamResult streamResult) { latch.countDown(); }
            @Override public void onError(eu.kalafatic.evocode.config.provider.ProviderException e) { latch.countDown(); }
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        boolean streamingHasCtx = mock.requests().stream().anyMatch(r ->
                r.path().equals("/api/chat") && r.body().contains("\"stream\":true")
                        && r.body().contains("\"num_ctx\":8192"));
        assertTrue(streamingHasCtx, "streaming request must include configured num_ctx");
    }

    @Test
    void unconfiguredBehaviorRemainsUnchanged() throws Exception {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"qwen3.8:latest\",\"size\":1,"
                        + "\"details\":{\"family\":\"qwen35\",\"context_length\":262144}}]}"));
        mock.on("POST", "/api/show", exchange -> mock.respond(exchange, 200,
                "{\"parameters\":\"\",\"model_info\":{\"qwen35.context_length\":262144}}"));
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":2,\"eval_count\":1}"));
        var models = provider.listModels();
        assertEquals(262144, models.get(0).contextWindowTokens());
        provider.complete(new ChatRequest("qwen3.8:latest",
                List.of(ChatMessage.user("hi")), 0.2, 32));
        assertFalse(mock.requests().stream().anyMatch(r -> r.body().contains("\"num_ctx\"")));
    }
}
