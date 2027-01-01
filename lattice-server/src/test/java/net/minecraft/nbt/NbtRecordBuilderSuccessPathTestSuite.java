package net.minecraft.nbt;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.Lifecycle;
import com.mojang.serialization.RecordBuilder;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryOps;
import org.junit.jupiter.api.Test;

class NbtRecordBuilderSuccessPathTestSuite {
    private static final Tag VALUE = IntTag.valueOf(19);

    // Independent copy of the builder before the successful-add optimization.
    private static class LegacyBuilder extends RecordBuilder.AbstractStringBuilder<Tag, CompoundTag> {
        private static final CompoundTag EMPTY = new CompoundTag(Map.of());

        LegacyBuilder() { super(NbtOps.INSTANCE); }
        DataResult<CompoundTag> state() { return this.builder; }
        @Override protected CompoundTag initBuilder() { return EMPTY; }
        @Override protected CompoundTag append(String key, Tag value, CompoundTag record) {
            if (record == EMPTY) record = new CompoundTag();
            record.put(key, value);
            return record;
        }
        @Override protected DataResult<Tag> build(CompoundTag record, Tag prefix) {
            if (prefix == null || prefix == EndTag.INSTANCE) {
                return DataResult.success(record == EMPTY ? new CompoundTag() : record);
            }
            if (!(prefix instanceof CompoundTag compound)) {
                return DataResult.error(() -> "mergeToMap called with not a map: " + prefix, prefix);
            }
            CompoundTag result = compound.shallowCopy();
            for (var entry : record.entrySet()) result.put(entry.getKey(), entry.getValue());
            return DataResult.success(result);
        }
    }

    private static class CurrentBuilder extends NbtOps.NbtRecordBuilder {
        CurrentBuilder() { NbtOps.INSTANCE.super(); }
        DataResult<CompoundTag> state() { return this.builder; }
    }

    private static void equivalent(DataResult<?> expected, DataResult<?> actual) {
        assertSame(expected.lifecycle(), actual.lifecycle());
        assertEquals(expected.result(), actual.result());
        assertEquals(expected.resultOrPartial(), actual.resultOrPartial());
        assertEquals(expected.error().map(DataResult.Error::message), actual.error().map(DataResult.Error::message));
    }

    private static final class Pair {
        final CurrentBuilder current = new CurrentBuilder();
        final LegacyBuilder legacy = new LegacyBuilder();
        void apply(Consumer<RecordBuilder<Tag>> action) {
            action.accept(legacy);
            action.accept(current);
            equivalent(legacy.state(), current.state());
        }
        void build(Tag prefix) {
            equivalent(legacy.build(prefix), current.build(prefix));
            equivalent(legacy.state(), current.state());
        }
    }

    @Test void successfulFieldsPreserveLifecycleAndDuplicateKeyOrder() {
        Lifecycle[] lifecycles = {Lifecycle.stable(), Lifecycle.experimental(),
            Lifecycle.deprecated(2), Lifecycle.deprecated(7), Lifecycle.deprecated(7)};
        for (Lifecycle record : lifecycles) for (Lifecycle value : lifecycles) {
            Pair pair = new Pair();
            pair.apply(b -> b.setLifecycle(record));
            pair.apply(b -> b.add("key", VALUE));
            pair.apply(b -> b.add("key", DataResult.success(IntTag.valueOf(20), value)));
            pair.apply(b -> b.add("second", DataResult.success(VALUE, value)));
            pair.build(EndTag.INSTANCE);
            pair.apply(b -> b.add("afterReset", VALUE));
            pair.build(null);
        }
    }

    @Test void errorsAndPartialValuesUseTheOriginalStateMachine() {
        for (boolean partial : List.of(false, true)) {
            Pair pair = new Pair();
            pair.apply(b -> b.add("before", VALUE));
            DataResult<Tag> value = partial ? DataResult.error(() -> "value error", VALUE)
                : DataResult.error(() -> "value error");
            pair.apply(b -> b.add("failure", value));
            pair.apply(b -> b.add("afterRaw", VALUE));
            pair.apply(b -> b.add("afterResult", DataResult.success(VALUE, Lifecycle.stable())));
            pair.apply(b -> b.withErrorsFrom(DataResult.error(() -> "external error", 1)));
            pair.apply(b -> b.mapError(message -> "mapped[" + message + "]"));
            pair.build(EndTag.INSTANCE);
            pair.build(new CompoundTag());
        }
    }

