package ca.spottedleaf.moonrise.common.list;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ReferenceListRemoveParityTestSuite {

    @Test
    void removingTailClearsTailWithoutChangingRemainingEntries() {
        ReferenceList<String> list = listOf("first", "second", "third");

        assertTrue(list.remove("third"));

        assertEquals(2, list.size());
        assertArrayEquals(new Object[]{"first", "second", null}, list.getRawData());
        assertFalse(list.contains("third"));
    }

    @Test
    void removingMiddleMovesTailAndUpdatesReferenceIndex() {
        ReferenceList<String> list = listOf("first", "second", "third");

        assertTrue(list.remove("second"));

        assertEquals(2, list.size());
        assertArrayEquals(new Object[]{"first", "third", null}, list.getRawData());
        assertTrue(list.contains("third"));
        assertTrue(list.remove("third"));
        assertArrayEquals(new Object[]{"first", null, null}, list.getRawData());
    }

    @Test
    void repeatedRemovalsReachEmptyList() {
        ReferenceList<String> list = listOf("first", "second", "third");

        assertTrue(list.remove("first"));
        assertTrue(list.remove("second"));
        assertTrue(list.remove("third"));

        assertEquals(0, list.size());
        assertArrayEquals(new Object[]{null, null, null}, list.getRawData());
        assertFalse(list.remove("missing"));
    }

    private static ReferenceList<String> listOf(String... entries) {
        ReferenceList<String> list = new ReferenceList<>(new String[entries.length]);
        for (String entry : entries) {
            assertTrue(list.add(entry));
        }
        return list;
    }
}
