package net.minecraft.world.entity.ai.behavior;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

public class GateScanBoundaryTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static class Child implements BehaviorControl<LivingEntity> {
        final int index;
        final List<String> trace;
        Behavior.Status status = Behavior.Status.RUNNING;
        Runnable onTick = () -> {};
        Runnable onStop = () -> {};
        Runnable onStatus = () -> {};

        Child(int index, List<String> trace) {
            this.index = index;
            this.trace = trace;
        }

        public Behavior.Status getStatus() {
            trace.add("status:" + index + ":" + status);
            onStatus.run();
            return status;
        }
        public boolean tryStart(ServerLevel level, LivingEntity entity, long time) {
            trace.add("start:" + index);
            status = Behavior.Status.RUNNING;
            return true;
        }
        public void tickOrStop(ServerLevel level, LivingEntity entity, long time) {
            trace.add("tick:" + index);
            onTick.run();
        }
        public void doStop(ServerLevel level, LivingEntity entity, long time) {
            trace.add("stop:" + index);
            status = Behavior.Status.STOPPED;
            onStop.run();
        }
        public String debugString() { return "boundary"; }
    }

    private static class Context {
        final List<String> trace = new ArrayList<>();
        final List<Child> children = new ArrayList<>();
        final Set<MemoryModuleType<?>> memories = new LinkedHashSet<>();
        final LivingEntity owner;
        final GateBehavior<LivingEntity> gate;

        Context(int width, int mask) {
            this(width, mask, false);
        }

        Context(int width, int mask, boolean exitMemories) {
            List<Pair<? extends BehaviorControl<? super LivingEntity>, Integer>> entries = new ArrayList<>();
            for (int i = 0; i < width; i++) {
                Child child = new Child(i, trace);
                children.add(child);
                entries.add(Pair.of(child, i + 1));
            }
            Set<MemoryModuleType<?>> exit = new LinkedHashSet<>();
            if (exitMemories) {
                exit.add(new MemoryModuleType<>(Optional.empty()));
                exit.add(new MemoryModuleType<>(Optional.empty()));
            }
            memories.addAll(exit);
            gate = new GateBehavior<>(Map.of(), exit, GateBehavior.OrderPolicy.ORDERED,
                GateBehavior.RunningPolicy.TRY_ALL, entries);
            owner = exitMemories ? mock(LivingEntity.class) : null;
            if (exitMemories) {
                Brain<?> brain = mock(Brain.class);
                doAnswer(call -> {
                    trace.add("brain");
                    assertEquals(Behavior.Status.STOPPED, gate.getStatus());
                    return brain;
                }).when(owner).getBrain();
                int index = 0;
                for (MemoryModuleType<?> memory : exit) {
                    int memoryIndex = index++;
                    doAnswer(call -> {
                        trace.add("erase:" + memoryIndex);
                        assertEquals(Behavior.Status.STOPPED, gate.getStatus());
                        assertTrue(memories.remove(memory));
                        return null;
                    }).when(brain).eraseMemory(memory);
                }
            }
            assertTrue(gate.tryStart(null, owner, 0));
            for (Child child : children) {
                child.status = status(mask, child.index);
            }
            trace.clear();
        }

        void tick() { gate.tickOrStop(null, owner, 1); }
        void stop() { gate.doStop(null, owner, 1); }

        void assertStates(Behavior.Status gateStatus, int mask) {
            assertEquals(gateStatus, gate.getStatus());
            for (Child child : children) {
                // Inspect fields so assertions do not add status reads to the observed trace.
                assertEquals(status(mask, child.index), child.status, "child " + child.index);
            }
        }
    }

    private record ScanCase(int width, int mask) {}

    private static Stream<ScanCase> scanCases() {
        List<ScanCase> cases = new ArrayList<>();
        for (int width : new int[] {0, 1, 3, 6}) {
            int[] masks = switch (width) {
                case 0 -> new int[] {0};
                case 1 -> new int[] {0, 1};
                case 3 -> new int[] {0, 1, 2, 3, 4, 5, 6, 7};
                // First, middle and last singles, their pairs/triple, plus empty/full.
                case 6 -> new int[] {0, 1, 8, 32, 9, 33, 40, 41, 63};
                default -> throw new AssertionError(width);
            };
            for (int mask : masks) {
                cases.add(new ScanCase(width, mask));
            }
        }
        return cases.stream();
    }

    private static Stream<Arguments> tickCases() {
        return scanCases().flatMap(test -> Stream.of(Arguments.of(test, false), Arguments.of(test, true)));
    }

    private static Behavior.Status status(int mask, int index) {
        return (mask & (1 << index)) == 0 ? Behavior.Status.STOPPED : Behavior.Status.RUNNING;
    }

    private static String read(int index, int mask) {
        return "status:" + index + ":" + status(mask, index);
    }

    // Old transform-iterator semantics: one live read per slot, immediately followed by its callback.
    private static List<String> expectedPass(int width, int mask, String callback) {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < width; i++) {
            expected.add(read(i, mask));
            if ((mask & (1 << i)) != 0) {
                expected.add(callback + ":" + i);
            }
        }
        return expected;
    }

    @ParameterizedTest
    @MethodSource("tickCases")
    void tickRetainsLiveReadsCallbacksAndFinalScanPrefix(ScanCase test, boolean stopOnTick) {
        Context context = new Context(test.width, test.mask);
        if (stopOnTick) {
            for (Child child : context.children) {
                child.onTick = () -> child.status = Behavior.Status.STOPPED;
            }
        }
        List<String> expected = expectedPass(test.width, test.mask, "tick");
        int remaining = stopOnTick ? 0 : test.mask;
        // The separate final scan stops at the first RUNNING slot, or reads every slot.
        int prefix = remaining == 0 ? test.width : Integer.numberOfTrailingZeros(remaining) + 1;
        for (int i = 0; i < prefix; i++) {
            expected.add(read(i, remaining));
        }
        if (remaining == 0) {
            expected.addAll(expectedPass(test.width, 0, "stop"));
        }

        context.tick();

        assertEquals(expected, context.trace);
        context.assertStates(remaining == 0 ? Behavior.Status.STOPPED : Behavior.Status.RUNNING, remaining);
    }

    @ParameterizedTest
    @MethodSource("scanCases")
    void stopRetainsLiveReadsAndOnlyStopsRunningChildren(ScanCase test) {
        Context context = new Context(test.width, test.mask);
        for (Child child : context.children) {
            child.onStatus = () -> assertEquals(Behavior.Status.STOPPED, context.gate.getStatus());
            child.onStop = () -> assertEquals(Behavior.Status.STOPPED, context.gate.getStatus());
        }

        context.stop();

        assertEquals(expectedPass(test.width, test.mask, "stop"), context.trace);
        context.assertStates(Behavior.Status.STOPPED, 0);
    }

    @Test void laterChildCanStopEarlierChildBeforeFinalScan() {
        Context context = new Context(2, 3);
        Child first = context.children.get(0), last = context.children.get(1);
        last.onTick = () -> { first.status = Behavior.Status.STOPPED; last.status = Behavior.Status.STOPPED; };
        context.tick();
        assertEquals(List.of("status:0:RUNNING", "tick:0", "status:1:RUNNING", "tick:1",
            "status:0:STOPPED", "status:1:STOPPED", "status:0:STOPPED", "status:1:STOPPED"), context.trace);
        context.assertStates(Behavior.Status.STOPPED, 0);
    }

    @Test void tickReadsLaterChildAfterEarlierCallbackAndRechecksRestartedEarlierChild() {
        Context context = new Context(3, 7);
        Child first = context.children.get(0), middle = context.children.get(1), last = context.children.get(2);
        first.onTick = () -> { first.status = Behavior.Status.STOPPED; middle.status = Behavior.Status.STOPPED; };
        last.onTick = () -> { first.tryStart(null, null, 1); last.status = Behavior.Status.STOPPED; };

        context.tick();

        assertEquals(List.of("status:0:RUNNING", "tick:0", "status:1:STOPPED", "status:2:RUNNING",
            "tick:2", "start:0", "status:0:RUNNING"), context.trace);
        context.assertStates(Behavior.Status.RUNNING, 1);
    }

    @Test void stopUsesLiveSiblingStatesWithoutRevisitingRestartedEarlierChildAndErasesMemoriesLast() {
        Context context = new Context(3, 7, true);
        Child first = context.children.get(0), middle = context.children.get(1), last = context.children.get(2);
        for (Child child : context.children) {
            child.onStatus = () -> {
                assertEquals(Behavior.Status.STOPPED, context.gate.getStatus());
                assertEquals(2, context.memories.size());
            };
        }
        first.onStop = () -> {
            assertEquals(Behavior.Status.STOPPED, context.gate.getStatus());
            assertEquals(2, context.memories.size());
            middle.doStop(null, context.owner, 1);
        };
        last.onStop = () -> {
            assertEquals(Behavior.Status.STOPPED, context.gate.getStatus());
            assertEquals(2, context.memories.size());
            first.tryStart(null, context.owner, 1);
        };

        context.stop();

        assertEquals(List.of("status:0:RUNNING", "stop:0", "stop:1", "status:1:STOPPED",
            "status:2:RUNNING", "stop:2", "start:0", "brain", "erase:0", "brain", "erase:1"), context.trace);
        context.assertStates(Behavior.Status.STOPPED, 1);
        assertTrue(context.memories.isEmpty());
    }

    @Test void automaticStopErasesExitMemoriesAfterBothCompleteStatusScans() {
        Context context = new Context(1, 1, true);
        context.children.get(0).onTick = () -> context.children.get(0).status = Behavior.Status.STOPPED;

        context.tick();

        assertEquals(List.of("status:0:RUNNING", "tick:0", "status:0:STOPPED", "status:0:STOPPED",
            "brain", "erase:0", "brain", "erase:1"), context.trace);
        context.assertStates(Behavior.Status.STOPPED, 0);
        assertTrue(context.memories.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void tickCallbackFailureShortCircuitsWithoutFinalScanOrCleanup(int failingIndex) {
        Context context = new Context(3, 7, true);
        RuntimeException failure = new IllegalStateException("tick failure");
        for (Child child : context.children) {
            child.onTick = () -> {
                child.status = Behavior.Status.STOPPED;
                if (child.index == failingIndex) {
                    throw failure;
                }
            };
        }

        assertSame(failure, assertThrows(IllegalStateException.class, context::tick));

        assertEquals(expectedPass(failingIndex + 1, 7, "tick"), context.trace);
        context.assertStates(Behavior.Status.RUNNING, 7 & ~((1 << (failingIndex + 1)) - 1));
        assertEquals(2, context.memories.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void stopCallbackFailureShortCircuitsWithGateAlreadyStoppedAndMemoriesIntact(int failingIndex) {
        Context context = new Context(3, 7, true);
        RuntimeException failure = new IllegalStateException("stop failure");
        for (Child child : context.children) {
            child.onStop = () -> {
                assertEquals(Behavior.Status.STOPPED, context.gate.getStatus());
                if (child.index == failingIndex) {
                    throw failure;
                }
            };
        }

        assertSame(failure, assertThrows(IllegalStateException.class, context::stop));

        assertEquals(expectedPass(failingIndex + 1, 7, "stop"), context.trace);
        context.assertStates(Behavior.Status.STOPPED, 7 & ~((1 << (failingIndex + 1)) - 1));
        assertEquals(2, context.memories.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void statusFailureShortCircuitsTickOrStopBeforeItsCallback(boolean stopping) {
        Context context = new Context(3, 7, true);
        RuntimeException failure = new IllegalStateException("status failure");
        context.children.get(1).onStatus = () -> { throw failure; };

        assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            if (stopping) context.stop();
            else context.tick();
        }));

        assertEquals(List.of("status:0:RUNNING", stopping ? "stop:0" : "tick:0", "status:1:RUNNING"), context.trace);
        context.assertStates(stopping ? Behavior.Status.STOPPED : Behavior.Status.RUNNING, stopping ? 6 : 7);
        assertEquals(2, context.memories.size());
    }

    @Test void finalStatusFailureLeavesGateRunningWithoutStopOrMemoryCleanup() {
        Context context = new Context(3, 7, true);
        RuntimeException failure = new IllegalStateException("final status failure");
        for (Child child : context.children) {
            child.onTick = () -> child.status = Behavior.Status.STOPPED;
        }
        context.children.get(2).onTick = () -> {
            context.children.get(2).status = Behavior.Status.STOPPED;
            context.children.get(1).onStatus = () -> { throw failure; };
        };

        assertSame(failure, assertThrows(IllegalStateException.class, context::tick));

        assertEquals(List.of("status:0:RUNNING", "tick:0", "status:1:RUNNING", "tick:1", "status:2:RUNNING",
            "tick:2", "status:0:STOPPED", "status:1:STOPPED"), context.trace);
        context.assertStates(Behavior.Status.RUNNING, 0);
        assertEquals(2, context.memories.size());
    }

    @Test void finalStreamScanDetectsReentrantShuffleEvenWhenPredicateMatches() {
        List<String> trace = new ArrayList<>();
        Child child = new Child(0, trace);
        GateBehavior<LivingEntity> gate = new GateBehavior<>(Map.of(), Set.of(), GateBehavior.OrderPolicy.SHUFFLED,
            GateBehavior.RunningPolicy.RUN_ONE, List.of(Pair.of(child, 1)));
        assertTrue(gate.tryStart(null, null, 0));
        trace.clear();
        child.onTick = () -> child.onStatus = () -> {
            child.onStatus = () -> {};
            trace.add("reenter");
            assertTrue(gate.tryStart(null, null, 1));
        };
        assertThrows(ConcurrentModificationException.class, () -> gate.tickOrStop(null, null, 1));
        assertEquals(List.of("status:0:RUNNING", "tick:0", "status:0:RUNNING", "reenter", "status:0:RUNNING"), trace);
        assertEquals(Behavior.Status.RUNNING, gate.getStatus());
        assertEquals(Behavior.Status.RUNNING, child.status);
    }
}
