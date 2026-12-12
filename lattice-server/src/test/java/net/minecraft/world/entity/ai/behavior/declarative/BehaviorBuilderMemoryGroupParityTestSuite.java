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
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Uses only the pre-optimization API so the same suite can run against both server jars. */
public class BehaviorBuilderMemoryGroupParityTestSuite {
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

    private static class ReadingBrain extends Brain<LivingEntity> {
        final List<String> trace;
        final String name;
        final List<MemoryModuleType<Object>> types;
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
            trace.add(name + ":" + types.indexOf(key));
            return reader == null ? super.getMemoryInternal(key) : (Optional<U>) reader.apply(key);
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

    private static <A> BehaviorBuilder<LivingEntity, A> result(
        Supplier<A> action, Supplier<String> debug
    ) {
        return new BehaviorBuilder<>(new BehaviorBuilder.TriggerWithResult<LivingEntity, A>() {
            @Override
            public A tryTrigger(ServerLevel level, LivingEntity entity, long time) {
                return action.get();
            }

            @Override
            public String debugString() {
                return debug.get();
            }
        });
    }

    private static <A> BehaviorBuilder<LivingEntity, A> legacy(App<BehaviorBuilder.Mu<LivingEntity>, A> app) {
        // Transparent wrapper prevents direct PureMemory specialization without changing its trigger.
        return new BehaviorBuilder<>(BehaviorBuilder.get(app));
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
    private static BehaviorBuilder<LivingEntity, Object> group(
        List<? extends App<BehaviorBuilder.Mu<LivingEntity>, ?>> arguments,
        App<BehaviorBuilder.Mu<LivingEntity>, ?> mapper,
        boolean forceLegacy
    ) {
        App[] apps = new App[arguments.size()];
        for (int i = 0; i < apps.length; i++) {
            apps[i] = forceLegacy ? legacy((App) arguments.get(i)) : arguments.get(i);
        }
        return switch (apps.length) {
            case 2 -> (BehaviorBuilder) INSTANCE.ap2((App) mapper, apps[0], apps[1]);
            case 3 -> (BehaviorBuilder) INSTANCE.ap3((App) mapper, apps[0], apps[1], apps[2]);
            case 4 -> (BehaviorBuilder) INSTANCE.ap4((App) mapper, apps[0], apps[1], apps[2], apps[3]);
            default -> throw new AssertionError(apps.length);
        };
    }

    private static Object function(int arity, Function<List<Object>, Object> apply) {
        return switch (arity) {
            case 2 -> (BiFunction<Object, Object, Object>) (a, b) -> apply.apply(List.of(a, b));
            case 3 -> (Function3<Object, Object, Object, Object>) (a, b, c) -> apply.apply(List.of(a, b, c));
            case 4 -> (Function4<Object, Object, Object, Object, Object>) (a, b, c, d) -> apply.apply(List.of(a, b, c, d));
            default -> throw new AssertionError(arity);
        };
    }

    private static Object run(BehaviorBuilder<LivingEntity, Object> group, LivingEntity owner) {
        return BehaviorBuilder.get(group).tryTrigger(null, owner, 42L);
    }

    private static List<String> reads(int count, String name) {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            expected.add("brain");
            expected.add(name + ":" + i);
        }
        return expected;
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
    void allAritiesConditionsStatesAndFailurePositionsMatchLegacy() {
        for (int arity = 2; arity <= 4; arity++) {
            for (int kind = 0; kind < 3; kind++) {
                for (int state = 0; state < 3; state++) {
                    for (int position = 0; position < arity; position++) {
                        List<String> direct = matrix(arity, kind, state, position, false);
                        assertEquals(direct, matrix(arity, kind, state, position, true));
                    }
                }
            }
        }
    }

    private static List<String> matrix(int arity, int kind, int state, int position, boolean legacy) {
        List<String> trace = new ArrayList<>();
        List<MemoryModuleType<Object>> types = new ArrayList<>();
        for (int i = 0; i < arity; i++) types.add(type());
        ReadingBrain brain = new ReadingBrain(types, trace, "read");
        Object value = new Object();
        Optional<Object> payload = Optional.of(value);
        brain.reader = key -> {
            int index = types.indexOf(key);
            if (index == position) return state == 0 ? null : state == 1 ? Optional.empty() : payload;
            return kind == 1 ? Optional.empty() : payload;
        };
        List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
        for (var type : types) args.add(condition(kind, type));
        Object token = new Object();
        BehaviorBuilder<LivingEntity, Object> mapper = result(() -> {
            trace.add("mapper");
            return function(arity, accessors -> {
                trace.add("apply");
                for (int i = 0; i < arity; i++) {
                    MemoryAccessor<?, ?> accessor = (MemoryAccessor<?, ?>) accessors.get(i);
                    assertNotNull(accessor.value());
                    if (kind == 0) {
                        assertSame(i == position && state == 1 ? Optional.empty() : payload, registered(accessor));
                    } else if (kind == 1) {
                        assertTrue(accessor.value() instanceof Const);
                    } else {
                        assertSame(value, INSTANCE.get(present(accessor)));
                    }
                    for (int j = 0; j < i; j++) assertNotSame(accessors.get(j), accessor);
                }
                return token;
            });
        }, () -> "mapper");
        boolean success = state != 0 && (kind == 0 || kind == 1 && state == 1 || kind == 2 && state == 2);
        Object actual = run(group(args, mapper, legacy), owner(() -> brain, trace));
        if (success) assertSame(token, actual);
        else assertNull(actual);
        List<String> expected = reads(success ? arity : position + 1, "read");
        if (success) {
            expected.add("mapper");
            expected.add("apply");
        }
        assertEquals(expected, trace, "arity=" + arity + ", kind=" + kind + ", state=" + state + ", position=" + position);
        return trace;
    }

    @Test
    void mixedConditionsPreservePayloadKindsAndFailureOrder() {
        for (int arity = 2; arity <= 4; arity++) {
            for (int rotation = 0; rotation < 3; rotation++) {
                for (boolean registeredPresent : new boolean[] {false, true}) {
                    for (int failure = -1; failure < arity; failure++) {
                        assertEquals(
                            mixedMatrix(arity, rotation, registeredPresent, failure, false),
                            mixedMatrix(arity, rotation, registeredPresent, failure, true)
                        );
                    }
                }
            }
        }
    }

    private static List<String> mixedMatrix(int arity, int rotation, boolean registeredPresent, int failure, boolean legacy) {
        List<String> trace = new ArrayList<>();
        List<MemoryModuleType<Object>> types = new ArrayList<>();
        List<Optional<Object>> payloads = new ArrayList<>();
        List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
        for (int i = 0; i < arity; i++) {
            var type = type();
            int kind = (i + rotation) % 3;
            types.add(type);
            payloads.add(kind == 1 || kind == 0 && !registeredPresent ? Optional.empty() : Optional.of(new Object()));
            args.add(condition(kind, type));
        }
        ReadingBrain brain = new ReadingBrain(types, trace, "read");
        brain.reader = key -> {
            int index = types.indexOf(key);
            if (index != failure) return payloads.get(index);
            return switch ((index + rotation) % 3) {
                case 0 -> null;
                case 1 -> Optional.of(new Object());
                case 2 -> Optional.empty();
                default -> throw new AssertionError(index);
            };
        };
        Object token = new Object();
        var mapper = result(() -> {
            trace.add("mapper");
            return function(arity, accessors -> {
                trace.add("apply");
                for (int i = 0; i < arity; i++) {
                    MemoryAccessor<?, ?> accessor = (MemoryAccessor<?, ?>) accessors.get(i);
                    switch ((i + rotation) % 3) {
                        case 0 -> assertSame(payloads.get(i), registered(accessor));
                        case 1 -> assertTrue(accessor.value() instanceof Const);
                        case 2 -> assertSame(payloads.get(i).orElseThrow(), INSTANCE.get(present(accessor)));
                        default -> throw new AssertionError(i);
                    }
                    for (int j = 0; j < i; j++) assertNotSame(accessors.get(j), accessor);
                }
                return token;
            });
        }, () -> "mapper");
        Object actual = run(group(args, mapper, legacy), owner(() -> brain, trace));
        List<String> expected = reads(failure < 0 ? arity : failure + 1, "read");
        if (failure < 0) {
            assertSame(token, actual);
            expected.addAll(List.of("mapper", "apply"));
        } else {
            assertNull(actual);
        }
        assertEquals(expected, trace, "arity=" + arity + ", rotation=" + rotation
            + ", registeredPresent=" + registeredPresent + ", failure=" + failure + ", legacy=" + legacy);
        return trace;
    }

    @Test
    void ordinaryBrainReadsDynamicValuesExactlyOnceAndShortCircuitsOnNull() {
        for (int arity = 2; arity <= 4; arity++) {
            for (boolean legacy : new boolean[] {false, true}) {
                var type = type();
                Brain<LivingEntity> brain = brain(List.of(type));
                AtomicInteger reads = new AtomicInteger();
                Object value = new Object();
                brain.getMemories().put(type, Optional.of(new ExpirableValue<Object>(value, Long.MAX_VALUE) {
                    @Override
                    public Object getValue() {
                        return reads.getAndIncrement() == 0 ? value : null;
                    }
                }));
                List<String> trace = new ArrayList<>();
                List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                for (int i = 0; i < arity; i++) args.add(INSTANCE.present(type));
                var mapper = result(() -> {
                    fail("mapper must not run after the second dynamic read returns null");
                    return new Object();
                }, () -> "mapper");
                assertNull(run(group(args, mapper, legacy), owner(() -> brain, trace)));
                assertEquals(2, reads.get());
                assertEquals(List.of("brain", "brain"), trace);
            }
        }
    }

    @Test
    void dynamicNullValueStillPassesAbsentAndRegisteredWithRepeatedBuilder() {
        for (int arity = 2; arity <= 4; arity++) {
            for (int kind = 0; kind < 3; kind++) {
                for (boolean legacy : new boolean[] {false, true}) {
                    var type = type();
                    Brain<LivingEntity> brain = brain(List.of(type));
                    AtomicInteger valueReads = new AtomicInteger();
                    brain.getMemories().put(type, Optional.of(new ExpirableValue<Object>(new Object(), Long.MAX_VALUE) {
                        @Override
                        public Object getValue() {
                            valueReads.incrementAndGet();
                            return null;
                        }
                    }));
                    List<String> trace = new ArrayList<>();
                    var repeated = condition(kind, type);
                    List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                    for (int i = 0; i < arity; i++) args.add(repeated);
                    int selectedKind = kind;
                    Object token = new Object();
                    var mapper = result(() -> {
                        trace.add("mapper");
                        return function(args.size(), accessors -> {
                            trace.add("apply");
                            for (int i = 0; i < accessors.size(); i++) {
                                if (selectedKind == 0) assertTrue(registered(accessors.get(i)).isEmpty());
                                else assertTrue(((MemoryAccessor<?, ?>) accessors.get(i)).value() instanceof Const);
                                for (int j = 0; j < i; j++) assertNotSame(accessors.get(j), accessors.get(i));
                            }
                            return token;
                        });
                    }, () -> "mapper");
                    Object actual = run(group(args, mapper, legacy), owner(() -> brain, trace));
                    int expectedReads = kind == 2 ? 1 : arity;
                    assertEquals(expectedReads, valueReads.get());
                    List<String> expected = new ArrayList<>();
                    for (int i = 0; i < expectedReads; i++) expected.add("brain");
                    if (kind == 2) assertNull(actual);
                    else {
                        assertSame(token, actual);
                        expected.addAll(List.of("mapper", "apply"));
                    }
                    assertEquals(expected, trace);
                }
            }
        }
    }

    @Test
    void repeatedMemoryKeepsEachPayloadAndAccessorBoundToItsOwnBrain() {
        for (int arity = 2; arity <= 4; arity++) {
            for (boolean legacy : new boolean[] {false, true}) {
                var type = type();
                List<String> trace = new ArrayList<>();
                List<ReadingBrain> brains = new ArrayList<>();
                List<Object> values = new ArrayList<>();
                List<Object> replacements = new ArrayList<>();
                List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                for (int i = 0; i < arity; i++) {
                    ReadingBrain brain = new ReadingBrain(List.of(type), trace, "read" + i);
                    Object value = new Object();
                    brain.setMemory(type, value);
                    brains.add(brain);
                    values.add(value);
                    replacements.add(new Object());
                    args.add(INSTANCE.present(type));
                }
                Object overwritten = new Object();
                brains.get(1).reader = key -> {
                    brains.get(0).setMemory(type, overwritten);
                    return Optional.of(values.get(1));
                };
                AtomicInteger next = new AtomicInteger();
                Object token = new Object();
                var mapper = result(() -> {
                    trace.add("mapper");
                    for (var brain : brains) brain.eraseMemory(type);
                    return function(args.size(), accessors -> {
                        trace.add("apply");
                        for (int i = 0; i < accessors.size(); i++) {
                            assertSame(values.get(i), INSTANCE.get(present(accessors.get(i))));
                            present(accessors.get(i)).set(replacements.get(i));
                        }
                        return token;
                    });
                }, () -> "mapper");
                assertSame(token, run(group(args, mapper, legacy), owner(() -> brains.get(next.getAndIncrement()), trace)));
                assertEquals(arity, next.get());
                for (int i = 0; i < arity; i++) assertSame(replacements.get(i), brains.get(i).getMemory(type).orElseThrow());
                List<String> expected = new ArrayList<>();
                for (int i = 0; i < arity; i++) {
                    expected.add("brain");
                    expected.add("read" + i + ":0");
                }
                expected.add("mapper");
                expected.add("apply");
                assertEquals(expected, trace);
            }
        }
    }

    @Test
    void getterMapperAndApplyReentryKeepOuterAndInnerPayloadsSeparate() {
        for (int arity = 2; arity <= 4; arity++) {
            for (boolean legacy : new boolean[] {false, true}) {
                for (int site = 0; site < 3; site++) {
                    int reentrySite = site;
                    var type = type();
                    List<String> trace = new ArrayList<>();
                    ReadingBrain outer = new ReadingBrain(List.of(type), trace, "outer");
                    ReadingBrain inner = new ReadingBrain(List.of(type), trace, "inner");
                    Object outerValue = new Object();
                    Object innerValue = new Object();
                    Object token = new Object();
                    outer.setMemory(type, outerValue);
                    inner.setMemory(type, innerValue);
                    LivingEntity outerOwner = owner(() -> outer, trace);
                    LivingEntity innerOwner = owner(() -> inner, trace);
                    AtomicReference<BehaviorBuilder<LivingEntity, Object>> active = new AtomicReference<>();
                    AtomicInteger depth = new AtomicInteger();
                    AtomicInteger reads = new AtomicInteger();
                    AtomicInteger applies = new AtomicInteger();
                    Runnable reenter = () -> {
                        depth.incrementAndGet();
                        try {
                            assertSame(token, run(active.get(), innerOwner));
                        } finally {
                            depth.decrementAndGet();
                        }
                    };
                    outer.reader = key -> {
                        if (reentrySite == 0 && reads.getAndIncrement() == 1) reenter.run();
                        return Optional.of(outerValue);
                    };
                    List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                    for (int i = 0; i < arity; i++) args.add(INSTANCE.present(type));
                    var mapper = result(() -> {
                        if (reentrySite == 1 && depth.get() == 0) reenter.run();
                        return function(args.size(), accessors -> {
                            Object expected = depth.get() == 0 ? outerValue : innerValue;
                            for (Object accessor : accessors) assertSame(expected, INSTANCE.get(present(accessor)));
                            if (reentrySite == 2 && depth.get() == 0) {
                                reenter.run();
                                for (Object accessor : accessors) assertSame(outerValue, INSTANCE.get(present(accessor)));
                            }
                            applies.incrementAndGet();
                            return token;
                        });
                    }, () -> "mapper");
                    active.set(group(args, mapper, legacy));
                    assertSame(token, run(active.get(), outerOwner));
                    assertEquals(2, applies.get());
                    assertEquals(arity * 4, trace.size());
                }
            }
        }
    }

    @Test
    void customConditionsAndMappedArgumentsKeepTheirCallbacks() {
        for (int arity = 2; arity <= 4; arity++) {
            for (boolean legacy : new boolean[] {false, true}) {
                var type = type();
                List<String> trace = new ArrayList<>();
                ReadingBrain brain = new ReadingBrain(List.of(type), trace, "read");
                Object value = new Object();
                brain.setMemory(type, value);
                MemoryCondition<IdF.Mu, Object> custom = new MemoryCondition<>() {
                    @Override
                    public MemoryModuleType<Object> memory() {
                        trace.add("memory");
                        return type;
                    }

                    @Override
                    public MemoryStatus condition() {
                        fail("custom condition status must not be inspected");
                        return MemoryStatus.VALUE_PRESENT;
                    }

                    @Override
                    public MemoryAccessor<IdF.Mu, Object> createAccessor(Brain<?> owner, Optional<Object> payload) {
                        trace.add("custom");
                        return new MemoryAccessor<>(owner, type, IdF.create(payload.orElseThrow()));
                    }
                };
                List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                args.add(new BehaviorBuilder.PureMemory<>(custom));
                args.add(INSTANCE.map(accessor -> {
                    trace.add("mapped");
                    return accessor;
                }, INSTANCE.present(type)));
                for (int i = 2; i < arity; i++) args.add(INSTANCE.present(type));
                var mapper = result(() -> {
                    trace.add("mapper");
                    return function(args.size(), accessors -> {
                        trace.add("apply");
                        for (Object accessor : accessors) assertSame(value, INSTANCE.get(present(accessor)));
                        return value;
                    });
                }, () -> "mapper");
                var group = group(args, mapper, legacy);
                assertTrue(trace.isEmpty(), "constructing a custom condition must not call its methods");
                assertSame(value, run(group, owner(() -> brain, trace)));
                List<String> expected = new ArrayList<>(List.of("brain", "memory", "read:0", "custom", "brain", "read:0", "mapped"));
                for (int i = 2; i < arity; i++) expected.addAll(List.of("brain", "read:0"));
                expected.addAll(List.of("mapper", "apply"));
                assertEquals(expected, trace);
            }
        }
    }

    @Test
    void mapperAndApplyNullsAndExceptionsPreserveReadOrderAndExceptionIdentity() {
        for (int arity = 2; arity <= 4; arity++) {
            for (boolean legacy : new boolean[] {false, true}) {
                for (int mode = 0; mode < 4; mode++) {
                    int selected = mode;
                    var type = type();
                    List<String> trace = new ArrayList<>();
                    ReadingBrain brain = new ReadingBrain(List.of(type), trace, "read");
                    brain.setMemory(type, new Object());
                    List<BehaviorBuilder<LivingEntity, ?>> args = new ArrayList<>();
                    for (int i = 0; i < arity; i++) args.add(INSTANCE.present(type));
                    RuntimeException failure = new IllegalArgumentException("identity");
                    var mapper = result(() -> {
                        trace.add("mapper");
                        if (selected == 0) return null;
                        if (selected == 1) throw failure;
                        return function(args.size(), accessors -> {
                            trace.add("apply");
                            if (selected == 3) throw failure;
                            return null;
                        });
                    }, () -> "mapper");
                    var group = group(args, mapper, legacy);
                    LivingEntity owner = owner(() -> brain, trace);
                    if (mode == 1 || mode == 3) assertSame(failure, assertThrows(RuntimeException.class, () -> run(group, owner)));
                    else assertNull(run(group, owner));
                    List<String> expected = new ArrayList<>();
                    for (int i = 0; i < arity; i++) expected.addAll(List.of("brain", "read:0"));
                    expected.add("mapper");
                    if (mode >= 2) expected.add("apply");
                    assertEquals(expected, trace);
                }
            }
        }
    }

    @Test
    void debugNamesRemainDynamicAndConstructionKeepsNullAndCastBehavior() {
        for (int arity = 2; arity <= 4; arity++) {
            AtomicReference<String> name = new AtomicReference<>("first");
            List<App<BehaviorBuilder.Mu<LivingEntity>, ?>> args = new ArrayList<>();
            for (int i = 0; i < arity; i++) args.add(INSTANCE.present(MemoryModuleType.LIKED_NOTEBLOCK_COOLDOWN_TICKS));
            var mapper = result(() -> function(args.size(), values -> values), name::get);
            var direct = group(args, mapper, false);
            var reference = group(args, mapper, true);
            for (String current : List.of("first", "second")) {
                name.set(current);
                String expected = current;
                for (var arg : args) expected += " * " + BehaviorBuilder.get(arg).debugString();
                assertEquals(expected, BehaviorBuilder.get(direct).debugString());
                assertEquals(expected, BehaviorBuilder.get(reference).debugString());
                assertEquals(expected, BehaviorBuilder.get(direct).toString());
            }
            List<App<BehaviorBuilder.Mu<LivingEntity>, ?>> nullArgs = new ArrayList<>(args);
            nullArgs.set(0, null);
            assertThrows(NullPointerException.class, () -> group(nullArgs, mapper, false));
            App<BehaviorBuilder.Mu<LivingEntity>, Object> alien = new App<>() {};
            List<App<BehaviorBuilder.Mu<LivingEntity>, ?>> invalid = new ArrayList<>(args);
            invalid.set(0, alien);
            assertThrows(ClassCastException.class, () -> group(invalid, null, false));
            assertThrows(NullPointerException.class, () -> group(nullArgs, alien, false));
            assertThrows(NullPointerException.class, () -> group(args, null, false));
        }
        assertNotNull(new BehaviorBuilder.PureMemory<LivingEntity, IdF.Mu, Object>(null));
        assertNotNull(INSTANCE.present(null));
        assertNotNull(INSTANCE.absent(null));
        assertNotNull(INSTANCE.registered(null));
        var nullType = INSTANCE.present((MemoryModuleType<Object>) null);
        Brain<LivingEntity> brain = brain(new ArrayList<>());
        Object value = new Object();
        brain.getMemories().put(null, Optional.of(ExpirableValue.of(value)));
        List<String> trace = new ArrayList<>();
        var mapper = result(() -> function(2, accessors -> {
            assertSame(value, INSTANCE.get(present(accessors.get(0))));
            assertSame(value, INSTANCE.get(present(accessors.get(1))));
            return value;
        }), () -> "mapper");
        assertSame(value, run(group(List.of(nullType, nullType), mapper, false), owner(() -> brain, trace)));
    }
}
