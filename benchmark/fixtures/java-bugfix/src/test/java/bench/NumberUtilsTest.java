package bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NumberUtilsTest {
    @Test
    void sumsInclusiveRange() {
        assertEquals(10, NumberUtils.sumInclusive(1, 4));
    }

    @Test
    void sumsSingleValue() {
        assertEquals(1, NumberUtils.sumInclusive(1, 1));
    }

    @Test
    void handlesEmptyRange() {
        assertEquals(0, NumberUtils.sumInclusive(5, 4));
    }

    @Test
    void handlesNegativeRange() {
        assertEquals(-3, NumberUtils.sumInclusive(-3, 2));
    }
}
