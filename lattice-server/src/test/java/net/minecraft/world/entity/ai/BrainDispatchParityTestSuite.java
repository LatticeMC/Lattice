package net.minecraft.world.entity.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.ImmutableList;
import com.latticemc.lattice.util.collection.BehaviorControlArraySet;
import com.mojang.datafixers.util.Pair;
import io.papermc.paper.configuration.WorldConfiguration;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.schedule.Activity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 同一套测试可运行于派发优化前后的生产 jar，不依赖新增 Brain API。 */
class BrainDispatchParityTestSuite {
    private static final MethodHandle START = entry("startEachNonRunningBehavior");
    private static final MethodHandle TICK = entry("tickEachRunningBehavior");

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void oneShotRetainsFailureRunningShortCircuitAndFinalStop() {
        Context context = new Context();
        OneShot<LivingEntity> pass = context.shot("pass", () -> true);
        OneShot<LivingEntity> reject = context.shot("reject", () -> false);
        context.add(Activity.CORE, 0, pass, reject);

        context.start();
        assertEquals(List.of("trigger:pass", "trigger:reject"), context.trace);
        assertEquals(Behavior.Status.RUNNING, pass.getStatus());
        assertEquals(Behavior.Status.STOPPED, reject.getStatus());
        context.trace.clear();
        context.start();
        assertEquals(List.of("trigger:reject"), context.trace);
        context.tick();
        assertEquals(Behavior.Status.STOPPED, pass.getStatus());
        context.trace.clear();
        context.start();
        assertEquals(List.of("trigger:pass", "trigger:reject"), context.trace);
    }

    @Test
    void mixedControlsRetainVirtualOverridesCallbackOrderAndPostTickStatusRead() {
        Context context = new Context();
        OneShot<LivingEntity> shot = context.shot("shot", () -> true);
        Probe probe = new Probe("probe", context.trace);
        probe.stopOnTick = true;
        Timed timed = new Timed(context.trace);
        OneShot<LivingEntity> child = context.shot("gate-child", () -> true);
        GateBehavior<LivingEntity> gate = new GateBehavior<>(Map.of(), Set.of(),
            GateBehavior.OrderPolicy.ORDERED, GateBehavior.RunningPolicy.RUN_ONE, List.of(Pair.of(child, 1)));
        context.add(Activity.CORE, 0, shot, probe, timed, gate);

        context.start();
        assertEquals(List.of(
            "trigger:shot", "status:probe:STOPPED", "start:probe", "status:timed:STOPPED",
            "memory:timed", "condition:timed", "start:timed", "trigger:gate-child"
        ), context.trace);
        context.trace.clear();
        context.tick();
        assertEquals(List.of(
            "status:probe:RUNNING", "tick:probe", "status:probe:STOPPED",
            "status:timed:RUNNING", "tick:timed", "status:timed:RUNNING"
        ), context.trace);
        assertEquals(Behavior.Status.STOPPED, shot.getStatus());
        assertEquals(Behavior.Status.STOPPED, gate.getStatus());
        assertEquals(Behavior.Status.STOPPED, child.getStatus());
        assertEquals(Behavior.Status.RUNNING, timed.getStatus());
    }

    @Test
    void failedTriggerSideEffectsAreVisibleToTheNextLiveStatusRead() throws Exception {
        Context context = new Context();
        OneShot<LivingEntity> later = context.shot("later", () -> true);
        OneShot<LivingEntity> first = context.shot("first", () -> {
            assertTrue(later.tryStart(context.level, context.owner, 100L));
            return false;
        });
        context.add(Activity.CORE, 0, first, later);

        context.start();

        assertEquals(List.of("trigger:first", "trigger:later"), context.trace);
        assertEquals(Behavior.Status.STOPPED, first.getStatus());
        assertEquals(Behavior.Status.RUNNING, later.getStatus());
        // Directly starting a sibling did not increment the original dispatch counter.
        assertFalse(context.group().hasRunning());
    }

