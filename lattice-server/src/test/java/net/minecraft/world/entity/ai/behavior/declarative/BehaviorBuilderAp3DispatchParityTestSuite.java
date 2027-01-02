package net.minecraft.world.entity.ai.behavior.declarative;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.kinds.App;
import com.mojang.datafixers.kinds.Const;
import com.mojang.datafixers.kinds.IdF;
import com.mojang.datafixers.kinds.OptionalBox;
import com.mojang.datafixers.util.Function3;
import com.mojang.datafixers.util.Function4;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Exercises the complete create entry using APIs shared by the frozen before/after jars. */
public class BehaviorBuilderAp3DispatchParityTestSuite {
    private static final BehaviorBuilder.Instance<LivingEntity> INSTANCE = BehaviorBuilder.instance();

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static MemoryModuleType<Object> type() {
        return new MemoryModuleType<>(Optional.empty());
    }

    private static Brain<LivingEntity> brain(List<MemoryModuleType<Object>> types) {
        return new Brain<>(types, List.of(), ImmutableList.of(), () -> Brain.codec(types, List.of()));
    }

    private static final class ReadingBrain extends Brain<LivingEntity> {
        final List<String> trace;
        final List<MemoryModuleType<Object>> types;
        final String name;
        Function<MemoryModuleType<?>, Optional<?>> reader;

        ReadingBrain(List<MemoryModuleType<Object>> types, List<String> trace, String name) {
            super(types, List.of(), ImmutableList.of(), () -> Brain.codec(types, List.of()));
            this.types = types;
            this.trace = trace;
            this.name = name;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <U> Optional<U> getMemoryInternal(MemoryModuleType<U> key) {
            this.trace.add(this.name + ":" + this.types.indexOf(key));
            return this.reader == null ? super.getMemoryInternal(key) : (Optional<U>) this.reader.apply(key);
        }
    }

    private static LivingEntity owner(Supplier<Brain<LivingEntity>> brains, List<String> trace) {
        LivingEntity owner = mock(LivingEntity.class);
        doAnswer(call -> {
            trace.add("brain");
            return brains.get();
        }).when(owner).getBrain();
        return owner;
    }

    private static <A> BehaviorBuilder<LivingEntity, A> result(Supplier<A> value, Supplier<String> debug) {
        return new BehaviorBuilder<>(new BehaviorBuilder.TriggerWithResult<LivingEntity, A>() {
            @Override
            public A tryTrigger(ServerLevel level, LivingEntity entity, long time) {
                return value.get();
            }

            @Override
            public String debugString() {
                return debug.get();
            }
        });
    }

