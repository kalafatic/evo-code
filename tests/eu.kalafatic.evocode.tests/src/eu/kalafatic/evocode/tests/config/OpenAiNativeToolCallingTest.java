package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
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
 * Native function-calling for the OpenAI-compatible adapter: a {@code tools} schema is
 * sent when the request carries one, and native {@code tool_calls} responses (complete and
 * streaming, with argument fragments across delta chunks) are normalized into
 * {@link ToolCallSpec}s preserving call ids, ordering and arguments.
 */
class OpenAiNativeToolCallingTest {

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
        return new OpenAiCompatibleProvider("deepseek", "DeepSeek", mock.baseUrl(),
                () -> "sk-test", Duration.ofSeconds(5));
    }

    private ChatRequest requestWithTools() {
        List<ToolSchema> tools = List.of(new ToolSchema("read_file",
                "Read a file", "{\"type\":\"object\",\"properties\":{\"path\":"
                + "{\"type\":\"string\"}},\"required\":[\"path\"]}"));
        return new ChatRequest("deepseek-v4-pro", List.of(ChatMessage.user("hi")),
                0.0, 128, tools);
    }

    @Test
    void sendsToolsSchemaWhenRequested() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"},"
                        + "\"finish_reason\":\"tool_calls\"}]}"));
        provider().complete(requestWithTools());
        MockHttpServer.Request request = mock.requests().get(0);
        assertTrue(request.body().contains("\"tools\""), request.body());
        assertTrue(request.body().contains("\"read_file\""), request.body());
        assertTrue(request.body().contains("\"tool_choice\":\"auto\""), request.body());
    }

    @Test
    void omitsToolsWhenRequestHasNone() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}"));
        provider().complete(new ChatRequest("deepseek-v4-pro",
                List.of(ChatMessage.user("hi")), 0.0, 128));
        assertFalse(mock.requests().get(0).body().contains("\"tools\""),
                "must not send an empty tools array");
    }

    @Test
    void parsesNativeToolCallsFromCompleteResponse() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"read_file\",\"arguments\":"
                        + "\"{\\\"path\\\":\\\"README.md\\\"}\"}}]},"
                        + "\"finish_reason\":\"tool_calls\"}],"
                        + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3}}"));
        ChatResponse response = provider().complete(requestWithTools());
        assertTrue(response.hasToolCalls());
        ToolCallSpec call = response.toolCalls().get(0);
        assertEquals("call_1", call.id());
        assertEquals("read_file", call.name());
        assertEquals("{\"path\":\"README.md\"}", call.argumentsJson());
    }

    @Test
    void parsesMultipleNativeToolCallsInOrder() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"tool_calls\":["
                        + "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":"
                        + "\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"a\\\"}\"}},"
                        + "{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":"
                        + "\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"b\\\"}\"}}]},"
                        + "\"finish_reason\":\"tool_calls\"}]}"));
        ChatResponse response = provider().complete(requestWithTools());
        assertEquals(2, response.toolCalls().size());
        assertEquals("c1", response.toolCalls().get(0).id());
        assertEquals("c2", response.toolCalls().get(1).id());
        assertEquals("{\"path\":\"b\"}", response.toolCalls().get(1).argumentsJson());
    }

    @Test
    void accumulatesStreamingToolCallFragmentsAcrossChunks() throws Exception {
        mock.on("POST", "/chat/completions", exchange -> mock.respondSse(exchange,
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"id\":\"call_9\",\"type\":\"function\",\"function\":"
                        + "{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"\"}}]},"
                        + "\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"README.md\\\"}\"}}]},"
                        + "\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":"
                        + "\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n"));
        AtomicReference<StreamResult> result = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        provider().stream(requestWithTools(), new StreamListener() {
            @Override
            public void onToken(String text) {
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
        });
        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertTrue(result.get() != null, "stream must complete");
        assertTrue(result.get().response().hasToolCalls());
        ToolCallSpec call = result.get().response().toolCalls().get(0);
        assertEquals("call_9", call.id());
        assertEquals("read_file", call.name());
        assertEquals("{\"path\":\"README.md\"}", call.argumentsJson());
    }

    @Test
    void reasoningContentAndToolCallAreBothPreserved() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"reasoning_content\":\"thinking\","
                        + "\"tool_calls\":[{\"id\":\"r1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"read_file\",\"arguments\":"
                        + "\"{\\\"path\\\":\\\"x\\\"}\"}}]},"
                        + "\"finish_reason\":\"tool_calls\"}]}"));
        ChatResponse response = provider().complete(requestWithTools());
        assertTrue(response.hasToolCalls());
        assertTrue(response.reasoningTokens() >= 1, "reasoning must be recorded");
        assertEquals("read_file", response.toolCalls().get(0).name());
    }

    @Test
    void toolResultMessageRoundTripsToolCallId() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"done\"},"
                        + "\"finish_reason\":\"stop\"}]}"));
        List<ChatMessage> messages = List.of(
                ChatMessage.assistant("", List.of(new ToolCallSpec("call_1",
                        "read_file", "{\"path\":\"x\"}"))),
                ChatMessage.tool("call_1", "file contents"));
        provider().complete(new ChatRequest("deepseek-v4-pro", messages, 0.0, 128));
        String body = mock.requests().get(0).body();
        assertTrue(body.contains("\"tool_calls\""), body);
        assertTrue(body.contains("\"tool_call_id\":\"call_1\""), body);
        assertTrue(body.contains("\"role\":\"tool\""), body);
    }
}
