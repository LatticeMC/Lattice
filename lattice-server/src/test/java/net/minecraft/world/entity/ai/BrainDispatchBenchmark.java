package net.minecraft.world.entity.ai;

import com.google.common.collect.ImmutableList;
import com.latticemc.lattice.util.collection.BehaviorControlArraySet;
import com.mojang.datafixers.util.Pair;
import com.sun.management.ThreadMXBean;
import io.papermc.paper.configuration.WorldConfiguration;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.schedule.Activity;
import sun.misc.Unsafe;

/**
 * 在父任务冻结的 before/after runtime jar 上运行真实 Brain start/tick 派发。
 *
 * <p>2000 个独立 Brain/owner；优先级、组宽和顶层控制器类别来自成年 fisherman
 * 的 WORK、CORE 包，注册顺序为 WORK、CORE，活动固定为 CORE+WORK。OneShot 和
 * Behavior 使用真实基类生命周期，Gate 使用真实 ORDERED RUN_ONE/TRY_ALL，
 * 内含一个 OneShot 和一个 Behavior。Gate 子结构、周期、持续时间和相位为合成输入，
 * 不是实服 census；原 goal 的世界操作、传感器、记忆过期、活动切换和重入均不计时。
 *
 * <p>SPARSE/MIXED/DENSE 的 OneShot 周期为 8/3/1 tick，Behavior 周期为
 * 80/48/32 tick，持续时间为 12/20/24 加 0..7 tick。空 entryCondition
 * 保持 native eligibility 关闭，不绕过 Java 生产入口。共享的测试世界只提供时钟、
 * 固定种子随机源和真实默认行为 tick-rate 表，不构造或启动服务器。
 *
 * <p>参数：label expected-server-jar 5 9 ticks-per-sample。父任务以同一 ticks
 * 执行 ABBA；每个样本必须有至少 100ms 线程 CPU，墙钟不超过 5s，否则失败。
 * 计时外以纯虚调用参考派发核对每 tick 的事件摘要与每个控制器状态。该结果仅评估
 * 这一派发入口，不能代替整服 CPU B/A 门禁。
 */
public final class BrainDispatchBenchmark {
    private static final int BRAINS = 2_000;
    private static final int PARITY_TICKS = 96;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final MethodHandle START = entry("startEachNonRunningBehavior");
    private static final MethodHandle TICK = entry("tickEachRunningBehavior");
    private static volatile long sink;