    private static BehaviorBuilder<LivingEntity, ?> condition(int kind, MemoryModuleType<Object> type) {
        return switch (kind) {
            case 0 -> INSTANCE.registered(type);
            case 1 -> INSTANCE.absent(type);
            case 2 -> INSTANCE.present(type);
            default -> throw new AssertionError(kind);
        };
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static <R> BehaviorBuilder<LivingEntity, R> group(
        List<? extends App<BehaviorBuilder.Mu<LivingEntity>, ?>> arguments,
        App<BehaviorBuilder.Mu<LivingEntity>, ?> mapper, boolean generic
    ) {
        App[] args = arguments.toArray(App[]::new);
        for (int i = 0; generic && i < args.length; i++) {
            args[i] = new BehaviorBuilder<>(BehaviorBuilder.get(args[i]));
        }
        return switch (args.length) {
            case 2 -> (BehaviorBuilder) INSTANCE.ap2((App) mapper, args[0], args[1]);
            case 3 -> (BehaviorBuilder) INSTANCE.ap3((App) mapper, args[0], args[1], args[2]);
            case 4 -> (BehaviorBuilder) INSTANCE.ap4((App) mapper, args[0], args[1], args[2], args[3]);
            default -> throw new AssertionError(args.length);
        };
    }

    private static OneShot<LivingEntity> shot(
        List<? extends App<BehaviorBuilder.Mu<LivingEntity>, ?>> args,
        App<BehaviorBuilder.Mu<LivingEntity>, ?> mapper, boolean generic
    ) {
        return BehaviorBuilder.<LivingEntity>create(instance ->
            BehaviorBuilderAp3DispatchParityTestSuite.<Trigger<LivingEntity>>group(args, mapper, generic));
    }

    private static List<String> reads(int count, String name) {
        List<String> trace = new ArrayList<>();
        for (int i = 0; i < count; i++) trace.addAll(List.of("brain", name + ":" + i));
        return trace;
    }

    @SuppressWarnings("unchecked")
    private static MemoryAccessor<IdF.Mu, Object> present(Object accessor) {
        return (MemoryAccessor<IdF.Mu, Object>) accessor;
    }

    @SuppressWarnings("unchecked")
    private static Optional<Object> registered(Object accessor) {
        return OptionalBox.unbox(((MemoryAccessor<OptionalBox.Mu, Object>) accessor).value());
    }

    @Test
    void completeEntryPreservesAllConditionStatesAndFailurePositions() {
        for (boolean generic : new boolean[] {false, true}) {
            for (int kind = 0; kind < 3; kind++) {
                for (int state = 0; state < 3; state++) {
                    for (int position = 0; position < 3; position++) {
                        checkCondition(kind, state, position, generic);
                    }
                }
            }
        }
    }

    private static void checkCondition(int kind, int state, int position, boolean generic) {
        List<String> trace = new ArrayList<>();
        var types = List.of(type(), type(), type());
        var brain = new ReadingBrain(types, trace, "read");
        Object value = new Object();
        Optional<Object> payload = Optional.of(value);
        brain.reader = key -> types.indexOf(key) == position
            ? state == 0 ? null : state == 1 ? Optional.empty() : payload
            : kind == 1 ? Optional.empty() : payload;
        var args = types.stream().map(type -> condition(kind, type)).toList();
        var mapper = result(() -> {
            trace.add("mapper");
            return (Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
                trace.add("apply");
                List<Object> accessors = List.of(a, b, c);
                for (int i = 0; i < 3; i++) {
                    if (kind == 0) {
                        assertSame(i == position && state == 1 ? Optional.empty() : payload, registered(accessors.get(i)));
                    } else if (kind == 1) {
                        assertTrue(((MemoryAccessor<?, ?>) accessors.get(i)).value() instanceof Const);
                    } else {
                        assertSame(value, INSTANCE.get(present(accessors.get(i))));
                    }
                    for (int j = 0; j < i; j++) assertNotSame(accessors.get(i), accessors.get(j));
                }
                return (level, entity, time) -> {
                    assertNull(level);
                    assertEquals(42L, time);
                    trace.add("trigger");
                    return true;
                };
            };
        }, () -> "mapper");
        boolean success = state != 0 && (kind == 0 || kind == 1 && state == 1 || kind == 2 && state == 2);
        var behavior = shot(args, mapper, generic);
        assertTrue(trace.isEmpty(), "create must not evaluate runtime callbacks");
        assertEquals(success, behavior.trigger(null, owner(() -> brain, trace), 42L));
        List<String> expected = reads(success ? 3 : position + 1, "read");
        if (success) expected.addAll(List.of("mapper", "apply", "trigger"));
        assertEquals(expected, trace, "kind=" + kind + ", state=" + state + ", position=" + position + ", generic=" + generic);
        assertEquals(Behavior.Status.STOPPED, behavior.getStatus(), "direct trigger must not change lifecycle state");
    }

    @Test
    void mixedConditionsUseIndependentBrainsAndCapturedPayloadsBeforeMapper() {
        for (boolean generic : new boolean[] {false, true}) {
            List<String> trace = new ArrayList<>();
            var types = List.of(type(), type(), type());
            List<ReadingBrain> brains = new ArrayList<>();
            for (int i = 0; i < 3; i++) brains.add(new ReadingBrain(types, trace, "read" + i));
            Object first = new Object();
            Object third = new Object();
            Optional<Object> thirdPayload = Optional.of(third);
            brains.get(0).setMemory(types.get(0), first);
            brains.get(1).reader = key -> {
                brains.get(0).eraseMemory(types.get(0));
                return Optional.empty();
            };
            brains.get(2).reader = key -> thirdPayload;
            Object replacement = new Object();
            var mapper = result(() -> {
                trace.add("mapper");
                assertTrue(brains.get(0).getMemories().get(types.get(0)).isEmpty());
                return (Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
                    trace.add("apply");
                    assertSame(first, INSTANCE.get(present(a)));
                    assertTrue(((MemoryAccessor<?, ?>) b).value() instanceof Const);
                    assertSame(thirdPayload, registered(c));
                    present(a).set(replacement);
                    ((MemoryAccessor<?, Object>) b).set(replacement);
                    ((MemoryAccessor<?, Object>) c).set(replacement);
                    return (level, entity, time) -> {
                        trace.add("trigger");
                        return true;
                    };
                };
            }, () -> "mapper");
            AtomicInteger next = new AtomicInteger();
            var behavior = shot(List.of(INSTANCE.present(types.get(0)), INSTANCE.absent(types.get(1)),
                INSTANCE.registered(types.get(2))), mapper, generic);
            assertTrue(behavior.trigger(null, owner(() -> brains.get(next.getAndIncrement()), trace), 1L));
            assertEquals(3, next.get());
            assertEquals(List.of("brain", "read0:0", "brain", "read1:1", "brain", "read2:2",
                "mapper", "apply", "trigger"), trace);
            for (int i = 0; i < 3; i++) {
                assertSame(replacement, brains.get(i).getMemories().get(types.get(i)).orElseThrow().getValue());
            }
        }
    }

    @Test
    void ordinaryBrainReadsDynamicValuesOncePerArgumentAndDoesNotTickExpiry() {
        for (boolean generic : new boolean[] {false, true}) {
            for (boolean failSecond : new boolean[] {false, true}) {
                List<String> trace = new ArrayList<>();
                var type = type();
                var brain = brain(List.of(type));
                Object[] values = {new Object(), new Object(), new Object()};
                AtomicInteger reads = new AtomicInteger();
                var expirable = new ExpirableValue<Object>(values[0], 17L) {
                    @Override
                    public Object getValue() {
                        int index = reads.getAndIncrement();
                        trace.add("value:" + index);
                        return failSecond && index == 1 ? null : values[index];
                    }
                };
                brain.getMemories().put(type, Optional.of(expirable));
                var mapper = result(() -> {
                    trace.add("mapper");
                    brain.eraseMemory(type);
                    return (Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
                        trace.add("apply");
                        assertSame(values[0], INSTANCE.get(present(a)));
                        assertSame(values[1], INSTANCE.get(present(b)));
                        assertSame(values[2], INSTANCE.get(present(c)));
                        return (level, entity, time) -> {
                            trace.add("trigger");
                            return true;
                        };
                    };
                }, () -> "mapper");
                var repeated = INSTANCE.present(type);
                assertEquals(!failSecond, shot(List.of(repeated, repeated, repeated), mapper, generic)
                    .trigger(null, owner(() -> brain, trace), 1L));
                List<String> expected = reads(failSecond ? 2 : 3, "value");
                if (!failSecond) expected.addAll(List.of("mapper", "apply", "trigger"));
                assertEquals(expected, trace);
                assertEquals(failSecond ? 2 : 3, reads.get());
                assertEquals(17L, expirable.getTimeToLive());
            }
        }
    }

    @Test
    void ordinaryBrainDynamicNullStillPassesAbsentAndRegistered() {
        for (boolean generic : new boolean[] {false, true}) {
            for (int kind = 0; kind < 2; kind++) {
                List<String> trace = new ArrayList<>();
                var type = type();
                var brain = brain(List.of(type));
                AtomicInteger reads = new AtomicInteger();
                brain.getMemories().put(type, Optional.of(new ExpirableValue<Object>(new Object(), 0L) {
                    @Override
                    public Object getValue() {
                        reads.incrementAndGet();
                        return null;
                    }
                }));
                int selectedKind = kind;
                var mapper = result(() ->
                    (Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
                        for (Object accessor : List.of(a, b, c)) {
                            if (selectedKind == 0) assertTrue(registered(accessor).isEmpty());
                            else assertTrue(((MemoryAccessor<?, ?>) accessor).value() instanceof Const);
                        }
                        return (level, entity, time) -> true;
                    }, () -> "mapper");
                var repeated = condition(kind, type);
                assertTrue(shot(List.of(repeated, repeated, repeated), mapper, generic)
                    .trigger(null, owner(() -> brain, trace), 1L));
                assertEquals(3, reads.get());
                assertEquals(List.of("brain", "brain", "brain"), trace);
                assertTrue(brain.getMemories().get(type).isPresent(), "reads must not perform expiry removal");
            }
        }
    }

    @Test
    void mapperApplyAndFinalTriggerNullsResultsAndExceptionIdentityKeepOrder() {
        for (boolean generic : new boolean[] {false, true}) {
            for (int mode = 0; mode < 7; mode++) {
                int selected = mode;
                List<String> trace = new ArrayList<>();
                var types = List.of(type(), type(), type());
                var brain = new ReadingBrain(types, trace, "read");
                brain.reader = key -> Optional.of(new Object());
                var failure = new IllegalArgumentException("identity");
                ServerLevel level = mock(ServerLevel.class);
                LivingEntity entity = owner(() -> brain, trace);
                var mapper = result(() -> {
                    trace.add("mapper");
                    if (selected == 0) return null;
                    if (selected == 1) throw failure;
                    return (Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
                        trace.add("apply");
                        if (selected == 2) return null;
                        if (selected == 3) throw failure;
                        return (actualLevel, actualEntity, time) -> {
                            assertSame(level, actualLevel);
                            assertSame(entity, actualEntity);
                            assertEquals(123L, time);
                            trace.add("trigger");
                            if (selected == 4) throw failure;
                            return selected == 6;
                        };
                    };
                }, () -> "mapper");
                var behavior = shot(types.stream().map(INSTANCE::present).toList(), mapper, generic);
                if (mode == 1 || mode == 3 || mode == 4) {
                    assertSame(failure, assertThrows(IllegalArgumentException.class, () -> behavior.trigger(level, entity, 123L)));
                } else {
                    assertEquals(mode == 6, behavior.trigger(level, entity, 123L));
                }
                List<String> expected = reads(3, "read");
                expected.add("mapper");
                if (mode >= 2) expected.add("apply");
                if (mode >= 4) expected.add("trigger");
                assertEquals(expected, trace);
                assertEquals(Behavior.Status.STOPPED, behavior.getStatus());
            }
        }
    }

    @Test
    void brainAndPayloadReadFailuresPropagateAtTheirOriginalPositions() {
        for (boolean generic : new boolean[] {false, true}) {
            for (boolean failInGetter : new boolean[] {false, true}) {
                for (int position = 0; position < 3; position++) {
                    int selected = position;
                    List<String> trace = new ArrayList<>();
                    var types = List.of(type(), type(), type());
                    var failure = new IllegalStateException("read");
                    var brain = new ReadingBrain(types, trace, "read");
                    brain.reader = key -> {
                        if (!failInGetter && types.indexOf(key) == selected) throw failure;
                        return Optional.of(new Object());
                    };
                    AtomicInteger next = new AtomicInteger();
                    LivingEntity entity = owner(() -> {
                        if (failInGetter && next.getAndIncrement() == selected) throw failure;
                        return brain;
                    }, trace);
                    var mapper = result(() -> {
                        fail("mapper must not run after a failed read");
                        return (Function3<Object, Object, Object, Trigger<LivingEntity>>) null;
                    }, () -> "mapper");
                    var behavior = shot(types.stream().map(INSTANCE::present).toList(), mapper, generic);
                    assertSame(failure, assertThrows(IllegalStateException.class, () -> behavior.trigger(null, entity, 1L)));
                    List<String> expected = reads(position, "read");
                    expected.add("brain");
                    if (!failInGetter) expected.add("read:" + position);
                    assertEquals(expected, trace);
                }
            }
        }
    }

    @Test
    void getBrainPayloadMapperApplyAndFinalTriggerReentryKeepInvocationLocalState() {
        for (int site = 0; site < 5; site++) {
            assertEquals(reentry(site, false), reentry(site, true));
        }
    }

    private static List<String> reentry(int site, boolean generic) {
        List<String> trace = new ArrayList<>();
        var type = type();
        var outer = new ReadingBrain(List.of(type), trace, "outer");
        var inner = new ReadingBrain(List.of(type), trace, "inner");
        Object outerValue = new Object();
        Object innerValue = new Object();
        Object outerReplacement = new Object();
        Object innerReplacement = new Object();
        outer.setMemory(type, outerValue);
        inner.setMemory(type, innerValue);
        AtomicInteger depth = new AtomicInteger();
        AtomicInteger getterCalls = new AtomicInteger();
        AtomicInteger payloadCalls = new AtomicInteger();
        AtomicInteger triggers = new AtomicInteger();
        AtomicReference<OneShot<LivingEntity>> active = new AtomicReference<>();
        LivingEntity innerOwner = owner(() -> inner, trace);
        Runnable reenter = () -> {
            trace.add("enter");
            depth.incrementAndGet();
            try {
                assertTrue(active.get().trigger(null, innerOwner, 2L));
            } finally {
                depth.decrementAndGet();
                trace.add("leave");
            }
        };
        LivingEntity outerOwner = owner(() -> {
            if (site == 0 && getterCalls.getAndIncrement() == 1) reenter.run();
            return outer;
        }, trace);
        outer.reader = key -> {
            if (site == 1 && payloadCalls.getAndIncrement() == 1) reenter.run();
            return Optional.of(outerValue);
        };
        inner.reader = key -> Optional.of(innerValue);
        var mapper = result(() -> {
            int callDepth = depth.get();
            trace.add("mapper:" + callDepth);
            if (site == 2 && callDepth == 0) reenter.run();
            return (Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
                trace.add("apply:" + callDepth);
                Object expected = callDepth == 0 ? outerValue : innerValue;
                for (Object accessor : List.of(a, b, c)) assertSame(expected, INSTANCE.get(present(accessor)));
                if (site == 3 && callDepth == 0) reenter.run();
                return (level, entity, time) -> {
                    assertEquals(callDepth == 0 ? 1L : 2L, time);
                    trace.add("trigger:" + callDepth);
                    if (site == 4 && callDepth == 0) reenter.run();
                    for (Object accessor : List.of(a, b, c)) {
                        assertSame(expected, INSTANCE.get(present(accessor)));
                        present(accessor).set(callDepth == 0 ? outerReplacement : innerReplacement);
                    }
                    triggers.incrementAndGet();
                    return true;
                };
            };
        }, () -> "mapper");
        var repeated = INSTANCE.present(type);
        active.set(shot(List.of(repeated, repeated, repeated), mapper, generic));
        assertTrue(active.get().trigger(null, outerOwner, 1L));
        assertEquals(2, triggers.get());
        assertSame(outerReplacement, outer.getMemories().get(type).orElseThrow().getValue());
        assertSame(innerReplacement, inner.getMemories().get(type).orElseThrow().getValue());
        List<String> expected = new ArrayList<>(List.of("brain", "outer:0", "brain", "outer:0",
            "brain", "outer:0", "mapper:0", "apply:0", "trigger:0"));
        List<String> nested = List.of("enter", "brain", "inner:0", "brain", "inner:0", "brain", "inner:0",
            "mapper:1", "apply:1", "trigger:1", "leave");
        expected.addAll(new int[] {3, 4, 7, 8, 9}[site], nested);
        assertEquals(expected, trace);
        return trace;
    }

    @Test
    void lifecycleKeepsFalseExceptionAndReentrantStatusSemantics() {
        for (boolean generic : new boolean[] {false, true}) {
            var type = type();
            var brain = brain(List.of(type));
            brain.setMemory(type, new Object());
            List<String> trace = new ArrayList<>();
            LivingEntity entity = owner(() -> brain, trace);
            AtomicInteger mode = new AtomicInteger();
            AtomicReference<OneShot<LivingEntity>> active = new AtomicReference<>();
            var failure = new IllegalStateException("trigger");
            var mapper = INSTANCE.point((Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) ->
                (level, owner, time) -> {
                    trace.add("trigger:" + mode.get());
                    return switch (mode.get()) {
                        case 0 -> false;
                        case 1 -> true;
                        case 2 -> throw failure;
                        case 3 -> {
                            mode.set(1);
                            assertTrue(active.get().tryStart(level, owner, time));
                            yield false;
                        }
                        case 4 -> {
                            active.get().doStop(level, owner, time);
                            yield true;
                        }
                        default -> throw new AssertionError(mode.get());
                    };
                });
            var repeated = INSTANCE.present(type);
            var behavior = shot(List.of(repeated, repeated, repeated), mapper, generic);
            active.set(behavior);
            assertFalse(behavior.tryStart(null, entity, 1L));
            assertEquals(Behavior.Status.STOPPED, behavior.getStatus());
            mode.set(1);
            assertTrue(behavior.tryStart(null, entity, 2L));
            assertEquals(Behavior.Status.RUNNING, behavior.getStatus());
            mode.set(0);
            assertFalse(behavior.tryStart(null, entity, 3L));
            assertEquals(Behavior.Status.RUNNING, behavior.getStatus());
            mode.set(2);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> behavior.tryStart(null, entity, 4L)));
            assertEquals(Behavior.Status.RUNNING, behavior.getStatus());
            int calls = trace.size();
            behavior.tickOrStop(null, entity, 5L);
            assertEquals(calls, trace.size());
            assertEquals(Behavior.Status.STOPPED, behavior.getStatus());
            mode.set(3);
            assertFalse(behavior.tryStart(null, entity, 6L));
            assertEquals(Behavior.Status.RUNNING, behavior.getStatus(), "outer false must retain nested start");
            mode.set(4);
            assertTrue(behavior.tryStart(null, entity, 7L));
            assertEquals(Behavior.Status.RUNNING, behavior.getStatus(), "outer success follows nested stop");
        }
    }

