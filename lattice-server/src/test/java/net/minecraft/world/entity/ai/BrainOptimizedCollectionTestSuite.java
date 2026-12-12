package net.minecraft.world.entity.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.Table;
import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import com.latticemc.lattice.nativelib.NativeBrainEligibility;
import com.latticemc.lattice.util.collection.BehaviorControlArraySet;
import io.papermc.paper.configuration.WorldConfiguration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.schedule.Activity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BrainOptimizedCollectionTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void runningGroupHookFollowsZeroCrossingsIncludingNegativeCounts() {
        List<Boolean> transitions = new ArrayList<>();
        BehaviorControlArraySet<LivingEntity> group = hookedGroup(transitions);
        group.incrementRunning();
        group.incrementRunning();
        group.decrementRunning();
        assertEquals(List.of(true), transitions);
        group.decrementRunning();
        group.decrementRunning();
        assertTrue(group.hasRunning());
        group.incrementRunning();
        assertFalse(group.hasRunning());
        assertEquals(List.of(true, false, true, false), transitions);
    }

    @Test
    void runningGroupHookTracksObjectRemovalIteratorRemovalAndClear() {
        List<Boolean> transitions = new ArrayList<>();
        BehaviorControlArraySet<LivingEntity> group = hookedGroup(transitions);
        RecordingBehavior first = runningProbe("first", new ArrayList<>());
        RecordingBehavior second = runningProbe("second", new ArrayList<>());
        first.status = Behavior.Status.RUNNING;
        second.status = Behavior.Status.RUNNING;
        group.add(first);
        group.add(second);
        group.incrementRunning();
        group.incrementRunning();
        assertTrue(group.remove(first));
        assertTrue(group.hasRunning());
        assertEquals(1, group.size());
        assertEquals(List.of(true), transitions);
        var iterator = group.iterator();
        assertEquals(second, iterator.next());
        iterator.remove();
        assertFalse(group.hasRunning());
        assertEquals(List.of(true, false), transitions);
        group.decrementRunning();
        group.clear();
        group.clear();
        assertEquals(List.of(true, false, true, false), transitions);
        assertTrue(group.isEmpty());
    }

    @Test
    void runningGroupHookPreservesStoppedRemovalAndClearsPopulatedGroup() {
        List<Boolean> transitions = new ArrayList<>();
        BehaviorControlArraySet<LivingEntity> group = hookedGroup(transitions);
        RecordingBehavior stoppedFirst = new RecordingBehavior("stopped first");
        RecordingBehavior running = new RecordingBehavior("running");
        RecordingBehavior stoppedLast = new RecordingBehavior("stopped last");
        running.status = Behavior.Status.RUNNING;
        group.add(stoppedFirst);
        group.add(running);
        group.add(stoppedLast);
        group.incrementRunning();

        assertTrue(group.remove(stoppedFirst));
        assertTrue(group.hasRunning());
        assertEquals(List.of(true), transitions);
        var iterator = group.iterator();
        assertEquals(running, iterator.next());
        assertEquals(stoppedLast, iterator.next());
        iterator.remove();
        assertThrows(IllegalStateException.class, iterator::remove);
        assertTrue(group.hasRunning());
        assertEquals(1, group.size());
        assertEquals(List.of(true), transitions);

        assertTrue(group.remove(running));
        assertFalse(group.hasRunning());
        assertEquals(List.of(true, false), transitions);
        group.add(running);
        group.incrementRunning();
        group.clear();
        group.clear();
        assertFalse(group.hasRunning());
        assertTrue(group.isEmpty());
        assertEquals(List.of(true, false, true, false), transitions);
    }

    private static BehaviorControlArraySet<LivingEntity> hookedGroup(List<Boolean> transitions) {
        return new BehaviorControlArraySet<>() {
            @Override
            protected void onRunningStateChanged(boolean running) {
                transitions.add(running);
            }
        };
    }

    @Test
    void preservesStartOrderAndInvalidatesActiveGroupCache() {
        ServerLevel level = mock(ServerLevel.class);
        when(level.getGameTime()).thenReturn(100L);
        LivingEntity entity = mock(LivingEntity.class);
        Brain<LivingEntity> brain = new Brain<>(List.of(), List.of(), ImmutableList.of(), () -> null);
        RecordingBehavior first = new RecordingBehavior("first");
        RecordingBehavior second = new RecordingBehavior("second");
        first.allowStart = true;
        second.allowStart = true;

        brain.setCoreActivities(Set.of(Activity.CORE));
        brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, first)));
        brain.useDefaultActivity();
        brain.tick(level, entity);
        assertEquals(List.of("start:first", "tick:first"), first.events);

        brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, second)));
        brain.clearMemories();
        brain.tick(level, entity);
        assertEquals(List.of("start:second", "tick:second"), second.events);
        assertEquals(2, first.tickCount);
        assertEquals(List.of(first, second), brain.getRunningBehaviors());

        first.stopOnTick = true;
        brain.tick(level, entity);
        assertEquals(1, first.stopCount);
        assertEquals(List.of(second), brain.getRunningBehaviors());
    }

    @Test
    void startsMatchingActivityGroupsInPriorityAndRegistryOrder() {
        ServerLevel level = mock(ServerLevel.class);
        LivingEntity entity = mock(LivingEntity.class);
        Brain<LivingEntity> brain = new Brain<>(List.of(), List.of(), ImmutableList.of(), () -> null);
        List<String> attempts = new ArrayList<>();

        brain.addActivity(Activity.WORK, ImmutableList.of(
            Pair.of(2, recordStartAttempt(attempts, "late work")),
            Pair.of(1, recordStartAttempt(attempts, "first work")),
            Pair.of(1, recordStartAttempt(attempts, "second work"))
        ));
        brain.addActivity(Activity.IDLE, ImmutableList.of(Pair.of(1, recordStartAttempt(attempts, "idle"))));
        brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, recordStartAttempt(attempts, "core"))));
        brain.addActivity(Activity.PLAY, ImmutableList.of(Pair.of(0, recordStartAttempt(attempts, "inactive"))));
        Set<Activity> active = brain.getActiveActivities();
        active.add(Activity.WORK);
        active.add(Activity.CORE);
        active.add(Activity.IDLE);

        brain.tick(level, entity);
        assertEquals(List.of("core", "idle", "first work", "second work", "late work"), attempts);

        attempts.clear();
        active.remove(Activity.IDLE);
        active.add(Activity.REST);
        brain.tick(level, entity);
        assertEquals(List.of("core", "first work", "second work", "late work"), attempts);
    }

    @Test
    void ticksInactiveGroupsInPriorityAndRegistrationOrderAndKeepsStatusReads() {
        LiveContext context = liveContext();
        List<String> calls = new ArrayList<>();
        RecordingBehavior work = runningProbe("work", calls);
        RecordingBehavior core = runningProbe("core", calls);
        RecordingBehavior later = runningProbe("later", calls);
        context.brain.addActivity(Activity.WORK, ImmutableList.of(Pair.of(0, work)));
        context.brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, core), Pair.of(1, later)));
        Set<Activity> active = context.brain.getActiveActivities();
        active.addAll(List.of(Activity.CORE, Activity.WORK));
        context.brain.tick(context.level, context.entity);
        assertEquals(List.of("work", "core", "later"), calls);

        calls.clear();
        active.clear();
        work.stopOnTick = true;
        work.onStatus = () -> calls.add("status:work:" + work.status);
        core.onStatus = () -> calls.add("status:core:" + core.status);
        later.onStatus = () -> calls.add("status:later:" + later.status);
        context.brain.tick(context.level, context.entity);
        assertEquals(
            List.of("status:work:RUNNING", "work", "status:work:STOPPED",
                "status:core:RUNNING", "core", "status:core:RUNNING",
                "status:later:RUNNING", "later", "status:later:RUNNING"),
            calls
        );

        calls.clear();
        context.brain.tick(context.level, context.entity);
        assertEquals(
            List.of("status:core:RUNNING", "core", "status:core:RUNNING",
                "status:later:RUNNING", "later", "status:later:RUNNING"),
            calls
        );
    }

    @Test
    void runningPassSeesNewActivityInCapturedPriorityAfterReentry() {
        LiveContext context = liveContext();
        List<String> calls = new ArrayList<>();
        RecordingBehavior root = runningProbe("root", calls);
        RecordingBehavior samePriority = runningProbe("same priority", calls);
        RecordingBehavior newPriority = runningProbe("new priority", calls);
        context.brain.addActivity(Activity.WORK, ImmutableList.of(Pair.of(0, root)));
        Set<Activity> active = context.brain.getActiveActivities();
        active.add(Activity.WORK);
        root.onStatus = () -> {
            if (root.status == Behavior.Status.RUNNING) {
                root.onStatus = () -> {};
                context.brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, samePriority)));
                context.brain.addActivity(Activity.REST, ImmutableList.of(Pair.of(-1, newPriority)));
                active.addAll(List.of(Activity.CORE, Activity.REST));
                context.brain.tick(context.level, context.entity);
            }
        };

        context.brain.tick(context.level, context.entity);
        assertEquals(List.of("new priority", "root", "same priority", "root", "same priority"), calls);
    }

    @Test
    void runningPassKeepsDetachedPrioritiesWhenCallbackReplacesThem() {
        LiveContext context = liveContext();
        List<String> calls = new ArrayList<>();
        RecordingBehavior root = runningProbe("root", calls);
        RecordingBehavior tail = runningProbe("detached tail", calls);
        RecordingBehavior replacement = runningProbe("replacement", calls);
        context.brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, root), Pair.of(1, tail)));
        context.brain.getActiveActivities().add(Activity.CORE);
        root.onTick = () -> {
            calls.add("root");
            context.brain.removeAllBehaviors();
            context.brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(1, replacement)));
            context.brain.tick(context.level, context.entity);
        };

        context.brain.tick(context.level, context.entity);
        assertEquals(List.of("root", "replacement", "detached tail"), calls);
        calls.clear();
        context.brain.tick(context.level, context.entity);
        assertEquals(List.of("replacement"), calls);
    }

    @Test
    void reentrantStopAllPreservesNonzeroCounterSemantics() {
        LiveContext context = liveContext();
        doReturn(context.level).when(context.entity).level();
        List<String> calls = new ArrayList<>();
        RecordingBehavior root = runningProbe("root", calls);
        context.brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, root)));
        Set<Activity> active = context.brain.getActiveActivities();
        active.add(Activity.CORE);
        root.onTick = () -> context.brain.stopAll(context.level, context.entity);

        context.brain.tick(context.level, context.entity);
        assertEquals(1, root.stopCount);
        active.clear();
        root.onStatus = () -> calls.add("status:root:" + root.status);
        context.brain.tick(context.level, context.entity);
        assertEquals(List.of("status:root:STOPPED"), calls);

        calls.clear();
        active.add(Activity.CORE);
        context.brain.tick(context.level, context.entity);
        // The old counter went from -1 to 0 when the behavior started again.
        assertEquals(List.of("status:root:STOPPED"), calls);
        assertEquals(Behavior.Status.RUNNING, root.status);
        assertEquals(1, root.tickCount);
    }

    private static RecordingBehavior runningProbe(String name, List<String> calls) {
        RecordingBehavior behavior = new RecordingBehavior(name);
        behavior.allowStart = true;
        behavior.onTick = () -> calls.add(name);
        return behavior;
    }

    private static BehaviorControl<LivingEntity> recordStartAttempt(List<String> attempts, String name) {
        return new OneShot<>() {
            @Override
            public boolean trigger(ServerLevel level, LivingEntity entity, long gameTime) {
                attempts.add(name);
                return false;
            }
        };
    }

    @Test
    void rebuildsEligibilityPlanBeforeUsingBehaviorsFromANewActivity() {
        LiveContext context = liveContext();
        List<LiveBehavior> idleBehaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        List<LiveBehavior> workBehaviors = liveBehaviors(256, MemoryStatus.VALUE_PRESENT);
        assertNativeCandidate(idleBehaviors.size());

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(idleBehaviors));
        context.brain.addActivity(Activity.WORK, 0, ImmutableList.copyOf(workBehaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        context.brain.setActiveActivityToFirstValid(List.of(Activity.WORK));
        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(workBehaviors));
        assertEquals(0, extraConditionCount(workBehaviors));
    }

    @Test
    void fallsBackToCurrentMemoryAfterAnEarlierBehaviorStarts() {
        LiveContext context = liveContext();
        List<LiveBehavior> behaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        LiveBehavior first = behaviors.getFirst();
        LiveBehavior second = new LiveBehavior("second", MemoryStatus.VALUE_PRESENT);
        behaviors.set(1, second);
        first.onStart = () -> context.brain.setMemory(MemoryModuleType.ATTACK_TARGET, context.entity);
        assertNativeCandidate(behaviors.size());

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(behaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(1, first.starts);
        assertEquals(1, second.starts);
        assertEquals(0, startCount(behaviors.subList(2, behaviors.size())));
    }

    @Test
    void keepsBelowThresholdBehaviorStartsOnTheirOriginalPath() {
        LiveContext context = liveContext();
        List<LiveBehavior> behaviors = liveBehaviors(255, MemoryStatus.VALUE_PRESENT);
        assertFalse(isNativeCandidate(behaviors.size()));
        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(behaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(behaviors));
        assertEquals(0, extraConditionCount(behaviors));
    }

    @Test
    void skipsConsecutiveNativeNegativeBehaviorsWithoutTryingToStartThem() {
        LiveContext context = liveContext();
        context.brain.setMemory(MemoryModuleType.ATTACK_TARGET, context.entity);
        List<LiveBehavior> behaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        assertNativeCandidate(behaviors.size());

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(behaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(behaviors));
        assertEquals(0, extraConditionCount(behaviors));
    }

    @Test
    void refreshesRegisteredMemoryBitsAfterDirectMemoryMapMutation() {
        LiveContext context = liveContext();
        List<LiveBehavior> behaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        behaviors.forEach(behavior -> behavior.extraConditionsMet = false);
        assertNativeCandidate(behaviors.size());

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(behaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(behaviors));
        assertEquals(256, extraConditionCount(behaviors));

        context.brain.getMemories().remove(MemoryModuleType.ATTACK_TARGET);
        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(behaviors));
        assertEquals(256, extraConditionCount(behaviors));
    }

    @Test
    void discardsNativeEligibilityWhenStatusCallbackExposesMemoryMap() {
        LiveContext context = liveContext();
        List<LiveBehavior> behaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        behaviors.set(0, new LiveBehavior("remove-memory", MemoryStatus.VALUE_ABSENT) {
            @Override
            public Behavior.Status getStatus() {
                context.brain.getMemories().remove(MemoryModuleType.ATTACK_TARGET);
                return super.getStatus();
            }
        });
        assertNativeCandidate(behaviors.size());
        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(behaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();

        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(behaviors));
        assertEquals(0, extraConditionCount(behaviors));
        assertTrue(context.brain.getRunningBehaviors().isEmpty());
    }

    @Test
    void fallsBackToJavaAfterNativeEligibleBehaviorFailsExtraConditions() {
        LiveContext context = liveContext();
        List<LiveBehavior> behaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        LiveBehavior first = behaviors.getFirst();
        LiveBehavior second = behaviors.get(1);
        first.extraConditionsMet = false;
        assertNativeCandidate(behaviors.size());

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(behaviors));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(0, first.starts);
        assertEquals(1, first.extraConditionChecks);
        assertEquals(1, second.starts);
        assertEquals(1, second.extraConditionChecks);
    }

    @Test
    void freezesBehaviorEntryConditionAtConstruction() {
        LiveContext context = liveContext();
        Map<MemoryModuleType<?>, MemoryStatus> entryCondition = new HashMap<>();
        entryCondition.put(MemoryModuleType.ATTACK_TARGET, MemoryStatus.VALUE_ABSENT);
        Behavior<LivingEntity> behavior = new Behavior<>(entryCondition) {};

        entryCondition.put(MemoryModuleType.ATTACK_TARGET, MemoryStatus.VALUE_PRESENT);

        assertEquals(Map.of(MemoryModuleType.ATTACK_TARGET, MemoryStatus.VALUE_ABSENT), behavior.latticeEntryCondition());
        assertThrows(UnsupportedOperationException.class,
                () -> behavior.latticeEntryCondition().put(MemoryModuleType.ATTACK_TARGET, MemoryStatus.VALUE_PRESENT));
        assertTrue(behavior.tryStart(context.level, context.entity, 100L));
    }

    @Test
    void cachesMemoryConditionsPerBrainVersionAndIdentity() {
        CountingBrain brain = new CountingBrain();
        LivingEntity entity = entityFor(brain);
        BaseBehavior behavior = new BaseBehavior(MemoryStatus.VALUE_ABSENT);

        assertTrue(behavior.checkMemoryConditions(entity));
        assertTrue(behavior.checkMemoryConditions(entity));
        assertEquals(1, brain.memoryChecks);

        brain.setMemory(MemoryModuleType.ATTACK_TARGET, entity);
        assertFalse(behavior.checkMemoryConditions(entity));
        assertEquals(2, brain.memoryChecks);

        CountingBrain otherBrain = new CountingBrain();
        LivingEntity otherEntity = entityFor(otherBrain);
        assertTrue(behavior.checkMemoryConditions(otherEntity));
        assertEquals(2, brain.memoryChecks);
        assertEquals(1, otherBrain.memoryChecks);
    }

    @Test
    void bypassesMemoryConditionCacheAfterDebugMapEscapes() {
        CountingBrain brain = new CountingBrain();
        LivingEntity entity = entityFor(brain);
        BaseBehavior behavior = new BaseBehavior(MemoryStatus.VALUE_ABSENT);

        assertTrue(behavior.checkMemoryConditions(entity));
        assertEquals(1, brain.memoryChecks);
        brain.getMemories().put(MemoryModuleType.ATTACK_TARGET, java.util.Optional.of(net.minecraft.world.entity.ai.memory.ExpirableValue.of(entity)));
        assertFalse(behavior.checkMemoryConditions(entity));
        assertEquals(2, brain.memoryChecks);
    }

    @Test
    void doesNotCacheResultWhenMemoryChangesDuringConditionCheck() {
        CountingBrain brain = new CountingBrain();
        LivingEntity entity = entityFor(brain);
        brain.mutateAfterFirstCheck = true;
        brain.mutationValue = entity;
        BaseBehavior behavior = new BaseBehavior(MemoryStatus.VALUE_ABSENT);

        assertTrue(behavior.checkMemoryConditions(entity));
        assertFalse(behavior.checkMemoryConditions(entity));
        assertEquals(2, brain.memoryChecks);
    }

    @Test
    void nativeEligibilityPreservesCustomMemoryConditionOverrides() {
        LiveContext context = liveContext();
        List<BehaviorControl<? super LivingEntity>> controls = new ArrayList<>(baseBehaviors(256, MemoryStatus.VALUE_PRESENT));
        OverriddenMemoryBehavior custom = new OverriddenMemoryBehavior();
        controls.add(custom);

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(controls));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(1, custom.memoryChecks);
        assertEquals(0, custom.starts);
    }

    @Test
    void keepsOneShotOutsideTheNativeEligibilityBatch() {
        LiveContext context = liveContext();
        context.brain.setMemory(MemoryModuleType.ATTACK_TARGET, context.entity);
        List<LiveBehavior> behaviors = liveBehaviors(256, MemoryStatus.VALUE_ABSENT);
        AtomicInteger oneShotCalls = new AtomicInteger();
        OneShot<LivingEntity> oneShot = new OneShot<>() {
            @Override
            public boolean trigger(ServerLevel level, LivingEntity entity, long gameTime) {
                oneShotCalls.incrementAndGet();
                return true;
            }
        };
        List<BehaviorControl<? super LivingEntity>> controls = new ArrayList<>(behaviors);
        controls.add(oneShot);
        assertNativeCandidate(behaviors.size());

        context.brain.addActivity(Activity.IDLE, 0, ImmutableList.copyOf(controls));
        context.brain.setDefaultActivity(Activity.IDLE);
        context.brain.useDefaultActivity();
        context.brain.tick(context.level, context.entity);

        assertEquals(0, startCount(behaviors));
        assertEquals(1, oneShotCalls.get());
    }

    private static void assertNativeCandidate(int behaviorCount) {
        assertTrue(isNativeCandidate(behaviorCount));
    }

    private static boolean isNativeCandidate(int behaviorCount) {
        int memoryWords = (BuiltInRegistries.MEMORY_MODULE_TYPE.size() + 63) >>> 6;
        return NativeBrainEligibility.shouldUseNative(behaviorCount, behaviorCount, memoryWords);
    }

    private static LiveContext liveContext() {
        ServerLevel level = mock(ServerLevel.class);
        when(level.getGameTime()).thenReturn(100L);
        when(level.getRandom()).thenReturn(RandomSource.create());
        WorldConfiguration configuration = mock(WorldConfiguration.class);
        WorldConfiguration.TickRates tickRates = mock(WorldConfiguration.TickRates.class);
        tickRates.behavior = mock(Table.class);
        configuration.tickRates = tickRates;
        when(level.paperConfig()).thenReturn(configuration);

        Brain<LivingEntity> brain = new Brain<>(List.of(MemoryModuleType.ATTACK_TARGET), List.of(), ImmutableList.of(), () -> null);
        LivingEntity entity = mock(LivingEntity.class);
        doReturn(brain).when(entity).getBrain();
        return new LiveContext(level, entity, brain);
    }

    private static List<LiveBehavior> liveBehaviors(int count, MemoryStatus status) {
        List<LiveBehavior> behaviors = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            behaviors.add(new LiveBehavior("live-" + index, status));
        }
        return behaviors;
    }

    private static List<BaseBehavior> baseBehaviors(int count, MemoryStatus status) {
        List<BaseBehavior> behaviors = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            behaviors.add(new BaseBehavior(status));
        }
        return behaviors;
    }

    private static int startCount(List<LiveBehavior> behaviors) {
        return behaviors.stream().mapToInt(behavior -> behavior.starts).sum();
    }

    private static int extraConditionCount(List<LiveBehavior> behaviors) {
        return behaviors.stream().mapToInt(behavior -> behavior.extraConditionChecks).sum();
    }

    private record LiveContext(ServerLevel level, LivingEntity entity, Brain<LivingEntity> brain) {
    }

    private static class LiveBehavior extends Behavior<LivingEntity> {
        private final String name;
        private int starts;
        private int extraConditionChecks;
        private boolean extraConditionsMet = true;
        private Runnable onStart = () -> {};

        private LiveBehavior(String name, MemoryStatus status) {
            super(Map.of(MemoryModuleType.ATTACK_TARGET, status));
            this.name = name;
        }

        @Override
        protected boolean checkExtraStartConditions(ServerLevel level, LivingEntity entity) {
            this.extraConditionChecks++;
            return this.extraConditionsMet;
        }

        private boolean checkMemoryConditions(LivingEntity entity) {
            return this.hasRequiredMemories(entity);
        }

        @Override
        protected void start(ServerLevel level, LivingEntity entity, long gameTime) {
            this.starts++;
            this.onStart.run();
        }

        @Override
        public String debugString() {
            return this.name;
        }
    }

    private static final class BaseBehavior extends Behavior<LivingEntity> {
        private BaseBehavior(MemoryStatus status) {
            super(Map.of(MemoryModuleType.ATTACK_TARGET, status));
        }

        private boolean checkMemoryConditions(LivingEntity entity) {
            return this.hasRequiredMemories(entity);
        }
    }

    private static final class OverriddenMemoryBehavior extends Behavior<LivingEntity> {
        private int memoryChecks;
        private int starts;

        private OverriddenMemoryBehavior() {
            super(Map.of(MemoryModuleType.ATTACK_TARGET, MemoryStatus.VALUE_ABSENT));
        }

        @Override
        protected boolean hasRequiredMemories(LivingEntity entity) {
            this.memoryChecks++;
            return false;
        }

        @Override
        protected void start(ServerLevel level, LivingEntity entity, long gameTime) {
            this.starts++;
        }
    }

    private static final class CountingBrain extends Brain<LivingEntity> {
        private int memoryChecks;
        private boolean mutateAfterFirstCheck;
        private LivingEntity mutationValue;

        private CountingBrain() {
            super(List.of(MemoryModuleType.ATTACK_TARGET), List.of(), ImmutableList.of(), () -> null);
        }

        @Override
        public boolean checkMemory(MemoryModuleType<?> memoryType, MemoryStatus memoryStatus) {
            this.memoryChecks++;
            boolean result = super.checkMemory(memoryType, memoryStatus);
            if (this.mutateAfterFirstCheck) {
                this.mutateAfterFirstCheck = false;
                this.setMemory(MemoryModuleType.ATTACK_TARGET, this.mutationValue);
            }
            return result;
        }
    }

    private static LivingEntity entityFor(Brain<LivingEntity> brain) {
        LivingEntity entity = mock(LivingEntity.class);
        doReturn(brain).when(entity).getBrain();
        return entity;
    }

    private static final class RecordingBehavior implements BehaviorControl<LivingEntity> {
        private final List<String> events = new java.util.ArrayList<>();
        private final String name;
        private Behavior.Status status = Behavior.Status.STOPPED;
        private boolean allowStart;
        private Runnable onStatus = () -> {};
        private Runnable onTick = () -> {};
        private boolean stopOnTick;
        private int tickCount;
        private int stopCount;

        private RecordingBehavior(String name) {
            this.name = name;
        }

        @Override
        public Behavior.Status getStatus() {
            this.onStatus.run();
            return this.status;
        }

        @Override
        public boolean tryStart(ServerLevel level, LivingEntity entity, long gameTime) {
            if (!this.allowStart || this.status != Behavior.Status.STOPPED) {
                return false;
            }
            this.status = Behavior.Status.RUNNING;
            this.events.add("start:" + this.name);
            return true;
        }

        @Override
        public void tickOrStop(ServerLevel level, LivingEntity entity, long gameTime) {
            this.tickCount++;
            this.events.add("tick:" + this.name);
            this.onTick.run();
            if (this.stopOnTick) {
                this.status = Behavior.Status.STOPPED;
                this.stopCount++;
            }
        }

        @Override
        public void doStop(ServerLevel level, LivingEntity entity, long gameTime) {
            this.status = Behavior.Status.STOPPED;
            this.stopCount++;
        }

        @Override
        public String debugString() {
            return this.name;
        }
    }
}