    @Test
    void startPassSeesSameGroupAppendWhenCapturedArrayHasCapacity() throws Exception {
        Context context = new Context();
        OneShot<LivingEntity> appended = context.shot("appended", () -> true);
        OneShot<LivingEntity> root = context.shot("root", () -> {
            context.add(Activity.CORE, 0, appended);
            return false;
        });
        OneShot<LivingEntity> reserved = context.shot("reserved", () -> false);
        context.add(Activity.CORE, 0, root, reserved);
        BehaviorControlArraySet<? super LivingEntity> group = context.group();
        assertTrue(group.remove(reserved));
        BehaviorControl<?>[] captured = group.raw();

        context.start();

        assertSame(captured, group.raw());
        assertEquals(List.of("trigger:root", "trigger:appended"), context.trace);
        assertEquals(Behavior.Status.RUNNING, appended.getStatus());
        context.tick();
        assertFalse(group.hasRunning());
    }

    @Test
    void startPassRetainsCapturedRawArrayFailureOnCallbackGrowth() throws Exception {
        Context context = new Context();
        OneShot<LivingEntity> appended = context.shot("appended", () -> true);
        OneShot<LivingEntity> root = context.shot("root", () -> {
            context.add(Activity.CORE, 0, appended);
            return true;
        });
        context.add(Activity.CORE, 0, root);
        BehaviorControlArraySet<? super LivingEntity> group = context.group();
        assertEquals(1, group.raw().length);

        assertThrows(ArrayIndexOutOfBoundsException.class, context::start);

        assertEquals(List.of("trigger:root"), context.trace);
        assertEquals(Behavior.Status.RUNNING, root.getStatus());
        assertEquals(Behavior.Status.STOPPED, appended.getStatus());
        assertTrue(group.hasRunning());
        context.tick();
        assertFalse(group.hasRunning());
    }

    @Test
    void startPassRetainsCapturedActiveGroupsWhenTriggerRegistersAnotherActivity() {
        Context context = new Context();
        OneShot<LivingEntity> later = context.shot("later", () -> true);
        OneShot<LivingEntity> root = context.shot("root", () -> {
            context.add(Activity.WORK, 0, later);
            context.brain.getActiveActivities().add(Activity.WORK);
            return true;
        });
        context.add(Activity.CORE, 0, root);

        context.start();
        assertEquals(List.of("trigger:root"), context.trace);
        assertEquals(Behavior.Status.STOPPED, later.getStatus());
        context.start();
        assertEquals(List.of("trigger:root", "trigger:later"), context.trace);
        assertEquals(Behavior.Status.RUNNING, later.getStatus());
    }

    @Test
    void recursiveStartRetainsOriginalCounterUpdatesAfterTriggerReturns() throws Exception {
        Context context = new Context();
        boolean[] reentered = {false};
        OneShot<LivingEntity> root = context.shot("root", () -> {
            if (!reentered[0]) {
                reentered[0] = true;
                context.start();
            }
            return true;
        });
        OneShot<LivingEntity> tail = context.shot("tail", () -> true);
        context.add(Activity.CORE, 0, root, tail);

        context.start();
        assertEquals(List.of("trigger:root", "trigger:root", "trigger:tail"), context.trace);
        context.tick();

        assertEquals(Behavior.Status.STOPPED, root.getStatus());
        assertEquals(Behavior.Status.STOPPED, tail.getStatus());
        // The outer successful tryStart still contributes its increment after inner dispatch.
        assertTrue(context.group().hasRunning());
        context.tick();
        assertTrue(context.group().hasRunning());
    }

