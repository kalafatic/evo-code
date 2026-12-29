package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.EnrProvider;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
import eu.kalafatic.evocode.config.provider.ReasoningConfig;
import eu.kalafatic.evocode.config.runtime.RuntimeAdapterFactory;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistration;
import eu.kalafatic.evocode.config.runtime.RuntimeType;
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
 * Provider-compatible model reasoning disable/config: Ollama {@code think},
 * OpenAI-compatible {@code reasoning_effort}, ENR reasoning fields, runtime registration
 * propagation and effective-setting diagnostics.
 */
class ReasoningConfigTest {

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
    void effectiveSettingParsingIsProviderNeutral() {
        assertEquals("provider-default", ReasoningConfig.effectiveValue(Map.of()));
        assertEquals("disabled", ReasoningConfig.effectiveValue(Map.of("reasoning", "off")));
        assertEquals("disabled", ReasoningConfig.effectiveValue(Map.of("reasoning", "disabled")));
        assertEquals("disabled", ReasoningConfig.effectiveValue(
                Map.of("reasoning_effort", "none")));
        assertEquals("low", ReasoningConfig.effectiveValue(Map.of("reasoning", "low")));
        assertEquals("high", ReasoningConfig.effectiveValue(
                Map.of("reasoning", "enabled", "reasoningEffort", "HIGH")));
    }

    @Test
    void ollamaDisablesOrLevelsThinking() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\"}"));
        OllamaProvider provider = new OllamaProvider("ollama", "Ollama", mock.baseUrl(),
                Duration.ofSeconds(5));

        provider.updateConfiguration(Map.of("reasoning", "disabled"));
        provider.complete(new ChatRequest("qwen3-14b", List.of(ChatMessage.user("hi")), 0, 0));
        String disabledBody = mock.requests().get(0).body();
        assertTrue(disabledBody.contains("\"think\":false"), disabledBody);

        provider.updateConfiguration(Map.of("reasoning", "medium"));
        provider.complete(new ChatRequest("qwen3-14b", List.of(ChatMessage.user("hi")), 0, 0));
        String effortBody = mock.requests().get(1).body();
        assertTrue(effortBody.contains("\"think\":\"medium\""), effortBody);
        assertEquals("medium", provider.getConfiguration().get("reasoning"));
    }

    @Test
    void openAiCompatibleMapsReasoningEffort() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}],\"usage\":{}}"));
        OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider("deepseek",
                "DeepSeek", mock.baseUrl(), () -> "sk-test", Duration.ofSeconds(5));
        provider.updateConfiguration(Map.of("reasoning", "disabled"));
        provider.complete(new ChatRequest("deepseek-chat", List.of(ChatMessage.user("hi")),
                0, 0));
        String body = mock.requests().get(0).body();
        assertTrue(body.contains("\"reasoning_effort\":\"none\""), body);
    }

    @Test
    void enrCarriesReasoningFields() throws IOException {
        mock.on("POST", "/enr/v1/chat", exchange -> mock.respond(exchange, 200,
                "{\"content\":\"ok\",\"finishReason\":\"stop\"}"));
        EnrProvider provider = new EnrProvider("enr", "ENR", mock.baseUrl(),
                Duration.ofSeconds(5));
        provider.updateConfiguration(Map.of("reasoning", "disabled"));
        provider.complete(new ChatRequest("evo:latest", List.of(ChatMessage.user("hi")),
                0, 0));
        String body = mock.requests().get(0).body();
        assertTrue(body.contains("\"reasoning\":false"), body);
        assertEquals("disabled", ReasoningConfig.effectiveValue(provider.getConfiguration()));
    }

    @Test
    void runtimeAdapterFactoryAppliesRegistrationConfiguration() throws IOException {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\"}"));
        RuntimeRegistration registration = new RuntimeRegistration("ollama",
                "Ollama", RuntimeType.OLLAMA, mock.baseUrl(), true, false,
                Map.of("reasoning", "disabled"));
        var adapter = new RuntimeAdapterFactory().create(registration, () -> null, () -> null);
        assertTrue(adapter instanceof OllamaProvider);
        assertEquals("disabled", adapter.getConfiguration().get("reasoning"));
        adapter.complete(new ChatRequest("qwen3", List.of(ChatMessage.user("hi")), 0, 0));
        assertTrue(mock.requests().get(0).body().contains("\"think\":false"),
                mock.requests().get(0).body());
    }
}