    @Test void allGenericKeyOverloadsKeepKeyDecodingAndErrorRules() {
        List<DataResult<Tag>> keys = List.of(DataResult.success(StringTag.valueOf("key"), Lifecycle.stable()),
            DataResult.success(IntTag.valueOf(4)), DataResult.error(() -> "key error"),
            DataResult.error(() -> "partial key error", StringTag.valueOf("partial")));
        for (DataResult<Tag> key : keys) {
            Pair pair = new Pair();
            pair.apply(b -> b.add("before", VALUE));
            pair.apply(b -> b.add(key, DataResult.success(VALUE, Lifecycle.deprecated(5))));
            pair.apply(b -> b.add(StringTag.valueOf("raw"), VALUE));
            pair.apply(b -> b.add(StringTag.valueOf("result"), DataResult.success(VALUE)));
            pair.apply(b -> b.add(IntTag.valueOf(8), VALUE));
            pair.build(EndTag.INSTANCE);
        }
    }

    @Test void resultPrefixesRetainOrResetStateAsBefore() {
        Pair pair = new Pair();
        pair.apply(b -> b.add("before", VALUE));
        DataResult<Tag> noPartial = DataResult.error(() -> "prefix");
        equivalent(pair.legacy.build(noPartial), pair.current.build(noPartial));
        equivalent(pair.legacy.state(), pair.current.state());
        assertTrue(pair.current.state().getOrThrow().contains("before"));
        DataResult<Tag> partial = DataResult.error(() -> "partial prefix", new CompoundTag());
        equivalent(pair.legacy.build(partial), pair.current.build(partial));
        pair.build(EndTag.INSTANCE);
        pair.apply(b -> b.add("field", VALUE));
        pair.build(IntTag.valueOf(7));
        pair.build(null);
    }

    @Test void prefixCopyAndResultAliasesRemainIndependent() {
        CurrentBuilder builder = new CurrentBuilder();
        CompoundTag child = new CompoundTag();
        CompoundTag prefix = new CompoundTag();
        prefix.put("child", child);
        prefix.putInt("n", 1);
        builder.add("n", DataResult.success(IntTag.valueOf(2)));
        CompoundTag result = assertInstanceOf(CompoundTag.class, builder.build(prefix).getOrThrow());
        assertNotSame(prefix, result);
        assertSame(child, result.get("child"));
        assertEquals(1, prefix.getIntOr("n", -1));
        assertEquals(2, result.getIntOr("n", -1));
        builder.add("n", IntTag.valueOf(3));
        CompoundTag later = assertInstanceOf(CompoundTag.class, builder.build(EndTag.INSTANCE).getOrThrow());
        assertEquals(2, result.getIntOr("n", -1));
        assertFalse(later.contains("child"));
    }

    @Test void errorSuppliersRemainLazyAndHaveTheSameInvocationCounts() {
        AtomicInteger oldCalls = new AtomicInteger(), newCalls = new AtomicInteger();
        LegacyBuilder legacy = new LegacyBuilder();
        CurrentBuilder current = new CurrentBuilder();
        legacy.add("a", DataResult.error(() -> { oldCalls.incrementAndGet(); return "failure"; }, VALUE));
        current.add("a", DataResult.error(() -> { newCalls.incrementAndGet(); return "failure"; }, VALUE));
        legacy.add("b", VALUE); current.add("b", VALUE);
        assertEquals(0, oldCalls.get()); assertEquals(oldCalls.get(), newCalls.get());
        equivalent(legacy.build(EndTag.INSTANCE), current.build(EndTag.INSTANCE));
        assertTrue(oldCalls.get() > 0); assertEquals(oldCalls.get(), newCalls.get());
    }

    @Test void nullSuccessAndNullDataResultKeepFailureAndState() {
        for (boolean nullResult : List.of(false, true)) {
            Pair pair = new Pair();
            pair.apply(b -> b.add("before", VALUE));
            DataResult<Tag> value = nullResult ? null : DataResult.success(null);
            Throwable expected = assertThrows(NullPointerException.class, () -> pair.legacy.add("null", value));
            Throwable actual = assertThrows(NullPointerException.class, () -> pair.current.add("null", value));
            assertEquals(expected.getClass(), actual.getClass());
            equivalent(pair.legacy.state(), pair.current.state());
            pair.build(EndTag.INSTANCE);
        }
        Pair raw = new Pair();
        raw.apply(b -> b.add((String) null, (Tag) null));
        raw.apply(b -> b.add("rawNull", (Tag) null));
        raw.build(EndTag.INSTANCE);
    }