    @Test
    void debugRemainsDynamicOrderedAndStopsOnTheSameException() {
        for (boolean generic : new boolean[] {false, true}) {
            List<String> trace = new ArrayList<>();
            AtomicReference<String> name = new AtomicReference<>("first");
            AtomicInteger failAt = new AtomicInteger(-1);
            var failure = new IllegalStateException("debug");
            List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                int index = i;
                var type = new MemoryModuleType<Object>(Optional.empty()) {
                    @Override
                    public String toString() {
                        trace.add("arg" + index);
                        if (failAt.get() == index + 1) throw failure;
                        return name.get() + ":" + index;
                    }
                };
                args.add(INSTANCE.present(type));
            }
            var mapper = result(() -> {
                fail("debug must not run mapper");
                return (Function3<Object, Object, Object, Trigger<LivingEntity>>) null;
            }, () -> {
                trace.add("mapper");
                if (failAt.get() == 0) throw failure;
                return "mapper-" + name.get();
            });
            var behavior = shot(args, mapper, generic);
            assertTrue(trace.isEmpty());
            for (String current : List.of("first", "second")) {
                name.set(current);
                String expected = "OneShot[mapper-" + current;
                for (int i = 0; i < 3; i++) expected += " * M[Present[memory=" + current + ":" + i + "]]";
                expected += "]";
                trace.clear();
                assertEquals(expected, behavior.debugString());
                assertEquals(List.of("mapper", "arg0", "arg1", "arg2"), trace);
                trace.clear();
                assertEquals(expected, behavior.toString());
                assertEquals(List.of("mapper", "arg0", "arg1", "arg2"), trace);
            }
            for (int site = 0; site < 4; site++) {
                failAt.set(site);
                for (boolean toString : new boolean[] {false, true}) {
                    trace.clear();
                    assertSame(failure, assertThrows(IllegalStateException.class,
                        () -> { if (toString) behavior.toString(); else behavior.debugString(); }));
                    assertEquals(List.of("mapper", "arg0", "arg1", "arg2").subList(0, site + 1), trace);
                }
            }
        }
    }

    @Test
    void arbitraryResultAndNonAp3PathsRetainCallbacks() {
        var type = type();
        var brain = brain(List.of(type));
        Object value = new Object();
        Object token = new Object();
        brain.setMemory(type, value);
        List<String> trace = new ArrayList<>();
        LivingEntity entity = owner(() -> brain, trace);
        var repeated = INSTANCE.present(type);
        var arbitraryMapper = INSTANCE.point((Function3<Object, Object, Object, Object>) (a, b, c) -> token);
        BehaviorBuilder<LivingEntity, Object> arbitrary = group(List.of(repeated, repeated, repeated), arbitraryMapper, false);
        assertSame(token, BehaviorBuilder.get(arbitrary).tryTrigger(null, entity, 1L));
        for (int arity : new int[] {2, 4}) {
            for (boolean generic : new boolean[] {false, true}) {
                List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                for (int i = 0; i < arity; i++) args.add(repeated);
                Trigger<LivingEntity> callback = (level, owner, time) -> {
                    trace.add("trigger");
                    return true;
                };
                Object function = arity == 2
                    ? (BiFunction<Object, Object, Trigger<LivingEntity>>) (a, b) -> callback
                    : (Function4<Object, Object, Object, Object, Trigger<LivingEntity>>) (a, b, c, d) -> callback;
                trace.clear();
                assertTrue(shot(args, INSTANCE.point(function), generic).trigger(null, entity, 1L));
                List<String> expected = new ArrayList<>();
                for (int i = 0; i < arity; i++) expected.add("brain");
                expected.add("trigger");
                assertEquals(expected, trace);
            }
        }
        MemoryCondition<IdF.Mu, Object> custom = new MemoryCondition<>() {
            @Override
            public MemoryModuleType<Object> memory() {
                trace.add("memory");
                return type;
            }

            @Override
            public MemoryStatus condition() {
                throw new AssertionError("custom condition status must not be inspected");
            }

            @Override
            public MemoryAccessor<IdF.Mu, Object> createAccessor(Brain<?> owner, Optional<Object> payload) {
                trace.add("custom");
                return new MemoryAccessor<>(owner, type, IdF.create(payload.orElseThrow()));
            }
        };
        var mapped = INSTANCE.map(accessor -> {
            trace.add("mapped");
            return accessor;
        }, repeated);
        var mapper = INSTANCE.point((Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) -> {
            for (Object accessor : List.of(a, b, c)) assertSame(value, INSTANCE.get(present(accessor)));
            trace.add("apply");
            return (level, owner, time) -> {
                trace.add("trigger");
                return true;
            };
        });
        trace.clear();
        var customShot = shot(List.of(new BehaviorBuilder.PureMemory<>(custom), mapped, repeated), mapper, false);
        assertTrue(trace.isEmpty());
        assertTrue(customShot.trigger(null, entity, 1L));
        assertEquals(List.of("brain", "memory", "custom", "brain", "mapped", "brain", "apply", "trigger"), trace);
        trace.clear();
        var constant = BehaviorBuilder.<LivingEntity>create(instance -> instance.point((level, owner, time) -> {
            trace.add("constant");
            return false;
        }));
        assertFalse(constant.trigger(null, entity, 1L));
        assertEquals(List.of("constant"), trace);
        for (boolean predicate : new boolean[] {false, true}) {
            trace.clear();
            var sequence = BehaviorBuilder.<LivingEntity>sequence((level, owner, time) -> {
                trace.add("predicate");
                return predicate;
            }, (level, owner, time) -> {
                trace.add("body");
                return true;
            });
            assertEquals(predicate, sequence.trigger(null, entity, 1L));
            assertEquals(predicate ? List.of("predicate", "body") : List.of("predicate"), trace);
        }
    }

    @Test
    void constructionKeepsInitializerAndFourUnboxFailureOrder() {
        AtomicInteger initializers = new AtomicInteger();
        var type = type();
        var repeated = INSTANCE.present(type);
        var mapper = INSTANCE.point((Function3<Object, Object, Object, Trigger<LivingEntity>>) (a, b, c) ->
            (level, entity, time) -> true);
        var behavior = BehaviorBuilder.<LivingEntity>create(instance -> {
            initializers.incrementAndGet();
            return BehaviorBuilderAp3DispatchParityTestSuite.<Trigger<LivingEntity>>group(
                List.of(repeated, repeated, repeated), mapper, false);
        });
        assertNotNull(behavior);
        assertEquals(1, initializers.get());
        var failure = new IllegalArgumentException("initializer");
        assertSame(failure, assertThrows(IllegalArgumentException.class,
            () -> BehaviorBuilder.<LivingEntity>create(instance -> { throw failure; })));
        assertThrows(NullPointerException.class, () -> BehaviorBuilder.<LivingEntity>create(instance -> null));
        assertThrows(NullPointerException.class,
            () -> BehaviorBuilder.create((Function<BehaviorBuilder.Instance<LivingEntity>,
                App<BehaviorBuilder.Mu<LivingEntity>, Trigger<LivingEntity>>>) null));
        App<BehaviorBuilder.Mu<LivingEntity>, Trigger<LivingEntity>> alienTrigger = new App<>() {};
        assertThrows(ClassCastException.class, () -> BehaviorBuilder.<LivingEntity>create(instance -> alienTrigger));
        App<BehaviorBuilder.Mu<LivingEntity>, Object> alien = new App<>() {};
        for (int position = 0; position < 4; position++) {
            for (boolean nullFirst : new boolean[] {false, true}) {
                List<App<BehaviorBuilder.Mu<LivingEntity>, ?>> inputs =
                    new ArrayList<>(List.of(repeated, repeated, repeated, mapper));
                inputs.set(position, nullFirst ? null : alien);
                if (position < 3) inputs.set(position + 1, nullFirst ? alien : null);
                Class<? extends RuntimeException> expected = nullFirst ? NullPointerException.class : ClassCastException.class;
                assertThrows(expected, () -> BehaviorBuilder.<LivingEntity>create(instance ->
                    BehaviorBuilderAp3DispatchParityTestSuite.<Trigger<LivingEntity>>group(
                        inputs.subList(0, 3), inputs.get(3), false)));
            }
        }
    }
}
