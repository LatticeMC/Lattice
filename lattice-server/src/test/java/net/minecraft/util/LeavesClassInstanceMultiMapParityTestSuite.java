package net.minecraft.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class LeavesClassInstanceMultiMapParityTestSuite {

    @Test
    void unsupportedAndNullTypesKeepTheirOriginalFailuresOnEmptyAndPopulatedMaps() {
        ClassInstanceMultiMap<BaseValue> values = new ClassInstanceMultiMap<>(BaseValue.class);
        assertInvalidTypes(values);
        assertTrue(values.find(BaseValue.class).isEmpty());
        assertTrue(values.find(LeafValue.class).isEmpty());
        assertInvalidTypes(values);

        assertTrue(values.add(new LeafValue()));
        assertInvalidTypes(values);
        assertFalse(values.add(null));
        assertFalse(values.remove(null));
        assertThrows(NullPointerException.class, () -> values.contains(null));
        assertEquals(1, values.size());
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> values.contains("unrelated"));
        assertEquals("Don't know how to search for " + String.class, failure.getMessage());

        // 构造器原本允许 null；find 必须先执行原有类型守卫，不能命中 null 键后返回集合。
        ClassInstanceMultiMap<Object> nullBase = new ClassInstanceMultiMap<>(null);
        assertThrows(NullPointerException.class, () -> nullBase.find(null));
        assertThrows(NullPointerException.class, () -> nullBase.find(Object.class));
    }

    @Test
    void cacheMissPreservesInputOrderAndRepeatedReferences() {
        ClassInstanceMultiMap<BaseValue> values = new ClassInstanceMultiMap<>(BaseValue.class);
        BaseValue base = new BaseValue();
        DerivedValue derived = new DerivedValue();
        LeafValue leaf = new LeafValue();
        OtherValue other = new OtherValue();
        List<BaseValue> input = List.of(other, derived, base, leaf, derived, leaf, other);
        input.forEach(values::add);

        assertEquals(input, new ArrayList<>(values.find(BaseValue.class)));
        assertEquals(List.of(derived, leaf, derived, leaf), new ArrayList<>(values.find(DerivedValue.class)));
        assertEquals(List.of(leaf, leaf), new ArrayList<>(values.find(LeafValue.class)));
        assertEquals(List.of(other, other), new ArrayList<>(values.find(OtherValue.class)));
        assertEquals(input, new ArrayList<>(values));
        assertEquals(input.size(), values.size());
    }

    @Test
    void emptyCachedViewsRemainLiveThroughDuplicateAddsAndSingleRemovals() {
        ClassInstanceMultiMap<BaseValue> values = new ClassInstanceMultiMap<>(BaseValue.class);
        Collection<BaseValue> all = values.find(BaseValue.class);
        Collection<DerivedValue> derived = values.find(DerivedValue.class);
        Collection<LeafValue> leaves = values.find(LeafValue.class);
        LeafValue leaf = new LeafValue();
        OtherValue other = new OtherValue();

        assertTrue(all.isEmpty());
        assertTrue(derived.isEmpty());
        assertTrue(leaves.isEmpty());
        values.add(leaf);
        values.add(other);
        values.add(leaf);
        assertEquals(List.of(leaf, other, leaf), new ArrayList<>(all));
        assertEquals(List.of(leaf, leaf), new ArrayList<>(derived));
        assertEquals(List.of(leaf, leaf), new ArrayList<>(leaves));

        assertTrue(values.remove(leaf));
        assertEquals(List.of(other, leaf), new ArrayList<>(all));
        assertEquals(List.of(leaf), new ArrayList<>(derived));
        assertEquals(List.of(leaf), new ArrayList<>(leaves));
        assertTrue(values.remove(leaf));
        assertFalse(values.remove(leaf));
        assertTrue(derived.isEmpty());
        assertTrue(leaves.isEmpty());
        values.add(leaf);
        assertEquals(List.of(leaf), new ArrayList<>(leaves));
    }

    @Test
    void interleavedMutationsMatchAnIndependentOrderedCollectionOracle() {
        ClassInstanceMultiMap<BaseValue> values = new ClassInstanceMultiMap<>(BaseValue.class);
        List<BaseValue> expected = new ArrayList<>();
        Collection<BaseValue> all = values.find(BaseValue.class);
        Collection<DerivedValue> derived = values.find(DerivedValue.class);
        Collection<LeafValue> leaves = values.find(LeafValue.class);
        Collection<OtherValue> others = values.find(OtherValue.class);
        BaseValue[] pool = {new BaseValue(), new DerivedValue(), new LeafValue(), new LeafValue(), new OtherValue()};
        Random random = new Random(0x1EA063L);

        for (int step = 0; step < 2_000; step++) {
            BaseValue value = pool[random.nextInt(pool.length)];
            if (random.nextBoolean()) {
                assertEquals(expected.add(value), values.add(value));
            } else {
                assertEquals(expected.remove(value), values.remove(value));
            }
            assertEquals(expected, new ArrayList<>(all), "step=" + step);
            assertFiltered(expected, DerivedValue.class, derived, step);
            assertFiltered(expected, LeafValue.class, leaves, step);
            assertFiltered(expected, OtherValue.class, others, step);
            assertEquals(expected.size(), values.size(), "step=" + step);
            for (BaseValue candidate : pool) {
                assertEquals(expected.contains(candidate), values.contains(candidate), "step=" + step);
            }
        }
    }

    @Test
    void returnedViewsAndIteratorsRejectMutationWithoutChangingTheMap() {
        ClassInstanceMultiMap<BaseValue> values = new ClassInstanceMultiMap<>(BaseValue.class);
        Collection<LeafValue> view = values.find(LeafValue.class);
        LeafValue leaf = new LeafValue();
        assertThrows(UnsupportedOperationException.class, () -> view.add(leaf));
        assertThrows(UnsupportedOperationException.class, () -> view.remove(leaf));
        assertThrows(UnsupportedOperationException.class, view::clear);
        assertThrows(UnsupportedOperationException.class, view.iterator()::remove);
        assertEquals(0, values.size());

        values.add(leaf);
        List<BaseValue> snapshot = values.getAllInstances();
        Iterator<LeafValue> filteredIterator = view.iterator();
        assertEquals(leaf, filteredIterator.next());
        assertThrows(UnsupportedOperationException.class, filteredIterator::remove);
        Iterator<BaseValue> allIterator = values.iterator();
        assertEquals(leaf, allIterator.next());
        assertThrows(UnsupportedOperationException.class, allIterator::remove);
        assertThrows(UnsupportedOperationException.class, () -> view.remove(leaf));
        assertThrows(UnsupportedOperationException.class, snapshot::clear);
        assertEquals(List.of(leaf), new ArrayList<>(values));
        values.add(new OtherValue());
        assertEquals(List.of(leaf), snapshot);
    }

    private static void assertInvalidTypes(ClassInstanceMultiMap<BaseValue> values) {
        for (Class<?> type : new Class<?>[] {Object.class, String.class, Runnable.class, int.class, void.class}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> values.find(type));
            assertEquals("Don't know how to search for " + type, failure.getMessage());
        }
        assertThrows(NullPointerException.class, () -> values.find(null));
    }

    private static <T> void assertFiltered(List<BaseValue> expected, Class<T> type, Collection<T> actual, int step) {
        List<T> filtered = expected.stream().filter(type::isInstance).map(type::cast).toList();
        assertEquals(filtered, new ArrayList<>(actual), "type=" + type + ", step=" + step);
    }

    private static class BaseValue {}

    private static class DerivedValue extends BaseValue {}

    private static final class LeafValue extends DerivedValue {}

    private static final class OtherValue extends BaseValue {}
}