    @Test void appendReentryAndThrownExceptionsPreserveAssignmentOrder() {
        for (boolean throwing : List.of(false, true)) {
            CurrentBuilder current = new CurrentBuilder() {
                @Override protected CompoundTag append(String key, Tag value, CompoundTag tag) {
                    CompoundTag result = super.append(key, value, tag);
                    this.setLifecycle(Lifecycle.stable());
                    if (throwing) throw new IllegalStateException("append failed");
                    return result;
                }
            };
            LegacyBuilder legacy = new LegacyBuilder() {
                @Override protected CompoundTag append(String key, Tag value, CompoundTag tag) {
                    CompoundTag result = super.append(key, value, tag);
                    this.setLifecycle(Lifecycle.stable());
                    if (throwing) throw new IllegalStateException("append failed");
                    return result;
                }
            };
            for (int field = 0; field < 3; field++) {
                boolean encoded = field != 1;
                Consumer<RecordBuilder<Tag>> add = b -> {
                    if (encoded) b.add("value", DataResult.success(VALUE)); else b.add("raw", VALUE);
                };
                if (throwing) {
                    assertThrows(IllegalStateException.class, () -> add.accept(legacy));
                    assertThrows(IllegalStateException.class, () -> add.accept(current));
                } else { add.accept(legacy); add.accept(current); }
                equivalent(legacy.state(), current.state());
            }
            equivalent(legacy.build(EndTag.INSTANCE), current.build(EndTag.INSTANCE));
        }
    }

    @Test void deterministicMixedOperationSequencesMatchTheOldBuilder() {
        Random random = new Random(8097351);
        Pair pair = new Pair();
        Lifecycle[] lifecycles = {Lifecycle.stable(), Lifecycle.experimental(), Lifecycle.deprecated(3)};
        for (int i = 0; i < 2400; i++) {
            String key = "key" + random.nextInt(4);
            Lifecycle lifecycle = lifecycles[random.nextInt(lifecycles.length)];
            switch (random.nextInt(9)) {
                case 0 -> pair.apply(b -> b.add(key, VALUE));
                case 1 -> pair.apply(b -> b.add(key, DataResult.success(VALUE, lifecycle)));
                case 2 -> pair.apply(b -> b.add(key, DataResult.error(() -> "partial", VALUE, lifecycle)));
                case 3 -> pair.apply(b -> b.add(key, DataResult.error(() -> "absent", lifecycle)));
                case 4 -> pair.apply(b -> b.withErrorsFrom(DataResult.success(1, lifecycle)));
                case 5 -> pair.apply(b -> b.setLifecycle(lifecycle));
                case 6 -> pair.apply(b -> b.add(StringTag.valueOf(key), DataResult.success(VALUE, lifecycle)));
                case 7 -> pair.build(EndTag.INSTANCE);
                case 8 -> pair.build(new CompoundTag());
            }
            if (i % 8 == 0) pair.build(EndTag.INSTANCE);
        }
    }

    @Test void registryOpsKeepsTheContextPassedToEncoders() {
        RegistryOps<Tag> context = RegistryOps.create(NbtOps.INSTANCE, RegistryAccess.EMPTY);
        AtomicInteger calls = new AtomicInteger();
        var encoder = new com.mojang.serialization.Encoder<Integer>() {
            @Override public <T> DataResult<T> encode(Integer input, DynamicOps<T> ops, T prefix) {
                assertSame(context, ops); calls.incrementAndGet();
                return Codec.INT.encode(input, ops, prefix);
            }
        };
        RecordBuilder<Tag> builder = context.mapBuilder();
        builder.add("direct", VALUE);
        builder.add("result", DataResult.success(VALUE));
        builder.add("encoded", 31, encoder);
        CompoundTag result = assertInstanceOf(CompoundTag.class, builder.build(EndTag.INSTANCE).getOrThrow());
        assertEquals(31, result.getIntOr("encoded", -1));
        assertEquals(1, calls.get());
    }

    @Test void independentConcurrentBuildersDoNotShareRecords() throws Exception {
        int tasks = 8;
        CountDownLatch ready = new CountDownLatch(tasks), start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(tasks)) {
            var futures = java.util.stream.IntStream.range(0, tasks).mapToObj(id -> executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                for (int record = 0; record < 120; record++) {
                    RecordBuilder<Tag> builder = NbtOps.INSTANCE.mapBuilder();
                    builder.add("owner", IntTag.valueOf(id));
                    builder.add("sequence", DataResult.success(IntTag.valueOf(record)));
                    CompoundTag result = assertInstanceOf(CompoundTag.class, builder.build(EndTag.INSTANCE).getOrThrow());
                    assertEquals(id, result.getIntOr("owner", -1));
                    assertEquals(record, result.getIntOr("sequence", -1));
                    assertTrue(assertInstanceOf(CompoundTag.class, builder.build(EndTag.INSTANCE).getOrThrow()).isEmpty());
                }
                return true;
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS)); start.countDown();
            for (var future : futures) assertTrue(future.get(20, TimeUnit.SECONDS));
        }
    }
}
