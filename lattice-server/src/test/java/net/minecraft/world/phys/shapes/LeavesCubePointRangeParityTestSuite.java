package net.minecraft.world.phys.shapes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.Random;
import org.junit.jupiter.api.Test;

class LeavesCubePointRangeParityTestSuite {
    private static final int[] EDGE_VALUES = {
        Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -1_073_741_825, -65_537, -10, -1,
        0, 1, 3, 5, 10, 65_537, 1_073_741_825, Integer.MAX_VALUE - 1, Integer.MAX_VALUE
    };

    @Test
    void nonPositivePartsKeepTheOriginalExceptionAndMessage() {
        for (int parts : new int[] {Integer.MIN_VALUE, -8_192, -1, 0}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new CubePointRange(parts));
            assertEquals("Need at least 1 part", failure.getMessage());
        }
    }

    @Test
    void everyInRangePointForPartsOneThrough8192MatchesOriginalDivisionBits() {
        for (int parts = 1; parts <= 8_192; parts++) {
            CubePointRange range = new CubePointRange(parts);
            assertEquals(parts + 1, range.size());
            for (int value = 0; value <= parts; value++) {
                assertDivisionBits(range, parts, value);
            }
        }
    }

    @Test
    void powersOfTwoThroughOneShiftThirtyMatchDivisionForArbitraryIntValues() {
        Random random = new Random(0xC0BE064L);
        for (int shift = 0; shift <= 30; shift++) {
            int parts = 1 << shift;
            CubePointRange range = new CubePointRange(parts);
            assertEquals(parts + 1, range.size());
            for (int value : EDGE_VALUES) {
                assertDivisionBits(range, parts, value);
            }
            assertDivisionBits(range, parts, -parts);
            assertDivisionBits(range, parts, parts);
            assertDivisionBits(range, parts, parts + 1);
            for (int sample = 0; sample < 8_192; sample++) {
                assertDivisionBits(range, parts, random.nextInt());
            }
        }
    }

    @Test
    void randomPositivePartsAndSignedValuesMatchOriginalDivisionBits() {
        Random random = new Random(0x1EA064L);
        for (int sample = 0; sample < 200_000; sample++) {
            int parts = random.nextInt(Integer.MAX_VALUE) + 1;
            CubePointRange range = new CubePointRange(parts);
            assertDivisionBits(range, parts, random.nextInt());
            assertDivisionBits(range, parts, -1);
            assertDivisionBits(range, parts, parts);
            assertDivisionBits(range, parts, Integer.MIN_VALUE);
            assertDivisionBits(range, parts, Integer.MAX_VALUE);
        }
    }

    @Test
    void nonPowerOfTwoCounterexamplesKeepDivisionRounding() {
        for (int[] pair : new int[][] {{3, 5}, {7, 5}, {10, 3}}) {
            int parts = pair[0];
            int value = pair[1];
            // 这些输入可观察到倒数乘法与原除法之间的一位舍入差异。
            long divisionBits = Double.doubleToRawLongBits((double)value / parts);
            long reciprocalBits = Double.doubleToRawLongBits(value * (1.0 / parts));
            assertNotEquals(divisionBits, reciprocalBits, "parts=" + parts + ", value=" + value);
            CubePointRange range = new CubePointRange(parts);
            assertDivisionBits(range, parts, value);
            assertDivisionBits(range, parts, -value);
            for (int edge : EDGE_VALUES) {
                assertDivisionBits(range, parts, edge);
            }
        }
    }

    @Test
    void maximumPartsKeepSizeOverflowAndUnboundedIndexEvaluation() {
        CubePointRange almostMaximum = new CubePointRange(Integer.MAX_VALUE - 1);
        assertEquals(Integer.MAX_VALUE, almostMaximum.size());
        CubePointRange maximum = new CubePointRange(Integer.MAX_VALUE);
        assertEquals(Integer.MIN_VALUE, maximum.size());
        for (int value : EDGE_VALUES) {
            assertDivisionBits(almostMaximum, Integer.MAX_VALUE - 1, value);
            assertDivisionBits(maximum, Integer.MAX_VALUE, value);
        }
        assertDivisionBits(new CubePointRange(1), 1, Integer.MIN_VALUE);
        assertDivisionBits(new CubePointRange(1), 1, Integer.MAX_VALUE);
    }

    private static void assertDivisionBits(CubePointRange range, int parts, int value) {
        long expected = Double.doubleToRawLongBits((double)value / parts);
        long actual = Double.doubleToRawLongBits(range.getDouble(value));
        if (expected != actual) {
            fail("parts=" + parts + ", value=" + value + ", expectedBits=" + Long.toHexString(expected)
                + ", actualBits=" + Long.toHexString(actual));
        }
    }
}
