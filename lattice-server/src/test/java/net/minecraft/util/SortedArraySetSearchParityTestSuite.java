package net.minecraft.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SortedArraySetSearchParityTestSuite {
    private static final Method FIND_INDEX = findIndexMethod();

    @Test
    void emptyNaturalOrderSearchAcceptsNonComparableQuery() throws Exception {
        SortedArraySet<Integer> values = SortedArraySet.create();

        assertEquals(-1, FIND_INDEX.invoke(values, new Object()));
    }

    @Test
    void naturalOrderSearchMatchesArraysBinarySearchAcrossPresentAndMissingValues() throws Exception {
        SortedArraySet<Integer> values = SortedArraySet.create();
        for (int value : new int[] {-100, -7, -1, 0, 3, 8, 21, 55, 100, -7, 0, 8}) {
            values.add(value);
        }

        assertSearchParity(values, Comparator.naturalOrder(), -120, 120);
    }

    @Test
    void customOrderSearchMatchesArraysBinarySearchAcrossRandomInputs() throws Exception {
        Comparator<Integer> comparator = Comparator.reverseOrder();
        SortedArraySet<Integer> values = SortedArraySet.create(comparator);
        Random random = new Random(0x51A77EDL);
        boolean hadDuplicate = false;
        for (int i = 0; i < 500; i++) {
            if (!values.add(random.nextInt(401) - 200)) {
                hadDuplicate = true;
            }
        }
        assertTrue(hadDuplicate, "fixed-seed insertion attempts include repeated values");

        assertSearchParity(values, comparator, -220, 220);
    }

    private static <T> void assertSearchParity(SortedArraySet<T> values, Comparator<T> comparator, int min, int max) throws Exception {
        for (int i = 1; i < values.size; i++) {
            assertTrue(comparator.compare(values.contents[i - 1], values.contents[i]) < 0, "ordered index=" + i);
        }

        for (int candidate = min; candidate <= max; candidate++) {
            @SuppressWarnings("unchecked")
            T query = (T)Integer.valueOf(candidate);
            int expected = Arrays.binarySearch(values.contents, 0, values.size, query, comparator);
            assertEquals(expected, FIND_INDEX.invoke(values, query), "query=" + query);
        }
    }

    private static Method findIndexMethod() {
        try {
            Method method = SortedArraySet.class.getDeclaredMethod("findIndex", Object.class);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