    @Test
    void runningPassRereadsLiveActivityMaskButKeepsCapturedPriorityArray() {
        Context context = new Context();
        Probe root = new Probe("root", context.trace);
        OneShot<LivingEntity> late = context.shot("late", () -> true);
        OneShot<LivingEntity> newPriority = context.shot("new-priority", () -> true);
        context.add(Activity.CORE, 0, root);
        context.start();
        root.onTick = () -> {
            root.onTick = () -> {};
            context.add(Activity.WORK, 0, late);
            context.add(Activity.REST, -1, newPriority);
            context.brain.getActiveActivities().addAll(List.of(Activity.WORK, Activity.REST));
            context.start();
        };
        context.trace.clear();

        context.tick();

        assertEquals(List.of(
            "status:root:RUNNING", "tick:root", "trigger:new-priority",
            "status:root:RUNNING", "trigger:late", "status:root:RUNNING"
        ), context.trace);
        assertEquals(Behavior.Status.STOPPED, late.getStatus());
        assertEquals(Behavior.Status.RUNNING, newPriority.getStatus());
    }

    @Test
    void reentrantStopAllRetainsPostCallbackReadAndNegativeRunningCount() throws Exception {
        Context context = new Context();
        Probe root = new Probe("root", context.trace);
        OneShot<LivingEntity> tail = context.shot("tail", () -> true);
        context.add(Activity.CORE, 0, root, tail);
        context.start();
        root.onTick = () -> context.brain.stopAll(context.level, context.owner);
        context.trace.clear();

        context.tick();

        assertEquals(List.of(
            "status:root:RUNNING", "tick:root", "status:root:RUNNING",
            "stop:root", "status:root:STOPPED"
        ), context.trace);
        assertEquals(Behavior.Status.STOPPED, tail.getStatus());
        assertTrue(context.group().hasRunning());
        context.trace.clear();
        context.tick();
        assertEquals(List.of("status:root:STOPPED"), context.trace);
    }

    @Test
    void triggerExceptionStopsDispatchAtTheOriginalSiteAndPreservesEarlierState() throws Exception {
        Context context = new Context();
        RuntimeException failure = new IllegalStateException("trigger failure");
        OneShot<LivingEntity> first = context.shot("first", () -> true);
        OneShot<LivingEntity> throwing = context.shot("throwing", () -> {
            throw failure;
        });
        OneShot<LivingEntity> later = context.shot("later", () -> true);
        context.add(Activity.CORE, 0, first, throwing, later);

        assertSame(failure, assertThrows(IllegalStateException.class, context::start));

        assertEquals(List.of("trigger:first", "trigger:throwing"), context.trace);
        assertEquals(Behavior.Status.RUNNING, first.getStatus());
        assertEquals(Behavior.Status.STOPPED, throwing.getStatus());
        assertEquals(Behavior.Status.STOPPED, later.getStatus());
        assertTrue(context.group().hasRunning());
        context.tick();
        assertFalse(context.group().hasRunning());
    }

