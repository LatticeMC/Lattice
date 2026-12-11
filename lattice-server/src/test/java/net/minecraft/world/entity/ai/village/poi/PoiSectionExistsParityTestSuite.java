package net.minecraft.world.entity.ai.village.poi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import org.junit.jupiter.api.Test;

class PoiSectionExistsParityTestSuite {
    private static final BlockPos PRESENT = new BlockPos(-5, 65, 9);
    private static final BlockPos MISSING = PRESENT.offset(1, 0, 0);
    private static final Holder<PoiType> TYPE = Holder.direct(new PoiType(Set.of(), 1, 1));
    private static final Holder<PoiType> OTHER_TYPE = Holder.direct(new PoiType(Set.of(), 2, 1));
    private static final Runnable NO_OP = () -> {};

    @Test
    void presentRecordUsesSectionRelativeKeyAndTestsHolderOncePerLookup() {
        PoiSection section = sectionWithHolder(TYPE);
        AtomicInteger calls = new AtomicInteger();

        assertTrue(section.exists(PRESENT.offset(16, -16, 16), holder -> {
            calls.incrementAndGet();
            return holder == TYPE;
        }));
        assertEquals(1, calls.get());

        assertFalse(section.exists(PRESENT, holder -> {
            assertSame(TYPE, holder);
            calls.incrementAndGet();
            return false;
        }));
        assertEquals(2, calls.get());
    }

    @Test
    void missingRecordAndNullHolderSkipPredicate() {
        Predicate<Holder<PoiType>> unexpected = holder -> {
            throw new AssertionError("Predicate called with no POI holder");
        };

        assertFalse(sectionWithHolder(TYPE).exists(MISSING, unexpected));
        assertFalse(sectionWithHolder(null).exists(PRESENT, unexpected));
    }

    @Test
    void predicateFailurePropagatesUnchanged() {
        PoiSection section = sectionWithHolder(TYPE);
        IllegalStateException failure = new IllegalStateException("Predicate failed");
        AtomicInteger calls = new AtomicInteger();

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> section.exists(PRESENT, holder -> {
            calls.incrementAndGet();
            throw failure;
        }));

        assertSame(failure, thrown);
        assertEquals(1, calls.get());
    }

    @Test
    void nullPredicateIsRejectedEvenWithoutAHolder() {
        PoiSection section = sectionWithHolder(TYPE);

        assertThrows(NullPointerException.class, () -> section.exists(PRESENT, null));
        assertThrows(NullPointerException.class, () -> section.exists(MISSING, null));
        assertThrows(NullPointerException.class, () -> sectionWithHolder(null).exists(PRESENT, null));
    }

    @Test
    void holderLookupPrecedesNullPredicateValidation() {
        IllegalStateException failure = new IllegalStateException("Holder lookup failed");
        AtomicBoolean failOnRead = new AtomicBoolean();
        PoiRecord record = new PoiRecord(PRESENT, TYPE, 0, NO_OP) {
            @Override
            public Holder<PoiType> getPoiType() {
                if (failOnRead.get()) {
                    throw failure;
                }
                return super.getPoiType();
            }
        };
        PoiSection section = new PoiSection(NO_OP, true, List.of(record));
        failOnRead.set(true);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> section.exists(PRESENT, null)));
    }

    @Test
    void subclassUsesOverriddenGetTypeOncePerLookup() {
        AtomicInteger calls = new AtomicInteger();
        PoiSection section = new PoiSection(NO_OP, true, List.of(new PoiRecord(PRESENT, TYPE, 0, NO_OP))) {
            @Override
            public Optional<Holder<PoiType>> getType(BlockPos pos) {
                calls.incrementAndGet();
                return MISSING.equals(pos) ? Optional.of(OTHER_TYPE) : Optional.empty();
            }
        };

        assertTrue(section.exists(MISSING, holder -> holder == OTHER_TYPE));
        assertEquals(1, calls.get());
        assertFalse(section.exists(PRESENT, holder -> true));
        assertEquals(2, calls.get());
    }

    private static PoiSection sectionWithHolder(Holder<PoiType> type) {
        return new PoiSection(NO_OP, true, List.of(new PoiRecord(PRESENT, type, 0, NO_OP)));
    }
}
