package bench;

/** Discount arithmetic used by the benchmark test-generation scenario. */
public final class DiscountCalculator {
    private DiscountCalculator() {
    }

    /**
     * Applies a whole-number percentage discount to a price in cents.
     * Valid inputs: {@code priceCents >= 0} and {@code 0 <= percent <= 100}.
     * Invalid inputs throw {@link IllegalArgumentException}.
     * The discounted price is rounded to the nearest cent
     * ({@code Math.round(priceCents * (100 - percent) / 100.0)}).
     */
    public static long applyDiscount(long priceCents, int percent) {
        if (priceCents < 0) {
            throw new IllegalArgumentException("priceCents must be >= 0");
        }
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent must be between 0 and 100");
        }
        return Math.round(priceCents * (100 - percent) / 100.0);
    }
}
