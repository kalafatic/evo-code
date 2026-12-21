package bench;

/** Small numeric helpers used by the benchmark bug-fix scenario. */
public final class NumberUtils {
    private NumberUtils() {
    }

    /**
     * Returns the sum of every integer from {@code start} through {@code end},
     * inclusive. Returns {@code 0} when {@code start > end}.
     */
    public static int sumInclusive(int start, int end) {
        int sum = 0;
        for (int i = start; i < end; i++) {
            sum += i;
        }
        return sum;
    }
}
