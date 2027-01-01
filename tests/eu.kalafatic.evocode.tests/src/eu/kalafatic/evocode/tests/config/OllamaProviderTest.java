package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.provider.ToolCallSpec;
import eu.kalafatic.evocode.config.provider.ToolSchema;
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
                eu.kalafatic.evocode.config.provider.ProviderException.class,
                () -> provider.complete(new ChatRequest("m", List.of(ChatMessage.user("x")), 0, 0)));
        assertTrue(e.getMessage().contains("500"));
    }

    @Test
    void sendsBoundedDefaultNumPredictForDirectChatAndHonorsExplicitLimit() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":1,\"eval_count\":1}"));
        provider.complete(new ChatRequest("qwen3", List.of(ChatMessage.user("hi")), 0, 0));
        MockHttpServer.Request defaultRequest = mock.requests().get(0);
        assertTrue(defaultRequest.body().contains("\"num_predict\":" + OllamaProvider.DEFAULT_MAX_PREDICT),
                "direct chat must not inherit a tiny runtime default token limit: "
                        + defaultRequest.body());

        provider.complete(new ChatRequest("qwen3", List.of(ChatMessage.user("hi")), 0, 64));
        MockHttpServer.Request explicitRequest = mock.requests().get(1);
        assertTrue(explicitRequest.body().contains("\"num_predict\":64"),
                "explicit maxTokens must override the default: " + explicitRequest.body());
    }

    @Test
    void configuredMaxPredictOverridesDefaultForDirectChat() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":1,\"eval_count\":1}"));
        provider.updateConfiguration(java.util.Map.of("num_predict", "4096"));
        provider.complete(new ChatRequest("qwen3", List.of(ChatMessage.user("hi")), 0, 0));
        assertTrue(mock.requests().get(0).body().contains("\"num_predict\":4096"),
                mock.requests().get(0).body());
    }

    @Test
    void sendsImagesForVisionModels() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"saw it\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":1,\"eval_count\":1}"));
        provider.complete(new ChatRequest("llava", List.of(
                ChatMessage.user("describe", List.of("data:image/png;base64,AAE=",
                        "QUJD"))), 0, 0));
        MockHttpServer.Request request = mock.requests().get(0);
        assertTrue(request.body().contains("\"images\":[\"AAE=\",\"QUJD\"]"),
                "Ollama /api/chat expects raw base64 in images (data URLs are rejected): "
                        + request.body());
        assertFalse(request.body().contains("data:image/"), request.body());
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
    void sendsNativeToolsAndParsesToolCalls() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"tool_calls\":[{\"id\":\"call_1\",\"function\":{\"name\":"
                        + "\"read_file\",\"arguments\":{\"path\":\"README.md\"}}}]},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":4,\"eval_count\":2}"));
        ChatRequest request = new ChatRequest("qwen3", List.of(ChatMessage.user("hi")),
                0.0, 64, List.of(new ToolSchema("read_file", "Read a file",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}")));
        ChatResponse response = provider.complete(request);
        MockHttpServer.Request body = mock.requests().get(0);
        assertTrue(body.body().contains("\"tools\""), body.body());
        assertTrue(body.body().contains("\"read_file\""), body.body());
        assertTrue(response.hasToolCalls());
        ToolCallSpec call = response.toolCalls().get(0);
        assertEquals("call_1", call.id());
        assertEquals("read_file", call.name());
        assertEquals("{\"path\":\"README.md\"}", call.argumentsJson());
    }

    @Test
    void streamingParsesNativeToolCalls() throws Exception {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"tool_calls\":[{\"function\":{\"name\":\"list_files\","
                        + "\"arguments\":{\"path\":\".\"}}}]},\"done\":false}\n"
                        + "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},"
                        + "\"done\":true,\"done_reason\":\"stop\","
                        + "\"prompt_eval_count\":3,\"eval_count\":1}\n"));
        AtomicReference<StreamResult> result = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        ChatRequest request = new ChatRequest("qwen3", List.of(ChatMessage.user("hi")),
                0.0, 64, List.of(new ToolSchema("list_files", "List files",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}")));
        provider.stream(request, new StreamListener() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(StreamResult streamResult) {
                result.set(streamResult);
                latch.countDown();
            }

            @Override
            public void onError(ProviderException error) {
                latch.countDown();
            }
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertNotNull(result.get());
        assertTrue(result.get().response().hasToolCalls());
        assertEquals("list_files", result.get().response().toolCalls().get(0).name());
        assertEquals("{\"path\":\".\"}",
                result.get().response().toolCalls().get(0).argumentsJson());
    }

    @Test
    void toolResultMessagesRoundTripToolCallId() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"done\"},"
                        + "\"done\":true,\"done_reason\":\"stop\"}"));
        provider.complete(new ChatRequest("qwen3", List.of(
                ChatMessage.assistant("", List.of(new ToolCallSpec("call_1",
                        "read_file", "{\"path\":\"x\"}"))),
                ChatMessage.tool("call_1", "file content")), 0.0, 64));
        String body = mock.requests().get(0).body();
        assertTrue(body.contains("\"tool_calls\""), body);
        assertTrue(body.contains("\"tool_call_id\":\"call_1\""), body);
        assertTrue(body.contains("\"role\":\"tool\""), body);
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