    private static MethodHandle entry(String name) {
        try {
            return MethodHandles.privateLookupIn(Brain.class, MethodHandles.lookup())
                .findVirtual(Brain.class, name, MethodType.methodType(void.class, ServerLevel.class, LivingEntity.class));
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static final class Context {
        final List<String> trace = new ArrayList<>();
        final ServerLevel level = mock(ServerLevel.class);
        final LivingEntity owner = mock(LivingEntity.class);
        final Brain<LivingEntity> brain = new Brain<>(List.of(), List.of(), ImmutableList.of(), () -> null);

        Context() {
            when(this.level.getGameTime()).thenReturn(100L);
            when(this.level.getRandom()).thenReturn(RandomSource.create(0L));
            WorldConfiguration configuration = mock(WorldConfiguration.class);
            WorldConfiguration.TickRates rates = mock(WorldConfiguration.TickRates.class);
            rates.behavior = HashBasedTable.create();
            configuration.tickRates = rates;
            when(this.level.paperConfig()).thenReturn(configuration);
            doReturn(this.brain).when(this.owner).getBrain();
            doReturn(this.level).when(this.owner).level();
            doReturn(EntityType.VILLAGER).when(this.owner).getType();
            this.brain.getActiveActivities().add(Activity.CORE);
        }

        OneShot<LivingEntity> shot(String name, BooleanSupplier trigger) {
            return new OneShot<>() {
                @Override
                public boolean trigger(ServerLevel world, LivingEntity entity, long time) {
                    assertSame(Context.this.level, world);
                    assertSame(Context.this.owner, entity);
                    assertEquals(100L, time);
                    Context.this.trace.add("trigger:" + name);
                    return trigger.getAsBoolean();
                }
            };
        }

        @SafeVarargs
        final void add(Activity activity, int priority, BehaviorControl<? super LivingEntity>... controls) {
            ImmutableList.Builder<Pair<Integer, ? extends BehaviorControl<? super LivingEntity>>> tasks = ImmutableList.builder();
            for (BehaviorControl<? super LivingEntity> control : controls) {
                tasks.add(Pair.of(priority, control));
            }
            this.brain.addActivity(activity, tasks.build());
        }

        @SuppressWarnings("unchecked")
        BehaviorControlArraySet<? super LivingEntity> group() throws ReflectiveOperationException {
            Method method = Brain.class.getDeclaredMethod("activeBehaviorGroups");
            method.setAccessible(true);
            return ((BehaviorControlArraySet<? super LivingEntity>[]) method.invoke(this.brain))[0];
        }

        void start() {
            this.invoke(START);
        }

        void tick() {
            this.invoke(TICK);
        }

        private void invoke(MethodHandle handle) {
            try {
                handle.invokeExact(this.brain, this.level, this.owner);
            } catch (RuntimeException | Error exception) {
                throw exception;
            } catch (Throwable exception) {
                throw new AssertionError("Unexpected checked exception from Brain dispatch", exception);
            }
        }
    }

    private static final class Probe implements BehaviorControl<LivingEntity> {
        final String name;
        final List<String> trace;
        Behavior.Status status = Behavior.Status.STOPPED;
        boolean stopOnTick;
        Runnable onTick = () -> {};

        Probe(String name, List<String> trace) {
            this.name = name;
            this.trace = trace;
        }

        @Override
        public Behavior.Status getStatus() {
            this.trace.add("status:" + this.name + ":" + this.status);
            return this.status;
        }

        @Override
        public boolean tryStart(ServerLevel level, LivingEntity owner, long time) {
            this.trace.add("start:" + this.name);
            this.status = Behavior.Status.RUNNING;
            return true;
        }

        @Override
        public void tickOrStop(ServerLevel level, LivingEntity owner, long time) {
            this.trace.add("tick:" + this.name);
            this.onTick.run();
            if (this.stopOnTick) {
                this.status = Behavior.Status.STOPPED;
            }
        }

        @Override
        public void doStop(ServerLevel level, LivingEntity owner, long time) {
            this.trace.add("stop:" + this.name);
            this.status = Behavior.Status.STOPPED;
        }

        @Override
        public String debugString() {
            return this.name;
        }
    }

    private static final class Timed extends Behavior<LivingEntity> {
        final List<String> trace;

        Timed(List<String> trace) {
            super(Map.of(), 2);
            this.trace = trace;
        }

        @Override
        public Behavior.Status getStatus() {
            Behavior.Status status = super.getStatus();
            this.trace.add("status:timed:" + status);
            return status;
        }

        @Override
        protected boolean hasRequiredMemories(LivingEntity owner) {
            this.trace.add("memory:timed");
            return super.hasRequiredMemories(owner);
        }

        @Override
        protected boolean checkExtraStartConditions(ServerLevel level, LivingEntity owner) {
            this.trace.add("condition:timed");
            return true;
        }

        @Override
        protected void start(ServerLevel level, LivingEntity owner, long time) {
            this.trace.add("start:timed");
        }

        @Override
        protected boolean canStillUse(ServerLevel level, LivingEntity owner, long time) {
            return true;
        }

        @Override
        protected void tick(ServerLevel level, LivingEntity owner, long time) {
            this.trace.add("tick:timed");
        }
    }
}
