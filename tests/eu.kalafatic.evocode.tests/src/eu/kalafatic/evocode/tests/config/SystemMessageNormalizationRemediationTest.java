package eu.kalafatic.evocode.tests.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
import eu.kalafatic.evocode.config.provider.SystemMessageNormalizer;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for OpenAI-compatible system-message normalization: a single
 * leading system message contains every original system section in content order,
 * non-system messages keep their exact order/tool payloads, and Ollama compatibility
 * is unchanged.
 */
class SystemMessageNormalizationRemediationTest {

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

    private OpenAiCompatibleProvider openAi() {
        return new OpenAiCompatibleProvider("llamacpp", "Llama.cpp test", mock.baseUrl(),
                () -> "sk-test", Duration.ofSeconds(5));
    }

    private OllamaProvider ollama() {
        return new OllamaProvider("ollama", "Ollama test", mock.baseUrl(),
                Duration.ofSeconds(5));
    }

    private JsonNode requestBody(int index) throws Exception {
        return MAPPER.readTree(mock.requests().get(index).body());
    }

    @Test
    void mergesMultipleSystemMessagesIntoOneLeadingSystemPreservingContentOrder() {
        List<ChatMessage> normalized = SystemMessageNormalizer.normalize(List.of(
                ChatMessage.system("First system section."),
                ChatMessage.system("Second system section."),
                ChatMessage.system("Third system section."),
                ChatMessage.user("Hello")));
        assertEquals(2, normalized.size());
        assertEquals("system", normalized.get(0).role().name().toLowerCase());
        assertEquals("First system section.\n\nSecond system section.\n\nThird system section.",
                normalized.get(0).content());
        assertEquals("Hello", normalized.get(1).content());
    }

    @Test
    void movesLateSystemMessageToBeginningWhilePreservingConversationOrder() {
        List<ChatMessage> normalized = SystemMessageNormalizer.normalize(List.of(
                ChatMessage.system("System A"),
                ChatMessage.user("question"),
                ChatMessage.assistant("answer"),
                ChatMessage.system("System B")));
        assertEquals(3, normalized.size());
        assertEquals("system", normalized.get(0).role().name().toLowerCase());
        assertEquals("System A\n\nSystem B", normalized.get(0).content());
        assertEquals("question", normalized.get(1).content());
        assertEquals("answer", normalized.get(2).content());
    }

    @Test
    void leavesConversationWithoutSystemMessagesUnchanged() {
        List<ChatMessage> original = List.of(ChatMessage.user("a"),
                ChatMessage.assistant("b"), ChatMessage.tool("call-1", "result"));
        List<ChatMessage> normalized = SystemMessageNormalizer.normalize(original);
        assertEquals(original, normalized);
    }

    @Test
    void handlesNullAndEmptyMessageLists() {
        assertTrue(SystemMessageNormalizer.normalize(null).isEmpty());
        assertTrue(SystemMessageNormalizer.normalize(List.of()).isEmpty());
    }

    @Test
    void preservesToolCallsToolIdsAndImagesOfNonSystemMessages() {
        ChatMessage assistant = new ChatMessage(
                eu.kalafatic.evocode.core.model.MessageRole.ASSISTANT, "calling",
                List.of("data:image/png;base64,AAE="),
                List.of(new ToolCallSpec("call_9", "read_file", "{\"path\":\"a\"}")), null);
        ChatMessage tool = ChatMessage.tool("call_9", "contents");
        List<ChatMessage> normalized = SystemMessageNormalizer.normalize(
                List.of(ChatMessage.system("S1"), ChatMessage.system("S2"), assistant, tool));
        assertEquals(3, normalized.size());
        assertEquals(assistant, normalized.get(1));
        assertEquals(tool, normalized.get(2));
        assertEquals("S1\n\nS2", normalized.get(0).content());
    }

