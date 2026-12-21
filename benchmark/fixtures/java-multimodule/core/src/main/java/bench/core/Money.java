package bench.core;

/** Currency formatting shared by all modules. */
public final class Money {
    private Money() {
    }

    /**
     * Formats an amount in cents as a US-dollar amount.
     * Examples: {@code 350 -> "$3.50"}, {@code 0 -> "$0.00"},
     * {@code -25 -> "-$0.25"}, {@code 100000 -> "$1000.00"}.
     */
    public static String formatCents(long cents) {
        throw new UnsupportedOperationException("formatCents is not implemented");
    }
}
