package eu.kalafatic.evocode.tests.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
import eu.kalafatic.evocode.config.provider.ToolCallSpec;
import eu.kalafatic.evocode.config.provider.ToolSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for OpenAI-compatible context-window discovery (llama.cpp
 * publishes the effective runtime {@code meta.n_ctx}) and native tool-call/result
 * serialization that the agent loop relies on.
 */
class ProviderContextWindowRemediationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private MockHttpServer mock;

    @BeforeEach
    void setUp() throws IOException {
        mock = MockHttpServer.start();
    }

    @AfterEach
    void tearDown() {
        mock.close();
    }

    private OpenAiCompatibleProvider provider() {
        return new OpenAiCompatibleProvider("llamacpp", "llama.cpp test",
                mock.baseUrl(), () -> "sk-test", Duration.ofSeconds(5));
    }

    @Test
    void llamaCppRuntimeContextIsPreferredOverTrainingContext() throws Exception {
        mock.on("GET", "/models", exchange -> mock.respond(exchange, 200,
                "{\"object\":\"list\",\"data\":[{\"id\":\"qwen3.8-bench-32k:latest\","
                        + "\"object\":\"model\",\"owned_by\":\"llamacpp\",\"meta\":{"
                        + "\"n_ctx\":32768,\"n_ctx_train\":262144,\"n_embd\":5120}}]}"));
        var models = provider().listModels();
        assertEquals(1, models.size());
        assertEquals("qwen3.8-bench-32k:latest", models.get(0).id());
        assertEquals(32768, models.get(0).contextWindowTokens());
    }

    @Test
    void openAiContextLengthMetadataFallbacksAreRecognized() throws Exception {
        mock.on("GET", "/models", exchange -> mock.respond(exchange, 200,
                "{\"data\":["
                        + "{\"id\":\"m1\",\"context_length\":16384},"
                        + "{\"id\":\"m2\",\"context_window\":8192},"
                        + "{\"id\":\"m3\",\"model_info\":{\"llama.context_length\":4096}},"
                        + "{\"id\":\"m4\"}]}"));
        var models = provider().listModels();
        assertEquals(4, models.size());
        assertEquals(16384, models.get(0).contextWindowTokens());
        assertEquals(8192, models.get(1).contextWindowTokens());
        assertEquals(4096, models.get(2).contextWindowTokens());
        assertEquals(0, models.get(3).contextWindowTokens(),
                "unknown metadata stays unknown until configuration provides it");
    }

    @Test
    void runtimeConfigurationContextOverrideWinsOverPublishedMetadata() throws Exception {
        mock.on("GET", "/models", exchange -> mock.respond(exchange, 200,
                "{\"data\":[{\"id\":\"m1\",\"meta\":{\"n_ctx\":4096}}]}"));
        OpenAiCompatibleProvider provider = provider();
        provider.updateConfiguration(Map.of("contextWindowTokens", "32768"));
        assertEquals(32768, provider.listModels().get(0).contextWindowTokens());

        OpenAiCompatibleProvider provider2 = provider();
        provider2.updateConfiguration(Map.of("num_ctx", "32768"));
        assertEquals(32768, provider2.listModels().get(0).contextWindowTokens());
    }

    @Test
    void nativeToolCallsAndResultsSerializeWithMatchingIds() throws Exception {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"},"
                        + "\"finish_reason\":\"tool_calls\"}]}"));
        ToolCallSpec call = new ToolCallSpec("call-7", "read_file",
                "{\"path\":\"project/a.txt\"}");
        provider().complete(new ChatRequest("qwen3.8", List.of(
                ChatMessage.system("System"),
                ChatMessage.user("Task: inspect"),
                ChatMessage.assistant("", List.of(call)),
                ChatMessage.tool("call-7", "ALPHA")), 0.2, 64,
                List.of(new ToolSchema("read_file", "Read a file",
                        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}"))));
        JsonNode body = MAPPER.readTree(mock.requests().get(0).body());
        JsonNode messages = body.path("messages");
        assertEquals(4, messages.size(), messages.toString());
        JsonNode assistant = messages.get(2);
        assertEquals("assistant", assistant.path("role").asText());
        assertEquals("tool_calls", assistant.has("tool_calls") ? "tool_calls" : "");
        assertEquals("call-7", assistant.path("tool_calls").get(0).path("id").asText());
        assertEquals("read_file", assistant.path("tool_calls").get(0)
                .path("function").path("name").asText());
        JsonNode tool = messages.get(3);
        assertEquals("tool", tool.path("role").asText());
        assertEquals("call-7", tool.path("tool_call_id").asText());
        assertEquals("ALPHA", tool.path("content").asText());
        assertTrue(body.path("tools").isArray());
        assertEquals("read_file", body.path("tools").get(0).path("function").path("name")
                .asText());
    }
}
