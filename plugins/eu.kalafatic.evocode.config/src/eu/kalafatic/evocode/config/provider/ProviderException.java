package eu.kalafatic.evocode.config.provider;

/**
 * Thrown when a provider operation fails (connection, parsing, configuration).
 *
 * <p>Carries a machine-readable {@link Category} so callers can decide whether to
 * retry, and so an HTTP 401 is never misreported as an empty model response.</p>
 */
public class ProviderException extends RuntimeException {

    /** Provider error classification (independent of any provider's wire format). */
    public enum Category {
        /** Credentials rejected or authorization header wrong. */
        AUTHENTICATION_FAILED,
        /** Rate limited or throttled. */
        RATE_LIMITED,
        /** Provider/service unreachable or returned a server error. */
        PROVIDER_UNAVAILABLE,
        /** Request timed out (connect, header or body). */
        REQUEST_TIMEOUT,
        /** The model exhausted its context window. */
        CONTEXT_LENGTH_EXCEEDED,
        /** The requested model does not exist / is not available. */
        INVALID_MODEL,
        /** The request was malformed or rejected by the provider. */
        INVALID_REQUEST,
        /** The response stream ended prematurely. */
        STREAM_INTERRUPTED,
        /** The provider produced no usable content and no tool call. */
        RESPONSE_EMPTY,
        /** A tool call was present but invalid/unparseable. */
        TOOL_CALL_INVALID,
        /** Anything not covered above. */
        UNKNOWN_PROVIDER_ERROR
    }

    private final Category category;

    public ProviderException(String message) {
        this(message, null, Category.UNKNOWN_PROVIDER_ERROR);
    }

    public ProviderException(String message, Throwable cause) {
        this(message, cause, Category.UNKNOWN_PROVIDER_ERROR);
    }

    public ProviderException(String message, Category category) {
        this(message, null, category);
    }

    public ProviderException(String message, Throwable cause, Category category) {
        super(message, cause);
        this.category = category == null ? Category.UNKNOWN_PROVIDER_ERROR : category;
    }

    public Category category() {
        return category;
    }

    /** True when a bounded retry is reasonable for this failure. */
    public boolean isRetryable() {
        return switch (category) {
            case RATE_LIMITED, PROVIDER_UNAVAILABLE, REQUEST_TIMEOUT,
                    STREAM_INTERRUPTED -> true;
            default -> false;
        };
    }
}