    @Test
    void openAiCompatibleSendsSingleLeadingSystemMessageWithAllSections() throws Exception {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}"));
        openAi().complete(new ChatRequest("qwen3.8", List.of(
                ChatMessage.system("System prompt"),
                ChatMessage.system("Agent profile"),
                ChatMessage.system("Conversation profile"),
                ChatMessage.user("Task: fix the bug")), 0.2, 64));
        JsonNode messages = requestBody(0).path("messages");
        assertEquals(2, messages.size(), messages.toString());
        assertEquals("system", messages.get(0).path("role").asText());
        assertEquals("System prompt\n\nAgent profile\n\nConversation profile",
                messages.get(0).path("content").asText());
        assertEquals("user", messages.get(1).path("role").asText());
        assertEquals("Task: fix the bug", messages.get(1).path("content").asText());
    }

    @Test
    void openAiCompatibleHoistsLateSystemMessageBeforeUserHistory() throws Exception {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}"));
        openAi().complete(new ChatRequest("qwen3.8", List.of(
                ChatMessage.system("Initial system"),
                ChatMessage.user("first user"),
                ChatMessage.assistant("first answer"),
                ChatMessage.system("Conversation history so far: summary"),
                ChatMessage.user("follow-up")), 0.2, 64));
        JsonNode messages = requestBody(0).path("messages");
        assertEquals(4, messages.size(), messages.toString());
        assertEquals("Initial system\n\nConversation history so far: summary",
                messages.get(0).path("content").asText());
        assertEquals("first user", messages.get(1).path("content").asText());
        assertEquals("first answer", messages.get(2).path("content").asText());
        assertEquals("follow-up", messages.get(3).path("content").asText());
    }

    @Test
    void openAiCompatibleStreamingNormalizesSystemMessages() throws Exception {
        mock.on("POST", "/chat/completions", exchange -> mock.respondSse(exchange,
                "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},"
                        + "\"finish_reason\":null}]}\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n"
                        + "data: [DONE]\n"));
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<StreamResult> result = new AtomicReference<>();
        openAi().stream(new ChatRequest("qwen3.8", List.of(
                ChatMessage.system("System A"),
                ChatMessage.system("System B"),
                ChatMessage.user("hi")), 0.2, 32),
                new StreamListener() {
                    @Override public void onToken(String token) { }
                    @Override public void onComplete(StreamResult streamResult) {
                        result.set(streamResult);
                        latch.countDown();
                    }
                    @Override public void onError(eu.kalafatic.evocode.config.provider.ProviderException error) {
                        latch.countDown();
                    }
                });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals("ok", result.get().response().content());
        JsonNode messages = requestBody(0).path("messages");
        assertEquals(2, messages.size(), messages.toString());
        assertEquals("System A\n\nSystem B", messages.get(0).path("content").asText());
        assertEquals("hi", messages.get(1).path("content").asText());
    }

    @Test
    void ollamaCompatibleStillReceivesMergedSystemContentAndRequestOptions() throws Exception {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\"}"));
        ollama().complete(new ChatRequest("qwen3", List.of(
                ChatMessage.system("System one"),
                ChatMessage.system("System two"),
                ChatMessage.user("hi")), 0.2, 64));
        JsonNode body = requestBody(0);
        JsonNode messages = body.path("messages");
        assertEquals(2, messages.size(), messages.toString());
        assertEquals("system", messages.get(0).path("role").asText());
        assertEquals("System one\n\nSystem two", messages.get(0).path("content").asText());
        assertEquals("user", messages.get(1).path("role").asText());
        assertEquals(64, body.path("options").path("num_predict").asInt());
        assertEquals(0.2, body.path("options").path("temperature").asDouble(), 0.0001);
    }

    @Test
    void ollamaCompatibilityPreservesVisionToolsAndNonSystemOrder() throws Exception {
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"done\":true,\"done_reason\":\"stop\"}"));
        ollama().complete(new ChatRequest("llava", List.of(
                ChatMessage.system("System A"),
                ChatMessage.user("look", List.of("data:image/png;base64,AAE=")),
                ChatMessage.system("System B")), 0.2, 64,
                List.of(new ToolSchema("read_file", "Read",
                        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}"))));
        JsonNode body = requestBody(0);
        JsonNode messages = body.path("messages");
        assertEquals(2, messages.size(), messages.toString());
        assertEquals("System A\n\nSystem B", messages.get(0).path("content").asText());
        assertEquals("user", messages.get(1).path("role").asText());
        assertTrue(messages.get(1).path("images").isArray());
        assertEquals("AAE=", messages.get(1).path("images").get(0).asText());
        assertTrue(body.path("tools").isArray());
        assertEquals("read_file", body.path("tools").get(0).path("function").path("name").asText());
        assertFalse(body.toString().contains("data:image/png"));
    }
}
