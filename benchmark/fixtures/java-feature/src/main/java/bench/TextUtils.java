package bench;

/** Text helpers used by the benchmark feature scenario. */
public final class TextUtils {
    private TextUtils() {
    }

    /**
     * Trims the input, splits it on one or more whitespace characters, joins words
     * with a single space, and uppercases the first character of every word while
     * preserving the remaining characters of each word.
     *
     * <p>Examples: {@code "hello world"} -> {@code "Hello World"};
     * {@code "  multiple   spaces "} -> {@code "Multiple Spaces"};
     * {@code "hELLO wORLD"} -> {@code "HELLO WORLD"}; {@code ""} -> {@code ""}.</p>
     */
    public static String capitalizeWords(String input) {
        throw new UnsupportedOperationException("capitalizeWords is not implemented");
    }
}