    private BrainDispatchBenchmark() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length != 5 || Runtime.version().feature() != 25) {
            throw new IllegalArgumentException("Java 25: label expected-server-jar 5 9 ticks-per-sample");
        }
        int warmup = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        int ticks = Integer.parseInt(args[4]);
        if (warmup != 5 || samples != 9 || ticks < 1) {
            throw new IllegalArgumentException("Require 5 warmup, 9 samples and positive fixed ticks-per-sample");
        }
        Path expected = Path.of(args[1]).toRealPath();
        for (Class<?> type : List.of(Brain.class, BehaviorControlArraySet.class, OneShot.class,
                Behavior.class, GateBehavior.class, VillagerGoalPackages.class)) {
            requireOrigin(type, expected);
        }
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Current-thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Unsafe allocator = allocator();
        Holder<VillagerProfession> profession = BuiltInRegistries.VILLAGER_PROFESSION
            .getOrThrow(VillagerProfession.FISHERMAN);
        List<Package> topology = List.of(
            new Package(Activity.WORK, VillagerGoalPackages.getWorkPackage(profession, 0.5F, false)),
            new Package(Activity.CORE, VillagerGoalPackages.getCorePackage(profession, 0.5F))
        );
        print("BRAIN_DISPATCH_ORIGIN label=%s jar=%s warmup=5 samples=9 ticks=%d", args[0], expected, ticks);
        for (Occupancy occupancy : Occupancy.values()) {
            verify(allocator, topology, occupancy);
            measure(args[0], new Population(allocator, topology, occupancy, null), bean, warmup, samples, ticks);
        }
    }

    private static MethodHandle entry(String name) {
        try {
            return MethodHandles.privateLookupIn(Brain.class, MethodHandles.lookup())
                .findVirtual(Brain.class, name, MethodType.methodType(void.class, ServerLevel.class, LivingEntity.class));
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Unsafe allocator() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static void requireOrigin(Class<?> type, Path expected) throws Exception {
        Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(expected)) {
            throw new IllegalStateException(type.getName() + " loaded from " + actual + ", expected " + expected);
        }
    }

    private static void verify(Unsafe allocator, List<Package> topology, Occupancy occupancy) throws Throwable {
        Trace actualTrace = new Trace();
        Trace referenceTrace = new Trace();
        Population actual = new Population(allocator, topology, occupancy, actualTrace);
        Population reference = new Population(allocator, topology, occupancy, referenceTrace);
        for (int tick = 0; tick < PARITY_TICKS; tick++) {
            actual.tick(false);
            reference.tick(true);
            if (actualTrace.hash != referenceTrace.hash || actualTrace.events != referenceTrace.events) {
                throw new IllegalStateException("Callback order differs in " + occupancy + " at tick " + (tick + 1));
            }
            for (int brain = 0; brain < BRAINS; brain++) {
                List<BehaviorControl<Villager>> left = actual.fixtures.get(brain).controls;
                List<BehaviorControl<Villager>> right = reference.fixtures.get(brain).controls;
                if (left.size() != right.size()) {
                    throw new IllegalStateException("Different fixture control counts");
                }
                for (int control = 0; control < left.size(); control++) {
                    if (left.get(control).getStatus() != right.get(control).getStatus()) {
                        throw new IllegalStateException("State differs in " + occupancy + " at tick "
                            + (tick + 1) + ", brain " + brain + ", control " + control);
                    }
                }
            }
        }
        Fixture first = actual.fixtures.getFirst();
        long oneShots = first.slots.stream().filter(slot -> slot.control instanceof OneShot<?>).count();
        long behaviors = first.slots.stream().filter(slot -> slot.control instanceof Behavior<?>).count();
        long gates = first.slots.stream().filter(slot -> slot.control instanceof GateBehavior<?>).count();
        if (oneShots == 0 || behaviors == 0 || gates == 0
                || actualTrace.actions[2] == 0 || actualTrace.actions[5] == 0
                || actualTrace.actions[6] == 0 || actualTrace.actions[7] == 0) {
            throw new IllegalStateException("Fixture must exercise all three production lifecycle categories");
        }
        print("BRAIN_DISPATCH_PARITY case=%s brains=%d ticks=%d topOneShots=%d topBehaviors=%d topGates=%d "
                + "events=%d oneShotStarts=%d behaviorStarts=%d behaviorTicks=%d behaviorStops=%d hash=%016x",
            occupancy, BRAINS, PARITY_TICKS, oneShots, behaviors, gates, actualTrace.events,
            actualTrace.actions[2], actualTrace.actions[5], actualTrace.actions[6], actualTrace.actions[7], actualTrace.hash);
    }

    private static void measure(String label, Population population, ThreadMXBean bean,
                                int warmup, int samples, int ticks) throws Throwable {
        for (int round = 0; round < warmup; round++) {
            population.run(ticks, System.nanoTime());
        }
        double operations = (double) ticks * BRAINS;
        double[] cpus = new double[samples];
        double[] walls = new double[samples];
        double[] allocations = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            long bytesStart = bean.getCurrentThreadAllocatedBytes();
            long wallStart = System.nanoTime();
            long cpuStart = bean.getCurrentThreadCpuTime();
            population.run(ticks, wallStart);
            long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
            long wall = System.nanoTime() - wallStart;
            long bytes = bean.getCurrentThreadAllocatedBytes() - bytesStart;
            if (cpu < MIN_CPU_NS || wall > MAX_WALL_NS || bytes < 0) {
                throw new IllegalStateException("Rejected sample in " + population.occupancy
                    + ": cpuNs=" + cpu + ", wallNs=" + wall + ", bytes=" + bytes
                    + "; choose identical fixed ticks for both jars with CPU >=100ms and wall <=5s");
            }
            cpus[sample] = cpu / operations;
            walls[sample] = wall / operations;
            allocations[sample] = bytes / operations;
            sink = population.statusDigest();
            print("BRAIN_DISPATCH_SAMPLE label=%s case=%s index=%d cpuMs=%.3f wallMs=%.3f "
                    + "cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f bytesPerBrainTick=%.4f state=%016x",
                label, population.occupancy, sample + 1, cpu / 1_000_000.0, wall / 1_000_000.0,
                cpus[sample], walls[sample], allocations[sample], sink);
        }
        print("BRAIN_DISPATCH_MEDIAN label=%s case=%s cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f "
                + "bytesPerBrainTick=%.4f cpuMsPer2000BrainTicks=%.6f",
            label, population.occupancy, median(cpus), median(walls), median(allocations),
            median(cpus) * BRAINS / 1_000_000.0);
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    private static void print(String format, Object... args) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, args));
    }

    private record Package(Activity activity,
                           ImmutableList<Pair<Integer, ? extends BehaviorControl<? super Villager>>> tasks) {
    }

    private record Slot(int priority, Activity activity, BehaviorControl<Villager> control) {
    }

    private enum Occupancy {
        SPARSE(8, 80, 12), MIXED(3, 48, 20), DENSE(1, 32, 24);

        final int oneShotPeriod;
        final int behaviorPeriod;
        final int duration;

        Occupancy(int oneShotPeriod, int behaviorPeriod, int duration) {
            this.oneShotPeriod = oneShotPeriod;
            this.behaviorPeriod = behaviorPeriod;
            this.duration = duration;
        }
    }

    private static final class Population {
        final Occupancy occupancy;
        final ProbeLevel level;
        final List<Fixture> fixtures = new ArrayList<>(BRAINS);

        Population(Unsafe allocator, List<Package> topology, Occupancy occupancy, Trace trace) throws Exception {
            this.occupancy = occupancy;
            this.level = (ProbeLevel) allocator.allocateInstance(ProbeLevel.class);
            this.level.randomSource = RandomSource.create(0L);
            this.level.config = (WorldConfiguration) allocator.allocateInstance(WorldConfiguration.class);
            this.level.config.tickRates = this.level.config.new TickRates();
            for (int index = 0; index < BRAINS; index++) {
                this.fixtures.add(new Fixture(allocator, topology, occupancy, trace, index));
            }
        }

        void tick(boolean reference) throws Throwable {
            this.level.time++;
            for (Fixture fixture : this.fixtures) {
                if (reference) {
                    fixture.referenceTick(this.level);
                } else {
                    Brain<Villager> brain = fixture.brain;
                    ServerLevel world = this.level;
                    LivingEntity owner = fixture.owner;
                    START.invokeExact(brain, world, owner);
                    TICK.invokeExact(brain, world, owner);
                }
            }
        }

        void run(int ticks, long wallStart) throws Throwable {
            for (int tick = 0; tick < ticks; tick++) {
                this.tick(false);
                if (System.nanoTime() - wallStart > MAX_WALL_NS) {
                    throw new IllegalStateException("Population sample exceeded 5s in " + this.occupancy);
                }
            }
        }

        long statusDigest() {
            long hash = 0xcbf29ce484222325L;
            for (Fixture fixture : this.fixtures) {
                for (BehaviorControl<Villager> control : fixture.controls) {
                    hash = (hash ^ control.getStatus().ordinal()) * 0x100000001b3L;
                }
            }
            return hash;
        }
    }

    private static final class Fixture {
        final Brain<Villager> brain = new Brain<>(List.of(), List.of(), ImmutableList.of(), () -> null);
        final ProbeVillager owner;
        final List<Slot> slots = new ArrayList<>();
        final List<Slot> startOrder;
        final List<Slot> tickOrder;
        final List<BehaviorControl<Villager>> controls = new ArrayList<>();
        private int nextId;

        Fixture(Unsafe allocator, List<Package> topology, Occupancy occupancy, Trace trace, int index)
                throws InstantiationException {
            this.owner = (ProbeVillager) allocator.allocateInstance(ProbeVillager.class);
            this.owner.fixtureBrain = this.brain;
            this.nextId = index * 1_000;
            for (Package pack : topology) {
                ImmutableList.Builder<Pair<Integer, ? extends BehaviorControl<? super Villager>>> tasks = ImmutableList.builder();
                for (Pair<Integer, ? extends BehaviorControl<? super Villager>> task : pack.tasks) {
                    BehaviorControl<Villager> control;
                    if (task.getSecond() instanceof OneShot<?>) {
                        control = this.oneShot(occupancy, trace);
                    } else if (task.getSecond() instanceof Behavior<?>) {
                        control = this.behavior(occupancy, trace);
                    } else if (task.getSecond() instanceof GateBehavior<?>) {
                        int id = ++this.nextId;
                        control = new GateBehavior<>(Map.of(), Set.of(), GateBehavior.OrderPolicy.ORDERED,
                            (id & 1) == 0 ? GateBehavior.RunningPolicy.RUN_ONE : GateBehavior.RunningPolicy.TRY_ALL,
                            List.of(Pair.of(this.oneShot(occupancy, trace), 1), Pair.of(this.behavior(occupancy, trace), 1)));
                        this.controls.add(control);
                    } else {
                        throw new IllegalStateException("Unsupported goal category: " + task.getSecond().getClass());
                    }
                    tasks.add(Pair.of(task.getFirst(), control));
                    this.slots.add(new Slot(task.getFirst(), pack.activity, control));
                }
                this.brain.addActivity(pack.activity, tasks.build());
            }
            this.brain.setCoreActivities(Set.of(Activity.CORE));
            this.brain.setDefaultActivity(Activity.WORK);
            this.brain.useDefaultActivity();
            this.startOrder = new ArrayList<>(this.slots);
            this.startOrder.sort(Comparator.comparingInt(Slot::priority).thenComparingInt(slot -> slot.activity.id));
            this.tickOrder = new ArrayList<>(this.slots);
            // Stable priority sort preserves WORK-before-CORE registration within each priority.
            this.tickOrder.sort(Comparator.comparingInt(Slot::priority));
        }

        private ScheduledOneShot oneShot(Occupancy occupancy, Trace trace) {
            ScheduledOneShot result = new ScheduledOneShot(++this.nextId, occupancy.oneShotPeriod, trace);
            this.controls.add(result);
            return result;
        }

        private ScheduledBehavior behavior(Occupancy occupancy, Trace trace) {
            int id = ++this.nextId;
            ScheduledBehavior result = new ScheduledBehavior(id, occupancy.behaviorPeriod,
                occupancy.duration + (id & 7), trace);
            this.controls.add(result);
            return result;
        }

        void referenceTick(ServerLevel level) {
            long time = level.getGameTime();
            for (Slot slot : this.startOrder) {
                BehaviorControl<Villager> control = slot.control;
                if (control.getStatus() == Behavior.Status.STOPPED) {
                    control.tryStart(level, this.owner, time);
                }
            }
            for (Slot slot : this.tickOrder) {
                BehaviorControl<Villager> control = slot.control;
                if (control.getStatus() == Behavior.Status.RUNNING) {
                    control.tickOrStop(level, this.owner, time);
                }
            }
        }
    }

    private static final class ScheduledOneShot extends OneShot<Villager> {
        final int id;
        final int period;
        final Trace trace;
        long nextStart;

        ScheduledOneShot(int id, int period, Trace trace) {
            this.id = id;
            this.period = period;
            this.trace = trace;
            this.nextStart = 1 + Math.floorMod(Integer.rotateLeft(id * 0x9e3779b9, 13), period);
        }

        @Override
        public boolean trigger(ServerLevel level, Villager owner, long time) {
            boolean success = time >= this.nextStart;
            if (this.trace != null) {
                this.trace.record(this.id, success ? 2 : 1, time);
            }
            if (success) {
                this.nextStart = time + this.period;
            }
            return success;
        }
    }

    private static final class ScheduledBehavior extends Behavior<Villager> {
        final int id;
        final int period;
        final Trace trace;
        long nextStart;

        ScheduledBehavior(int id, int period, int duration, Trace trace) {
            super(Map.of(), duration);
            this.id = id;
            this.period = period;
            this.trace = trace;
            this.nextStart = 1 + Math.floorMod(Integer.rotateLeft(id * 0x9e3779b9, 13), period);
        }

        @Override
        protected boolean checkExtraStartConditions(ServerLevel level, Villager owner) {
            boolean success = level.getGameTime() >= this.nextStart;
            this.record(success ? 4 : 3, level.getGameTime());
            return success;
        }

        @Override
        protected void start(ServerLevel level, Villager owner, long time) {
            this.nextStart = time + this.period;
            this.record(5, time);
        }

        @Override
        protected boolean canStillUse(ServerLevel level, Villager owner, long time) {
            return true;
        }

        @Override
        protected void tick(ServerLevel level, Villager owner, long time) {
            this.record(6, time);
        }

        @Override
        protected void stop(ServerLevel level, Villager owner, long time) {
            this.record(7, time);
        }

        private void record(int action, long time) {
            if (this.trace != null) {
                this.trace.record(this.id, action, time);
            }
        }
    }

    private static final class Trace {
        long hash = 0xcbf29ce484222325L;
        long events;
        final long[] actions = new long[8];

        void record(int id, int action, long time) {
            this.events++;
            this.actions[action]++;
            this.hash = (this.hash ^ ((long) id << 4 | action)) * 0x100000001b3L;
            this.hash = (this.hash ^ time) * 0x100000001b3L;
        }
    }

    private static final class ProbeLevel extends ServerLevel {
        long time;
        WorldConfiguration config;
        RandomSource randomSource;

        private ProbeLevel() {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Allocated without a running server");
        }

        @Override
        public long getGameTime() {
            return this.time;
        }

        @Override
        public WorldConfiguration paperConfig() {
            return this.config;
        }

        @Override
        public RandomSource getRandom() {
            return this.randomSource;
        }
    }

    private static final class ProbeVillager extends Villager {
        Brain<Villager> fixtureBrain;

        private ProbeVillager() {
            super(EntityType.VILLAGER, null);
            throw new AssertionError("Allocated without entity world state");
        }

        @Override
        public Brain<Villager> getBrain() {
            return this.fixtureBrain;
        }

        @Override
        public EntityType<?> getType() {
            return EntityType.VILLAGER;
        }
    }
}
