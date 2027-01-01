package net.minecraft.world.entity.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import com.mojang.serialization.RecordBuilder;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.DelegatingOps;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BrainMemorySerializationCodecTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    @Order(1)
    void serializesConcurrentlyWithIndependentBuilders() throws Exception {
        CountDownLatch ready = new CountDownLatch(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int worker = 0; worker < 16; worker++) {
                int value = worker;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(30, TimeUnit.SECONDS));
                    for (int iteration = 0; iteration < 50; iteration++) {
                        JsonElement result = serialize(false, JsonOps.INSTANCE, MemoryModuleType.PLAY_DEAD_TICKS,
                            Optional.of(ExpirableValue.of(value, iteration))).getOrThrow();
                        assertEquals(JsonParser.parseString(
                            "{\"minecraft:play_dead_ticks\":{\"value\":" + value + ",\"ttl\":" + iteration + "}}"), result);
                    }
                    return null;
                }));
            }
            try {
                assertTrue(ready.await(30, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
        }
        var holder = Class.forName(Brain.MemoryValue.class.getName() + "$MemoryTypeCodecHolder");
        var field = holder.getDeclaredField("CODEC");
        assertTrue(Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers()));
        field.setAccessible(true);
        Object codec = field.get(null);
        serialize(false, JsonOps.INSTANCE, MemoryModuleType.LAST_SLEPT, Optional.of(ExpirableValue.of(1L))).getOrThrow();
        assertSame(codec, field.get(null));
    }

    @Test
    void matchesOriginalEncodingAcrossOpsValuesAndTtlBoundaries() {
        for (long ttl : new long[] {-1L, 0L, 1L, 200L, Long.MAX_VALUE}) {
            for (int value : new int[] {Integer.MIN_VALUE, -1, 0, 42, Integer.MAX_VALUE}) {
                var memory = Optional.of(ExpirableValue.of(value, ttl));
                assertEncodingMatches(NbtOps.INSTANCE, MemoryModuleType.PLAY_DEAD_TICKS, memory);
                assertEncodingMatches(JsonOps.INSTANCE, MemoryModuleType.PLAY_DEAD_TICKS, memory);
                assertEncodingMatches(JsonOps.COMPRESSED, MemoryModuleType.PLAY_DEAD_TICKS, memory);
            }
        }
        var position = Optional.of(ExpirableValue.of(GlobalPos.of(Level.OVERWORLD, new BlockPos(-17, 64, 32))));
        assertEncodingMatches(NbtOps.INSTANCE, MemoryModuleType.HOME, position);
        assertEncodingMatches(JsonOps.INSTANCE, MemoryModuleType.HOME, position);
        assertEncodingMatches(JsonOps.INSTANCE, MemoryModuleType.GOLEM_DETECTED_RECENTLY, Optional.of(ExpirableValue.of(true)));
        JsonElement finite = serialize(false, JsonOps.INSTANCE, MemoryModuleType.PLAY_DEAD_TICKS,
            Optional.of(ExpirableValue.of(7, 0))).getOrThrow();
        assertEquals(JsonParser.parseString("{\"minecraft:play_dead_ticks\":{\"value\":7,\"ttl\":0}}"), finite);
        JsonElement permanent = serialize(false, JsonOps.INSTANCE, MemoryModuleType.PLAY_DEAD_TICKS,
            Optional.of(ExpirableValue.of(7))).getOrThrow();
        assertEquals(JsonParser.parseString("{\"minecraft:play_dead_ticks\":{\"value\":7}}"), permanent);
    }

    @Test
    void skipsEmptyAndUnencodableMemoriesWithoutTouchingOpsOrBuilder() {
        DynamicOps<Object> ops = mock(DynamicOps.class);
        RecordBuilder<Object> builder = mock(RecordBuilder.class);
        new Brain.MemoryValue<>(MemoryModuleType.PLAY_DEAD_TICKS, Optional.empty()).serialize(ops, builder);
        new Brain.MemoryValue<>(new MemoryModuleType<Integer>(Optional.empty()), Optional.of(ExpirableValue.of(3)))
            .serialize(ops, builder);
        verifyNoInteractions(ops, builder);
        assertEncodingMatches(NbtOps.INSTANCE, MemoryModuleType.PLAY_DEAD_TICKS, Optional.empty());
        assertEncodingMatches(JsonOps.INSTANCE, new MemoryModuleType<Integer>(Optional.empty()), Optional.of(ExpirableValue.of(3)));
    }

    @Test
    void preservesUnregisteredTypeErrorsAndThrownFailure() {
        var namedType = new MemoryModuleType<Integer>(Optional.of(Codec.INT)) {
            @Override
            public String toString() {
                return "unregistered-test-memory";
            }
        };
        var value = Optional.of(ExpirableValue.of(5));
        DataResult<JsonElement> actual = serialize(false, JsonOps.INSTANCE, namedType, value);
        assertEquivalent(serialize(true, JsonOps.INSTANCE, namedType, value), actual);
        assertTrue(actual.error().orElseThrow().message().contains("Unregistered holder"));
        assertEncodingMatches(NbtOps.INSTANCE, namedType, value);

        var unnamedType = new MemoryModuleType<Integer>(Optional.of(Codec.INT));
        var expectedFailure = assertThrows(IllegalStateException.class,
            () -> serialize(true, JsonOps.INSTANCE, unnamedType, value).getOrThrow());
        var actualFailure = assertThrows(IllegalStateException.class,
            () -> serialize(false, JsonOps.INSTANCE, unnamedType, value).getOrThrow());
        assertEquals(expectedFailure.getMessage(), actualFailure.getMessage());
    }

    @Test
    void preservesValueErrorsAndPartialResultsFromCurrentOps() {
        for (boolean partial : new boolean[] {false, true}) {
            AtomicInteger calls = new AtomicInteger();
            DynamicOps<JsonElement> ops = new DelegatingOps<>(JsonOps.INSTANCE) {
                @Override
                public DataResult<JsonElement> mergeToPrimitive(JsonElement prefix, JsonElement value) {
                    if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                        calls.incrementAndGet();
                        return partial ? DataResult.error(() -> "value encoding rejected", value, Lifecycle.experimental())
                            : DataResult.error(() -> "value encoding rejected", Lifecycle.experimental());
                    }
                    return super.mergeToPrimitive(prefix, value);
                }
            };
            var memory = Optional.of(ExpirableValue.of(17));
            DataResult<JsonElement> original = serialize(true, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory);
            DataResult<JsonElement> actual = serialize(false, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory);
            assertEquivalent(original, actual);
            assertTrue(actual.error().orElseThrow().message().contains("value encoding rejected"));
            assertTrue(calls.get() >= 2);
            if (partial) {
                assertEquals(JsonParser.parseString("{\"minecraft:play_dead_ticks\":{\"value\":17}}"),
                    actual.error().orElseThrow().partialValue().orElseThrow());
            }
        }
    }

    @Test
    void preservesKeyErrorsAndPartialResultsWhileStillEncodingValue() {
        for (boolean partial : new boolean[] {false, true}) {
            AtomicInteger valueCalls = new AtomicInteger();
            DynamicOps<JsonElement> ops = new DelegatingOps<>(JsonOps.INSTANCE) {
                @Override
                public DataResult<JsonElement> mergeToPrimitive(JsonElement prefix, JsonElement value) {
                    if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                        return partial ? DataResult.error(() -> "key encoding rejected", value)
                            : DataResult.error(() -> "key encoding rejected");
                    }
                    valueCalls.incrementAndGet();
                    return super.mergeToPrimitive(prefix, value);
                }
            };
            var memory = Optional.of(ExpirableValue.of(19));
            DataResult<JsonElement> expected = serialize(true, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory);
            DataResult<JsonElement> actual = serialize(false, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory);
            assertEquivalent(expected, actual);
            assertTrue(actual.error().orElseThrow().message().contains("key encoding rejected"));
            assertEquals(2, valueCalls.get());
            if (partial) {
                assertEquals(JsonParser.parseString("{\"minecraft:play_dead_ticks\":{\"value\":19}}"),
                    actual.error().orElseThrow().partialValue().orElseThrow());
            }
        }
    }

    @Test
    void evaluatesKeyBeforeValueAndPropagatesThrownErrors() {
        for (boolean original : new boolean[] {true, false}) {
            List<String> calls = new ArrayList<>();
            RuntimeException failure = new RuntimeException("key encoding failed");
            AtomicReference<Boolean> failKey = new AtomicReference<>(false);
            AtomicReference<Boolean> failValue = new AtomicReference<>(false);
            DynamicOps<JsonElement> ops = new DelegatingOps<>(JsonOps.INSTANCE) {
                @Override
                public DataResult<JsonElement> mergeToPrimitive(JsonElement prefix, JsonElement value) {
                    if (value.isJsonPrimitive()) {
                        boolean key = value.getAsJsonPrimitive().isString();
                        calls.add(key ? "key" : "value");
                        if (key && failKey.get() || !key && failValue.get()) throw failure;
                    }
                    return super.mergeToPrimitive(prefix, value);
                }
            };
            var memory = Optional.of(ExpirableValue.of(8));
            serialize(original, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory).getOrThrow();
            assertEquals(List.of("key", "value"), calls);
            calls.clear();
            failKey.set(true);
            assertSame(failure, assertThrows(RuntimeException.class,
                () -> serialize(original, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory)));
            assertEquals(List.of("key"), calls);
            calls.clear();
            failKey.set(false);
            failValue.set(true);
            assertSame(failure, assertThrows(RuntimeException.class,
                () -> serialize(original, ops, MemoryModuleType.PLAY_DEAD_TICKS, memory)));
            assertEquals(List.of("key", "value"), calls);
        }
    }

    @Test
    void registryWrapperQueriesEntriesRegisteredAfterCodecCreation() {
        ResourceKey<Registry<String>> key = ResourceKey.createRegistryKey(Identifier.parse("test:brain_memory_codec"));
        MappedRegistry<String> registry = new MappedRegistry<>(key, Lifecycle.stable());
        Codec<String> cached = registry.byNameCodec();
        assertTrue(cached.parse(JsonOps.INSTANCE, JsonOps.INSTANCE.createString("test:late")).isError());
        registry.register(ResourceKey.create(key, Identifier.parse("test:late")), "late-value", RegistrationInfo.BUILT_IN);
        registry.register(ResourceKey.create(key, Identifier.parse("test:experimental")), "experimental-value",
            new RegistrationInfo(Optional.empty(), Lifecycle.experimental()));
        registry.freeze();
        for (String value : List.of("late-value", "experimental-value")) {
            DataResult<JsonElement> encoded = cached.encodeStart(JsonOps.INSTANCE, value);
            assertEquivalent(registry.byNameCodec().encodeStart(JsonOps.INSTANCE, value), encoded);
            assertEquivalent(registry.byNameCodec().parse(JsonOps.INSTANCE, encoded.getOrThrow()),
                cached.parse(JsonOps.INSTANCE, encoded.getOrThrow()));
        }
        assertEquals(Lifecycle.stable(), cached.parse(JsonOps.INSTANCE, JsonOps.INSTANCE.createString("test:late")).lifecycle());
        assertEquals(Lifecycle.experimental(), cached.parse(JsonOps.INSTANCE, JsonOps.INSTANCE.createString("test:experimental")).lifecycle());
    }

    @Test
    void registryWrapperReadsLifecycleForEveryOperation() {
        ResourceKey<Registry<String>> key = ResourceKey.createRegistryKey(Identifier.parse("test:brain_memory_lifecycle"));
        AtomicReference<RegistrationInfo> info = new AtomicReference<>(RegistrationInfo.BUILT_IN);
        AtomicInteger lookups = new AtomicInteger();
        MappedRegistry<String> registry = new MappedRegistry<>(key, Lifecycle.stable()) {
            @Override
            public Optional<RegistrationInfo> registrationInfo(ResourceKey<String> entry) {
                lookups.incrementAndGet();
                return Optional.ofNullable(info.get());
            }
        };
        registry.register(ResourceKey.create(key, Identifier.parse("test:value")), "value", RegistrationInfo.BUILT_IN);
        registry.freeze();
        Codec<String> cached = registry.byNameCodec();
        for (Lifecycle lifecycle : List.of(Lifecycle.stable(), Lifecycle.experimental(), Lifecycle.stable())) {
            info.set(new RegistrationInfo(Optional.empty(), lifecycle));
            DataResult<JsonElement> encoded = cached.encodeStart(JsonOps.INSTANCE, "value");
            // DFU's outer flatComapMap combines an experimental success with the key result.
            assertEquals(Lifecycle.experimental(), encoded.lifecycle());
            assertEquals(lifecycle, cached.parse(JsonOps.INSTANCE, encoded.getOrThrow()).lifecycle());
        }
        info.set(null);
        assertEquals(Lifecycle.experimental(), cached.encodeStart(JsonOps.INSTANCE, "value").lifecycle());
        assertEquals(7, lookups.get());
    }

    @Test
    void wholeBrainRoundTripPreservesChangesAndExpiry() {
        var type = MemoryModuleType.PLAY_DEAD_TICKS;
        List<MemoryModuleType<?>> types = List.of(type, MemoryModuleType.HOME, MemoryModuleType.NEAREST_PLAYERS);
        Codec<Brain<LivingEntity>> codec = Brain.codec(types, List.of());
        Brain<LivingEntity> brain = Brain.provider(types, List.of()).makeBrain(
            new com.mojang.serialization.Dynamic<>(JsonOps.INSTANCE, JsonParser.parseString("{\"memories\":{}}")));
        brain.setMemoryWithExpiry(type, 21, 3);
        brain.setMemory(MemoryModuleType.HOME, GlobalPos.of(Level.OVERWORLD, new BlockPos(1, 64, -32)));
        brain.setMemory(MemoryModuleType.NEAREST_PLAYERS, List.of(mock(net.minecraft.world.entity.player.Player.class)));
        assertBrainMatches(brain, codec, NbtOps.INSTANCE);
        assertBrainMatches(brain, codec, JsonOps.INSTANCE);
        brain.setMemoryWithExpiry(type, 42, 2);
        brain.eraseMemory(MemoryModuleType.HOME);
        assertBrainMatches(brain, codec, NbtOps.INSTANCE);
        assertBrainMatches(brain, codec, JsonOps.INSTANCE);
        var expirable = ExpirableValue.of(7, 5);
        JsonElement before = serialize(false, JsonOps.INSTANCE, type, Optional.of(expirable)).getOrThrow();
        expirable.tick();
        JsonElement after = serialize(false, JsonOps.INSTANCE, type, Optional.of(expirable)).getOrThrow();
        assertNotEquals(before, after);
        assertEncodingMatches(JsonOps.INSTANCE, type, Optional.of(expirable));
    }

    private static <T> void assertBrainMatches(Brain<LivingEntity> brain, Codec<Brain<LivingEntity>> codec, DynamicOps<T> ops) {
        RecordBuilder<T> memories = ops.mapBuilder();
        brain.memories().forEach(memory -> {
            @SuppressWarnings("unchecked")
            Brain.MemoryValue<Object> typed = (Brain.MemoryValue<Object>) memory;
            // The full reference path below uses the same live memory values and a fresh key codec.
            try {
                var typeField = Brain.MemoryValue.class.getDeclaredField("type");
                var valueField = Brain.MemoryValue.class.getDeclaredField("value");
                typeField.setAccessible(true);
                valueField.setAccessible(true);
                legacySerialize((MemoryModuleType<Object>) typeField.get(typed),
                    (Optional<? extends ExpirableValue<Object>>) valueField.get(typed), ops, memories);
            } catch (ReflectiveOperationException exception) {
                throw new AssertionError(exception);
            }
        });
        DataResult<T> expected = ops.mapBuilder().add("memories", memories.build(ops.emptyMap())).build(ops.emptyMap());
        DataResult<T> actual = brain.serializeStart(ops);
        assertEquivalent(expected, actual);
        Brain<LivingEntity> decoded = codec.parse(ops, actual.getOrThrow()).getOrThrow();
        assertEquals(brain.getMemory(MemoryModuleType.PLAY_DEAD_TICKS), decoded.getMemory(MemoryModuleType.PLAY_DEAD_TICKS));
        assertEquals(brain.getTimeUntilExpiry(MemoryModuleType.PLAY_DEAD_TICKS), decoded.getTimeUntilExpiry(MemoryModuleType.PLAY_DEAD_TICKS));
        assertEquals(brain.getMemory(MemoryModuleType.HOME), decoded.getMemory(MemoryModuleType.HOME));
        assertFalse(decoded.hasMemoryValue(MemoryModuleType.NEAREST_PLAYERS));
    }

    private static <T, U> void assertEncodingMatches(DynamicOps<T> ops, MemoryModuleType<U> type,
                                                     Optional<? extends ExpirableValue<U>> value) {
        assertEquivalent(serialize(true, ops, type, value), serialize(false, ops, type, value));
    }

    private static <T, U> DataResult<T> serialize(boolean original, DynamicOps<T> ops, MemoryModuleType<U> type,
                                                Optional<? extends ExpirableValue<U>> value) {
        RecordBuilder<T> builder = ops.mapBuilder();
        if (original) legacySerialize(type, value, ops, builder);
        else new Brain.MemoryValue<>(type, value).serialize(ops, builder);
        return builder.build(ops.emptyMap());
    }

    private static <T, U> void legacySerialize(MemoryModuleType<U> type, Optional<? extends ExpirableValue<U>> value,
                                              DynamicOps<T> ops, RecordBuilder<T> builder) {
        type.getCodec().ifPresent(codec -> value.ifPresent(expirable -> builder.add(
            BuiltInRegistries.MEMORY_MODULE_TYPE.byNameCodec().encodeStart(ops, type), codec.encodeStart(ops, expirable))));
    }

    private static <T> void assertEquivalent(DataResult<T> expected, DataResult<T> actual) {
        assertEquals(expected.result(), actual.result());
        assertEquals(expected.error().map(DataResult.Error::message), actual.error().map(DataResult.Error::message));
        assertEquals(expected.error().flatMap(DataResult.Error::partialValue), actual.error().flatMap(DataResult.Error::partialValue));
        assertEquals(expected.lifecycle(), actual.lifecycle());
    }
}
