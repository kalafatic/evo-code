package bench.app;

import bench.core.Money;

/** Receipt line rendering used by the multi-module feature scenario. */
public final class Receipt {
    private Receipt() {
    }

    /**
     * Renders one receipt line as {@code "<item>: <formatted amount>"}, for
     * example {@code "Coffee: $3.50"}.
     */
    public static String totalLine(String item, long cents) {
        return item + ": " + Money.formatCents(cents);
    }
}
