package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.OpenAiCompatibleProvider;
import eu.kalafatic.evocode.config.provider.ProviderException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HTTP error classification and bounded retry of the OpenAI-compatible adapter.
 * A 401 must be reported as AUTHENTICATION_FAILED and never retried; 429/5xx are
 * classified and retried a bounded number of times.
 */
class ProviderErrorClassificationTest {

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
                () -> "sk-test-secret", Duration.ofSeconds(5));
    }

    private ChatRequest request() {
        return new ChatRequest("deepseek-v4-pro", List.of(ChatMessage.user("hi")), 0, 0);
    }

    @Test
    void authenticationFailureIsClassifiedAndNotRetried() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 401,
                "{\"error\":{\"message\":\"Authentication Fails (governor)\","
                        + "\"type\":\"authentication_error\",\"code\":\"authentication_error\"}}"));
        ProviderException error = assertThrows(ProviderException.class,
                () -> provider().complete(request()));
        assertEquals(ProviderException.Category.AUTHENTICATION_FAILED, error.category());
        assertEquals(1, mock.requests().size(), "401 must never be retried");
    }

    @Test
    void rateLimitIsClassifiedAndRetried() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 429,
                "{\"error\":{\"message\":\"rate limited\",\"type\":\"rate_limit\"}}"));
        ProviderException error = assertThrows(ProviderException.class,
                () -> provider().complete(request()));
        assertEquals(ProviderException.Category.RATE_LIMITED, error.category());
        assertTrue(mock.requests().size() >= 2, "429 must be retried");
    }

    @Test
    void serverErrorIsClassifiedAndRetried() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 500,
                "{\"error\":{\"message\":\"boom\"}}"));
        ProviderException error = assertThrows(ProviderException.class,
                () -> provider().complete(request()));
        assertEquals(ProviderException.Category.PROVIDER_UNAVAILABLE, error.category());
        assertTrue(mock.requests().size() >= 2, "5xx must be retried");
    }

    @Test
    void invalidModelIsClassified() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 404,
                "{\"error\":{\"message\":\"Model Not Exist\"}}"));
        ProviderException error = assertThrows(ProviderException.class,
                () -> provider().complete(request()));
        assertEquals(ProviderException.Category.INVALID_MODEL, error.category());
    }

    @Test
    void contextLengthErrorIsClassified() throws IOException {
        mock.on("POST", "/chat/completions", exchange -> mock.respond(exchange, 400,
                "{\"error\":{\"message\":\"This model's maximum context length is exceeded\"}}"));
        ProviderException error = assertThrows(ProviderException.class,
                () -> provider().complete(request()));
        assertEquals(ProviderException.Category.CONTEXT_LENGTH_EXCEEDED, error.category());
    }

    @Test
    void retryableFlagIsExposedOnTheException() {
        assertTrue(new ProviderException("x", ProviderException.Category.RATE_LIMITED).isRetryable());
        assertTrue(new ProviderException("x", ProviderException.Category.PROVIDER_UNAVAILABLE).isRetryable());
        assertTrue(new ProviderException("x", ProviderException.Category.REQUEST_TIMEOUT).isRetryable());
        assertTrue(!new ProviderException("x", ProviderException.Category.AUTHENTICATION_FAILED).isRetryable());
    }
}
