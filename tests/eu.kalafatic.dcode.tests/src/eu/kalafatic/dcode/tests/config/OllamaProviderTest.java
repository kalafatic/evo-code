package eu.kalafatic.dcode.tests.config;

import eu.kalafatic.dcode.config.provider.ChatRequest;
import eu.kalafatic.dcode.config.provider.ChatMessage;
import eu.kalafatic.dcode.config.provider.ChatResponse;
import eu.kalafatic.dcode.config.provider.OllamaProvider;
import eu.kalafatic.dcode.config.provider.ProviderException;
import eu.kalafatic.dcode.config.runtime.StreamListener;
import eu.kalafatic.dcode.config.runtime.StreamResult;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OllamaProviderTest {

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
    void discoversModelsFromTags() throws IOException {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"qwen3-coder:32k\",\"size\":123},{\"name\":\"llama3.2:3b\",\"size\":4}]}"));

        var models = provider.listModels();
        assertEquals(2, models.size());
        assertEquals("qwen3-coder:32k", models.get(0).id());
        assertEquals("ollama", models.get(0).providerId());
    }

    @Test
    void completesChat() throws IOException {
        mock.on("POST", "/api/chat", exchange -> {
            String body = exchange.getRequestBody() == null ? "" : "";
            mock.respond(exchange, 200, "{\"message\":{\"role\":\"assistant\",\"content\":\"hello\"},"
                    + "\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":10,\"eval_count\":5}");
        });

        ChatResponse response = provider.complete(new ChatRequest("qwen3-coder:32k",
                List.of(ChatMessage.user("hi")), 0.0, 0));
        assertEquals("hello", response.content());
        assertEquals("stop", response.finishReason());
        assertEquals(10, response.promptTokens());
        assertEquals(5, response.completionTokens());

        MockHttpServer.Request request = mock.requests().get(0);
        assertEquals("/api/chat", request.path());
        assertTrue(request.body().contains("\"stream\":false"));
        assertTrue(request.body().contains("qwen3-coder:32k"));
    }

    @Test
    void connectionTestReflectsFailures() {
        // no /api/tags route registered -> 404
        var result = provider.testConnection();
        assertFalse(result.success());
    }

    @Test
    void connectionTestSucceeds() {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"m1\",\"size\":1}]}"));
        assertTrue(provider.testConnection().success());
    }

    @Test
    void serverErrorIsReported() {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 500, "{\"error\":\"boom\"}"));
        var e = org.junit.jupiter.api.Assertions.assertThrows(
                eu.kalafatic.dcode.config.provider.ProviderException.class,
                () -> provider.complete(new ChatRequest("m", List.of(ChatMessage.user("x")), 0, 0)));
        assertTrue(e.getMessage().contains("500"));
    }

    @Test
    void sendsImagesForVisionModels() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"saw it\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":1,\"eval_count\":1}"));
        provider.complete(new ChatRequest("llava", List.of(
                ChatMessage.user("describe", List.of("data:image/png;base64,AAE="))), 0, 0));
        MockHttpServer.Request request = mock.requests().get(0);
        assertTrue(request.body().contains("\"images\":[\"data:image/png;base64,AAE=\"]"),
                request.body());
    }

    @Test
    void effectiveModelContextUsesNumCtxOverrideFromShow() throws IOException {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"mimo-bench-16k:latest\",\"size\":1,"
                        + "\"details\":{\"family\":\"qwen35\",\"context_length\":262144}}]}"));
        mock.on("POST", "/api/show", exchange -> mock.respond(exchange, 200,
                "{\"parameters\":\"num_ctx                        16384\","
                        + "\"model_info\":{\"qwen35.context_length\":262144}}"));
        var models = provider.listModels();
        assertEquals(1, models.size());
        assertEquals(16384, models.get(0).contextWindowTokens(),
                "effective num_ctx override must drive prompt budgeting");
    }

    @Test
    void marksModelsLoadedFromPs() throws IOException {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"m1:latest\",\"size\":1}]}"));
        mock.on("GET", "/api/ps", exchange -> mock.respond(exchange, 200,
                "{\"models\":[{\"name\":\"m1\"}]}"));
        var models = provider.listModels();
        assertEquals(1, models.size());
        assertTrue(models.get(0).loaded(), "loaded state must come from /api/ps");
    }

    @Test
    void emptyStreamIsReportedAsAnError() throws Exception {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200, ""));
        AtomicReference<String> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        provider.stream(new ChatRequest("m1", List.of(ChatMessage.user("hi")), 0, 0),
                new StreamListener() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onComplete(StreamResult result) {
                        latch.countDown();
                    }

                    @Override
                    public void onError(ProviderException exception) {
                        error.set(exception.getMessage());
                        latch.countDown();
                    }
                });
        assertTrue(latch.await(5, TimeUnit.SECONDS), "stream must terminate");
        assertNotNull(error.get(), "empty stream must be reported as an error");
        assertTrue(error.get().contains("no content"), error.get());
    }

    @Test
    void emptyStreamSurfacesRealModelLoadError() throws Exception {
        // Streaming returns HTTP 200 with an empty body (a runtime shim that hides load
        // failures), while the blocking probe returns the real error. The adapter must
        // surface "failed to load" rather than a vague "no content".
        mock.on("POST", "/api/chat", exchange -> {
            String requestBody = (String) exchange.getAttribute(
                    MockHttpServer.BODY_ATTRIBUTE);
            boolean streaming = requestBody != null && requestBody.contains("\"stream\":true");
            if (streaming) {
                mock.respond(exchange, 200, "");
            } else {
                mock.respond(exchange, 500,
                        "{\"error\":\"Model deepseek-coder:6.7b failed to load\"}");
            }
        });
        AtomicReference<ProviderException> failure = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        provider.stream(new ChatRequest("deepseek-coder:6.7b",
                List.of(ChatMessage.user("hi")), 0, 0), new StreamListener() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onComplete(StreamResult result) {
                        latch.countDown();
                    }

                    @Override
                    public void onError(ProviderException exception) {
                        failure.set(exception);
                        latch.countDown();
                    }
                });
        assertTrue(latch.await(10, TimeUnit.SECONDS), "stream must terminate");
        assertNotNull(failure.get(), "load failure must be reported as an error");
        assertTrue(failure.get().getMessage().toLowerCase().contains("failed to load"),
                failure.get().getMessage());
        assertEquals(ProviderException.Category.INVALID_MODEL, failure.get().category(),
                "a model that cannot be loaded must be classified as INVALID_MODEL");
    }
}
