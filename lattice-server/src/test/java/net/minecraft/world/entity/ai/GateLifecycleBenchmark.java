package net.minecraft.world.entity.ai;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import com.sun.management.ThreadMXBean;
import io.papermc.paper.configuration.WorldConfiguration;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.DoNothing;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.RunOne;
import net.minecraft.world.entity.ai.behavior.ShufflingList;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.sensing.SensorType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.Level;
import sun.misc.Unsafe;

/**
 * 通过公开 Brain.tick 和 stopAll 评估 Gate 去除 transform iterator 包装的候选。
 *
 * <p>从成年 fisherman WORK 包提取并校验两个 Gate：WorkAtPoi Behavior(7)、
 * 三个 Stroll OneShot(2/5/5)、HarvestFarmland Behavior(5)、UseBonemeal Behavior(7)；
 * minimal-look 含两个 OneShot(2/2) 和独立的 DoNothing BehaviorControl(8)。
 * 仅注册这两个 priority-5 Gate，省略 CORE 和其他 WORK goal。Gate 策略、权重、
 * 基类生命周期及 DoNothing(30,60) 使用真实实现；叶子的条件、结果及八 tick Sensor
 * 使用不做世界操作的确定性脚本。这是参考实服拓扑的合成生命周期基准，不是实服负载或 census。
 *
 * <p>每个 population 有 2000 个独立 Brain/owner，每个 Gate 的 ShufflingList RNG
 * 单独固定种子，另固定 level RNG 与 Sensor 相位。覆盖公开入口的记忆到期、JOB_SITE
 * WORK 条件、脚本 WORK/IDLE 请求和 stopAll/重启。活动请求在 Brain.tick 前执行，
 * 因而本 tick 的到期与感知影响下次请求。正常分布仅使用 SHUFFLED RUN_ONE；
 * multi-running 与重入修改检查独立执行，均不进入计时区间。
 *
 * <p>参数：label expected-server-jar 5 9 ticks-per-sample。before/after 必须使用
 * 相同 ticks（例如 ABBA），不自动校准或调整样本长度。每个样本要求线程 CPU >=100ms、
 * 墙钟 <=5s。setup、反射、拓扑校验、重放及覆盖检查、打印和中位数计算均在计时外。
 * 两个 jar 的计时内都包含事件散列、脚本结果累计及逐 tick 状态 checksum，
 * 此开销属于所报告的生命周期成本。GATE_TRACE 不含 label/origin，可直接逐行匹配。
 * 候选须保留底层 entries iterator 和最终 running scan；本基准直接调用 jar 的实现。
 */
public final class GateLifecycleBenchmark {
    private static final int BRAINS = 2_000;
    private static final int TRACE_TICKS = 512;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final long HASH_SEED = 0xcbf29ce484222325L;
    private static final long SEED = 0x673a2bc19d04e85fL;
    private static final int REJECT = 1, ACCEPT = 2, START = 3, TICK = 4, STOP = 5,
        TIMEOUT = 6, SENSOR = 7, STOP_ALL = 8, SWITCH = 9;
    private static volatile long sink;

    private GateLifecycleBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || Runtime.version().feature() != 25) {
            throw new IllegalArgumentException("Java 25: label expected-server-jar 5 9 ticks-per-sample");
        }
        int warmup = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        int ticks = Integer.parseInt(args[4]);
        if (args[0].isBlank() || warmup != 5 || samples != 9 || ticks < 1) {
            throw new IllegalArgumentException("Require label, 5 warmup, 9 samples and positive fixed ticks");
        }
        Path expected = Path.of(args[1]).toRealPath();
        if (!Files.isRegularFile(expected) || !expected.getFileName().toString().endsWith(".jar")) {
            throw new IllegalArgumentException("Expected a runtime server jar: " + expected);
        }
        for (Class<?> type : List.of(Brain.class, GateBehavior.class, ShufflingList.class,
                RunOne.class, Behavior.class, OneShot.class, DoNothing.class, Sensor.class,
                VillagerGoalPackages.class)) {
            requireOrigin(type, expected);
        }
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Access access = new Access();
        List<Topology> topology = topology(access);
        print("GATE_ORIGIN label=%s jar=%s java=%s brains=%d warmup=5 samples=9 ticks=%d seed=%016x",
            args[0], expected, Runtime.version(), BRAINS, ticks, SEED);
        verifyReplay(access, topology);
        verifyBoundaries(access);
        measure(args[0], access, topology, bean, warmup, samples, ticks);
    }

    private static void requireOrigin(Class<?> type, Path expected) throws Exception {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || !"file".equals(source.getLocation().getProtocol())) {
            throw new IllegalStateException("Missing file origin for " + type.getName());
        }
        Path actual = Path.of(source.getLocation().toURI()).toRealPath();
        if (!actual.equals(expected)) {
            throw new IllegalStateException(type.getName() + " loaded from " + actual + ", expected " + expected);
        }
    }

    private static List<Topology> topology(Access access) throws Exception {
        Holder<VillagerProfession> fisherman = BuiltInRegistries.VILLAGER_PROFESSION
            .getOrThrow(VillagerProfession.FISHERMAN);
        List<Topology> result = new ArrayList<>();
        for (var task : VillagerGoalPackages.getWorkPackage(fisherman, 0.5F, false)) {
            if (task.getSecond() instanceof GateBehavior<?> gate) {
                List<ShufflingList.WeightedEntry<? extends BehaviorControl<?>>> entries = access.entries(gate);
                boolean look = result.isEmpty();
                int[] weights = look ? new int[]{2, 2, 8} : new int[]{7, 2, 5, 5, 5, 7};
                require(task.getFirst() == 5 && entries.size() == weights.length, "WORK gate shape changed");
                require(access.order.get(gate) == GateBehavior.OrderPolicy.SHUFFLED
                    && access.policy.get(gate) == GateBehavior.RunningPolicy.RUN_ONE, "WORK gate policy changed");
                require(((Map<?, ?>) access.conditions.get(gate)).isEmpty()
                    && ((Set<?>) access.erased.get(gate)).isEmpty(), "WORK gate memory contract changed");
                for (int slot = 0; slot < weights.length; slot++) {
                    Object child = entries.get(slot).getData();
                    boolean oneShot = look ? slot < 2 : slot >= 1 && slot <= 3;
                    require(entries.get(slot).getWeight() == weights[slot], "WORK gate weight changed");
                    require(oneShot ? child instanceof OneShot<?>
                        : look ? child.getClass() == DoNothing.class : child instanceof Behavior<?>,
                        "WORK child lifecycle changed");
                    if (!look && !oneShot) {
                        String name = slot == 0 ? "WorkAtPoi" : slot == 4 ? "HarvestFarmland" : "UseBonemeal";
                        require(child.getClass().getSimpleName().equals(name), "Fisherman child changed: " + name);
                    }
                }
                result.add(new Topology(look, task.getFirst(), weights));
            }
        }
        require(result.size() == 2, "Expected exactly two fisherman WORK gates");
        return List.copyOf(result);
    }

    private static void verifyReplay(Access access, List<Topology> topology) throws Exception {
        Population left = new Population(access, topology);
        Population right = new Population(access, topology);
        Coverage coverage = new Coverage();
        for (int tick = 1; tick <= TRACE_TICKS; tick++) {
            left.tick();
            right.tick();
            long leftState = left.detailDigest(coverage);
            long rightState = right.detailDigest(null);
            require(left.log.events == right.log.events && left.log.hash == right.log.hash
                && left.state == right.state && left.result == right.result && leftState == rightState,
                "Non-replayable lifecycle at tick " + tick);
            print("GATE_TRACE tick=%d events=%d event=%016x state=%016x result=%016x detail=%016x",
                tick, left.log.events, left.log.hash, left.state, left.result, leftState);
        }
        coverage.verify(left.log);
        print("GATE_COVERAGE first=%d middle=%d last=%d empty=%d oneShotSameTick=%d persistent=%d "
                + "timeouts=%d stopAll=%d switches=%d expired=%d restarts=%d multiRunningTimed=0",
            coverage.first, coverage.middle, coverage.last, coverage.empty, coverage.oneShot,
            coverage.persistent, left.log.counts[TIMEOUT], left.log.counts[STOP_ALL],
            left.log.counts[SWITCH], coverage.expired, coverage.restarts);
    }

    private static void measure(String label, Access access, List<Topology> topology,
                                ThreadMXBean bean, int warmup, int samples, int ticks) throws Exception {
        Population population = new Population(access, topology);
        for (int round = 0; round < warmup; round++) {
            population.run(ticks, System.nanoTime());
        }
        double operations = (double) ticks * BRAINS;
        double[] cpus = new double[samples], walls = new double[samples], bytes = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            population.resetChecksums();
            long startTick = population.level.time;
            long startBytes = bean.getCurrentThreadAllocatedBytes();
            long startWall = System.nanoTime();
            long startCpu = bean.getCurrentThreadCpuTime();
            population.run(ticks, startWall);
            long cpu = bean.getCurrentThreadCpuTime() - startCpu;
            long wall = System.nanoTime() - startWall;
            long allocated = bean.getCurrentThreadAllocatedBytes() - startBytes;
            if (cpu < MIN_CPU_NS || wall > MAX_WALL_NS || allocated < 0) {
                throw new IllegalStateException("Rejected sample: cpuNs=" + cpu + ", wallNs=" + wall
                    + ", bytes=" + allocated + "; use identical fixed ticks in both jars, CPU >=100ms, wall <=5s");
            }
            cpus[sample] = cpu / operations;
            walls[sample] = wall / operations;
            bytes[sample] = allocated / operations;
            sink = population.log.hash ^ population.state ^ population.result;
            print("GATE_SAMPLE label=%s index=%d ticks=%d startTick=%d cpuMs=%.3f wallMs=%.3f "
                    + "cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f bytesPerBrainTick=%.4f "
                    + "events=%d event=%016x state=%016x result=%016x rejects=%d accepts=%d "
                    + "starts=%d leafTicks=%d stops=%d timeouts=%d sensors=%d stopAll=%d switches=%d",
                label, sample + 1, ticks, startTick, cpu / 1_000_000.0, wall / 1_000_000.0,
                cpus[sample], walls[sample], bytes[sample], population.log.events, population.log.hash,
                population.state, population.result, population.log.counts[REJECT], population.log.counts[ACCEPT],
                population.log.counts[START], population.log.counts[TICK], population.log.counts[STOP],
                population.log.counts[TIMEOUT], population.log.counts[SENSOR], population.log.counts[STOP_ALL],
                population.log.counts[SWITCH]);
        }
        print("GATE_MEDIAN label=%s ticks=%d cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f "
                + "bytesPerBrainTick=%.4f cpuMsPer2000BrainTicks=%.6f",
            label, ticks, median(cpus), median(walls), median(bytes), median(cpus) * BRAINS / 1_000_000.0);
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    private static long mix(long hash, long value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static void print(String format, Object... args) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, args));
    }

    private record Topology(boolean look, int priority, int[] weights) {
    }

    private static final class Access {
        final Unsafe allocator;
        final Field behaviors = field(GateBehavior.class, "behaviors");
        final Field random = field(ShufflingList.class, "random");
        final Field entries = field(ShufflingList.class, "entries");
        final Field order = field(GateBehavior.class, "orderPolicy");
        final Field policy = field(GateBehavior.class, "runningPolicy");
        final Field conditions = field(GateBehavior.class, "entryCondition");
        final Field erased = field(GateBehavior.class, "exitErasedMemories");
        final Field countdown = field(Sensor.class, "timeToTick");
        final Constructor<?> sensorType;

        Access() throws ReflectiveOperationException {
            this.allocator = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
            this.sensorType = SensorType.class.getDeclaredConstructor(Supplier.class);
            this.sensorType.setAccessible(true);
        }

        private static Field field(Class<?> owner, String name) {
            try {
                Field result = owner.getDeclaredField(name);
                result.setAccessible(true);
                return result;
            } catch (ReflectiveOperationException exception) {
                throw new ExceptionInInitializerError(exception);
            }
        }

        @SuppressWarnings("unchecked")
        List<ShufflingList.WeightedEntry<? extends BehaviorControl<?>>> entries(GateBehavior<?> gate)
                throws IllegalAccessException {
            return (List<ShufflingList.WeightedEntry<? extends BehaviorControl<?>>>)
                this.entries.get(this.behaviors.get(gate));
        }

        void seed(GateBehavior<?> gate, long value) throws IllegalAccessException {
            // level RNG 不会固定 ShufflingList.random；样本期间不重新设置种子。
            ((RandomSource) this.random.get(this.behaviors.get(gate))).setSeed(value);
        }

        @SuppressWarnings("unchecked")
        SensorType<ReplaySensor> sensorType(Supplier<ReplaySensor> factory) throws ReflectiveOperationException {
            return (SensorType<ReplaySensor>) this.sensorType.newInstance(factory);
        }
    }

    private static final class Population {
        final ProbeLevel level;
        final Fixture[] fixtures = new Fixture[BRAINS];
        final Events log = new Events();
        long state = HASH_SEED;
        long result = HASH_SEED;

        Population(Access access, List<Topology> topology) throws Exception {
            this.level = (ProbeLevel) access.allocator.allocateInstance(ProbeLevel.class);
            this.level.randomSource = RandomSource.create(SEED);
            this.level.config = (WorldConfiguration) access.allocator.allocateInstance(WorldConfiguration.class);
            this.level.config.tickRates = this.level.config.new TickRates();
            for (int index = 0; index < BRAINS; index++) {
                this.fixtures[index] = new Fixture(access, topology, this.level, this.log, index);
            }
        }

        void resetChecksums() {
            this.log.reset();
            this.state = HASH_SEED;
            this.result = HASH_SEED;
        }

        void tick() {
            this.level.time++;
            for (Fixture fixture : this.fixtures) {
                fixture.tick(this.level);
                this.state = mix(this.state, fixture.state());
                this.result = mix(this.result, fixture.value);
            }
        }

        void run(int ticks, long wallStart) {
            for (int tick = 0; tick < ticks; tick++) {
                this.tick();
                if (System.nanoTime() - wallStart > MAX_WALL_NS) {
                    throw new IllegalStateException("Population sample exceeded 5s; reduce common fixed ticks");
                }
            }
        }

        long detailDigest(Coverage coverage) {
            long hash = HASH_SEED;
            for (Fixture fixture : this.fixtures) {
                hash = mix(hash, fixture.state());
                hash = mix(hash, fixture.value);
                hash = mix(hash, fixture.sensor.calls);
                for (GateSlot gate : fixture.gates) {
                    int running = 0;
                    for (int position = 0; position < gate.entries.size(); position++) {
                        BehaviorControl<?> child = gate.entries.get(position).getData();
                        int slot = gate.children.indexOf(child);
                        require(slot >= 0, "Unknown child in shuffled entries");
                        hash = mix(hash, slot);
                        if (child.getStatus() == Behavior.Status.RUNNING) {
                            running++;
                            if (coverage != null) {
                                coverage.position(position, gate.children.size());
                                coverage.persistent++;
                            }
                        }
                    }
                    require(running <= 1, "RUN_ONE population has multiple running children");
                    require((running != 0) == (gate.gate.getStatus() == Behavior.Status.RUNNING),
                        "Gate final scan disagrees with children");
                    if (gate.selectedTime == fixture.level.time) {
                        BehaviorControl<?> selected = gate.children.get(gate.selected);
                        if (selected instanceof OneShot<?>) {
                            require(selected.getStatus() == Behavior.Status.STOPPED
                                && gate.gate.getStatus() == Behavior.Status.STOPPED,
                                "OneShot must stop in its start tick");
                            if (coverage != null) {
                                coverage.oneShot++;
                            }
                        }
                    } else if (coverage != null && running == 0 && fixture.brain.isActive(Activity.WORK)) {
                        coverage.empty++;
                    }
                    if (coverage != null && fixture.lastStopAll == fixture.level.time - 1
                            && gate.gate.getStatus() == Behavior.Status.RUNNING) {
                        coverage.restarts++;
                    }
                }
                if (coverage != null && !fixture.brain.hasMemoryValue(MemoryModuleType.JOB_SITE)) {
                    coverage.expired++;
                }
            }
            return hash;
        }
    }

    private static final class Fixture {
        final Brain<Villager> brain;
        final ProbeVillager owner;
        final ProbeLevel level;
        final Events log;
        final int index;
        final GlobalPos job;
        final List<GateSlot> gates = new ArrayList<>(2);
        final ReplaySensor sensor;
        long value;
        long lastStopAll = Long.MIN_VALUE;

        Fixture(Access access, List<Topology> topology, ProbeLevel level, Events log, int index) throws Exception {
            this.level = level;
            this.log = log;
            this.index = index;
            this.value = index + 1;
            this.job = GlobalPos.of(Level.OVERWORLD, new BlockPos(index & 31, 64, index >>> 5));
            this.owner = (ProbeVillager) access.allocator.allocateInstance(ProbeVillager.class);
            this.owner.fixtureLevel = level;
            this.sensor = new ReplaySensor(this);
            access.countdown.setLong(this.sensor, 1 + index % 8);
            this.brain = new Brain<>(List.of(MemoryModuleType.JOB_SITE, MemoryModuleType.SECONDARY_JOB_SITE,
                MemoryModuleType.GOLEM_DETECTED_RECENTLY, MemoryModuleType.LAST_WORKED_AT_POI),
                List.of(access.sensorType(() -> this.sensor)), ImmutableList.of(), () -> null);
            this.owner.fixtureBrain = this.brain;
            this.brain.setMemoryWithExpiry(MemoryModuleType.JOB_SITE, this.job, 11);
            this.brain.setMemory(MemoryModuleType.SECONDARY_JOB_SITE, List.of(this.job));
            ImmutableList.Builder<Pair<Integer, ? extends BehaviorControl<? super Villager>>> tasks = ImmutableList.builder();
            for (Topology shape : topology) {
                GateSlot gate = new GateSlot(this, shape, access);
                this.gates.add(gate);
                tasks.add(Pair.of(shape.priority, gate.gate));
            }
            this.brain.addActivityWithConditions(Activity.WORK, tasks.build(),
                Set.of(Pair.of(MemoryModuleType.JOB_SITE, MemoryStatus.VALUE_PRESENT)));
            this.brain.addActivity(Activity.IDLE, ImmutableList.of());
            this.brain.setCoreActivities(Set.of());
            this.brain.setDefaultActivity(Activity.IDLE);
            this.brain.useDefaultActivity();
        }

        int phase(long time) {
            return (int) ((time + this.index * 17L) & 255);
        }

        void tick(ProbeLevel world) {
            boolean wasWork = this.brain.isActive(Activity.WORK);
            this.brain.setActiveActivityIfPossible(this.phase(world.time) < 240 ? Activity.WORK : Activity.IDLE);
            if (wasWork != this.brain.isActive(Activity.WORK)) {
                this.event(0, SWITCH, world.time);
            }
            // 活动请求改变启动资格，不会隐式停止已经运行的 goal。
            this.brain.tick(world, this.owner);
            if (this.phase(world.time) == 128) {
                this.event(0, STOP_ALL, world.time);
                this.brain.stopAll(world, this.owner);
                this.lastStopAll = world.time;
            }
        }

        boolean accepts(boolean look, int slot, long time) {
            int phase = this.phase(time);
            // fisherman 的 Harvest 始终拒启；世界相关输入由明确脚本提供。
            if (!look && (slot == 4 || (phase & 63) < 8)) {
                return false;
            }
            return Math.floorMod(phase + slot * 11 + (look ? 7 : 0), look ? 5 : 7) >= 2;
        }

        void event(int slot, int action, long time) {
            this.log.record(this.index * 16 + slot, action, time);
        }

        void produce(int slot, long time) {
            this.value = mix(this.value, time * 31 + slot);
        }

        long state() {
            long hash = mix(HASH_SEED, this.index);
            for (GateSlot gate : this.gates) {
                hash = mix(hash, gate.gate.getStatus().ordinal());
                for (BehaviorControl<? super Villager> child : gate.children) {
                    hash = mix(hash, child.getStatus().ordinal());
                }
            }
            hash = mix(hash, this.brain.isActive(Activity.WORK) ? 1 : 0);
            hash = mix(hash, this.brain.hasMemoryValue(MemoryModuleType.JOB_SITE) ? 1 : 0);
            hash = mix(hash, this.brain.getTimeUntilExpiry(MemoryModuleType.JOB_SITE));
            hash = mix(hash, this.brain.hasMemoryValue(MemoryModuleType.GOLEM_DETECTED_RECENTLY) ? 1 : 0);
            hash = mix(hash, this.brain.getTimeUntilExpiry(MemoryModuleType.GOLEM_DETECTED_RECENTLY));
            return mix(hash, this.brain.getMemory(MemoryModuleType.LAST_WORKED_AT_POI).orElse(-1L));
        }
    }

    private static final class GateSlot {
        final boolean look;
        final GateBehavior<Villager> gate;
        final List<BehaviorControl<? super Villager>> children = new ArrayList<>();
        final List<ShufflingList.WeightedEntry<? extends BehaviorControl<?>>> entries;
        int selected = -1;
        long selectedTime = Long.MIN_VALUE;

        GateSlot(Fixture fixture, Topology shape, Access access) throws Exception {
            this.look = shape.look;
            List<Pair<? extends BehaviorControl<? super Villager>, Integer>> weighted = new ArrayList<>();
            for (int slot = 0; slot < shape.weights.length; slot++) {
                BehaviorControl<? super Villager> child;
                if (this.look && slot == 2) {
                    child = new DoNothing(30, 60);
                } else if (this.look || slot >= 1 && slot <= 3) {
                    child = new ScriptOneShot(fixture, this, slot);
                } else {
                    child = switch (slot) {
                        case 0 -> new WorkLeaf(fixture, this, slot);
                        case 4 -> new HarvestLeaf(fixture, this, slot);
                        case 5 -> new BonemealLeaf(fixture, this, slot);
                        default -> throw new IllegalStateException("Unexpected slot " + slot);
                    };
                }
                this.children.add(child);
                weighted.add(Pair.of(child, shape.weights[slot]));
            }
            this.gate = new RunOne<>(weighted);
            access.seed(this.gate, mix(SEED, fixture.index * 2L + (this.look ? 0 : 1)));
            this.entries = access.entries(this.gate);
        }

        int eventSlot(int slot) {
            return slot + (this.look ? 8 : 1);
        }

        void selected(int slot, long time) {
            this.selected = slot;
            this.selectedTime = time;
        }
    }

    private static final class ScriptOneShot extends OneShot<Villager> {
        final Fixture fixture;
        final GateSlot gate;
        final int slot;

        ScriptOneShot(Fixture fixture, GateSlot gate, int slot) {
            this.fixture = fixture;
            this.gate = gate;
            this.slot = slot;
        }

        @Override
        public boolean trigger(ServerLevel level, Villager owner, long time) {
            boolean accepted = this.fixture.accepts(this.gate.look, this.slot, time);
            int id = this.gate.eventSlot(this.slot);
            this.fixture.event(id, accepted ? ACCEPT : REJECT, time);
            if (accepted) {
                this.gate.selected(this.slot, time);
                this.fixture.produce(id, time);
            }
            return accepted;
        }
    }

    private abstract static class ScriptBehavior extends Behavior<Villager> {
        final Fixture fixture;
        final GateSlot gate;
        final int slot;
        long startTime;

        ScriptBehavior(Fixture fixture, GateSlot gate, int slot) {
            super(Map.of(), 60);
            this.fixture = fixture;
            this.gate = gate;
            this.slot = slot;
        }

        @Override
        protected boolean checkExtraStartConditions(ServerLevel level, Villager owner) {
            boolean accepted = this.fixture.accepts(false, this.slot, level.getGameTime());
            this.fixture.event(this.gate.eventSlot(this.slot), accepted ? ACCEPT : REJECT, level.getGameTime());
            return accepted;
        }

        @Override
        protected void start(ServerLevel level, Villager owner, long time) {
            this.startTime = time;
            this.gate.selected(this.slot, time);
            this.fixture.event(this.gate.eventSlot(this.slot), START, time);
            this.fixture.brain.setMemory(MemoryModuleType.LAST_WORKED_AT_POI, time);
        }

        @Override
        protected boolean canStillUse(ServerLevel level, Villager owner, long time) {
            // Work 可到达真实基类超时；bonemeal 另覆盖提前结束。
            return this.fixture.brain.hasMemoryValue(MemoryModuleType.JOB_SITE)
                && (this.slot != 5 || time - this.startTime < 12);
        }

        @Override
        protected void tick(ServerLevel level, Villager owner, long time) {
            this.fixture.event(this.gate.eventSlot(this.slot), TICK, time);
            this.fixture.produce(this.gate.eventSlot(this.slot), time);
        }

        @Override
        protected void stop(ServerLevel level, Villager owner, long time) {
            this.fixture.event(this.gate.eventSlot(this.slot), STOP, time);
        }

        @Override
        protected boolean timedOut(long time) {
            boolean expired = super.timedOut(time);
            if (expired) {
                this.fixture.event(this.gate.eventSlot(this.slot), TIMEOUT, time);
            }
            return expired;
        }
    }

    private static final class WorkLeaf extends ScriptBehavior {
        WorkLeaf(Fixture fixture, GateSlot gate, int slot) { super(fixture, gate, slot); }
    }

    private static final class HarvestLeaf extends ScriptBehavior {
        HarvestLeaf(Fixture fixture, GateSlot gate, int slot) { super(fixture, gate, slot); }
    }

    private static final class BonemealLeaf extends ScriptBehavior {
        BonemealLeaf(Fixture fixture, GateSlot gate, int slot) { super(fixture, gate, slot); }
    }

    private static final class ReplaySensor extends Sensor<Villager> {
        final Fixture fixture;
        long calls;

        ReplaySensor(Fixture fixture) {
            super(8);
            this.fixture = fixture;
        }

        @Override
        public Set<MemoryModuleType<?>> requires() {
            return Set.of(MemoryModuleType.JOB_SITE, MemoryModuleType.GOLEM_DETECTED_RECENTLY);
        }

        @Override
        protected void doTick(ServerLevel level, Villager owner) {
            this.calls++;
            long time = level.getGameTime();
            this.fixture.event(0, SENSOR, time);
            if (this.fixture.phase(time) < 208) {
                owner.getBrain().setMemoryWithExpiry(MemoryModuleType.JOB_SITE, this.fixture.job, 11);
            }
            owner.getBrain().setMemoryWithExpiry(MemoryModuleType.GOLEM_DETECTED_RECENTLY, true, 3);
        }
    }

    private static final class Events {
        long hash = HASH_SEED;
        long events;
        final long[] counts = new long[10];

        void reset() {
            this.hash = HASH_SEED;
            this.events = 0;
            Arrays.fill(this.counts, 0);
        }

        void record(int id, int action, long time) {
            this.events++;
            this.counts[action]++;
            this.hash = mix(mix(this.hash, ((long) id << 4) | action), time);
        }
    }

    private static final class Coverage {
        long first, middle, last, empty, oneShot, persistent, expired, restarts;

        void position(int position, int size) {
            if (position == 0) {
                this.first++;
            } else if (position == size - 1) {
                this.last++;
            } else {
                this.middle++;
            }
        }

        void verify(Events log) {
            require(this.first > 0 && this.middle > 0 && this.last > 0 && this.empty > 0
                && this.oneShot > 0 && this.persistent > 0 && this.expired > 0 && this.restarts > 0
                && log.counts[REJECT] > 0 && log.counts[TIMEOUT] > 0 && log.counts[STOP_ALL] > 0
                && log.counts[SWITCH] > 0 && log.counts[SENSOR] > 0, "Lifecycle coverage incomplete");
        }
    }

    private static void verifyBoundaries(Access access) throws Exception {
        BoundaryChild first = new BoundaryChild(), last = new BoundaryChild();
        GateBehavior<LivingEntity> gate = boundaryGate(first, last, GateBehavior.OrderPolicy.ORDERED);
        require(gate.tryStart(null, null, 0), "Boundary start failed");
        last.onTick = () -> {
            first.status = Behavior.Status.STOPPED;
            last.status = Behavior.Status.STOPPED;
        };
        gate.tickOrStop(null, null, 1);
        require(gate.getStatus() == Behavior.Status.STOPPED && first.ticks == 1 && last.ticks == 1,
            "Final scan must observe a later child stopping an earlier child");

        BoundaryChild stopFirst = new BoundaryChild(), stopLast = new BoundaryChild();
        GateBehavior<LivingEntity> stopGate = boundaryGate(stopFirst, stopLast, GateBehavior.OrderPolicy.ORDERED);
        stopFirst.onStop = stopLast.onStop = () ->
            require(stopGate.getStatus() == Behavior.Status.STOPPED, "Gate must stop before its children");
        require(stopGate.tryStart(null, null, 0), "Boundary stop start failed");
        stopGate.doStop(null, null, 1);
        require(stopFirst.stops == 1 && stopLast.stops == 1
            && stopFirst.status == Behavior.Status.STOPPED && stopLast.status == Behavior.Status.STOPPED
            && stopGate.getStatus() == Behavior.Status.STOPPED,
            "Gate stop must reach every running child");

        BoundaryChild child = new BoundaryChild();
        GateBehavior<LivingEntity> shuffle = boundaryGate(child, null, GateBehavior.OrderPolicy.SHUFFLED);
        access.seed(shuffle, SEED);
        shuffle.tryStart(null, null, 0);
        child.onTick = () -> child.onStatus = () -> {
            child.onStatus = () -> {};
            shuffle.tryStart(null, null, 1);
        };
        expectModification(() -> shuffle.tickOrStop(null, null, 1), "final spliterator scan");
        require(child.ticks == 1 && child.stops == 0 && child.status == Behavior.Status.RUNNING
            && shuffle.getStatus() == Behavior.Status.RUNNING, "Final scan boundary state changed");

        BoundaryChild a = new BoundaryChild(), b = new BoundaryChild();
        GateBehavior<LivingEntity> iterated = boundaryGate(a, b, GateBehavior.OrderPolicy.SHUFFLED);
        access.seed(iterated, SEED);
        iterated.tryStart(null, null, 0);
        a.onTick = b.onTick = () -> iterated.tryStart(null, null, 1);
        expectModification(() -> iterated.tickOrStop(null, null, 1), "backing tick iterator");
        require(a.ticks + b.ticks == 1 && a.stops + b.stops == 0
            && a.status == Behavior.Status.RUNNING && b.status == Behavior.Status.RUNNING,
            "Tick iterator must stop at its next entry after reentrant shuffle");

        BoundaryChild c = new BoundaryChild(), d = new BoundaryChild();
        GateBehavior<LivingEntity> stopped = boundaryGate(c, d, GateBehavior.OrderPolicy.SHUFFLED);
        access.seed(stopped, SEED);
        stopped.tryStart(null, null, 0);
        c.onStop = d.onStop = () -> stopped.tryStart(null, null, 1);
        expectModification(() -> stopped.doStop(null, null, 1), "backing stop iterator");
        require(c.stops + d.stops == 1 && c.status == Behavior.Status.RUNNING
            && d.status == Behavior.Status.RUNNING && stopped.getStatus() == Behavior.Status.RUNNING,
            "Stop iterator must preserve reentrant restart before its next entry");
        print("GATE_BOUNDARY multiRunning=outside-timing laterStopsEarlier=ok stopPropagation=ok "
            + "finalScanCme=ok tickIteratorCme=ok stopIteratorCme=ok");
    }

    private static GateBehavior<LivingEntity> boundaryGate(BoundaryChild first, BoundaryChild last,
                                                         GateBehavior.OrderPolicy order) {
        List<Pair<? extends BehaviorControl<? super LivingEntity>, Integer>> children = new ArrayList<>();
        children.add(Pair.of(first, 1));
        if (last != null) {
            children.add(Pair.of(last, 1));
        }
        return new GateBehavior<>(Map.of(), Set.of(), order, GateBehavior.RunningPolicy.TRY_ALL, children);
    }

    private static void expectModification(Runnable callback, String boundary) {
        try {
            callback.run();
        } catch (ConcurrentModificationException expected) {
            return;
        }
        throw new IllegalStateException("Missing ConcurrentModificationException at " + boundary);
    }

    private static final class BoundaryChild implements BehaviorControl<LivingEntity> {
        Behavior.Status status = Behavior.Status.STOPPED;
        Runnable onTick = () -> {}, onStop = () -> {}, onStatus = () -> {};
        int ticks, stops;

        @Override public Behavior.Status getStatus() { this.onStatus.run(); return this.status; }
        @Override public boolean tryStart(ServerLevel level, LivingEntity owner, long time) {
            this.status = Behavior.Status.RUNNING;
            return true;
        }
        @Override public void tickOrStop(ServerLevel level, LivingEntity owner, long time) {
            this.ticks++;
            this.onTick.run();
        }
        @Override public void doStop(ServerLevel level, LivingEntity owner, long time) {
            this.status = Behavior.Status.STOPPED;
            this.stops++;
            this.onStop.run();
        }
        @Override public String debugString() { return "boundary"; }
    }

    private static final class ProbeLevel extends ServerLevel {
        long time;
        WorldConfiguration config;
        RandomSource randomSource;

        private ProbeLevel() {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Allocated without a running server");
        }

        @Override public long getGameTime() { return this.time; }
        @Override public WorldConfiguration paperConfig() { return this.config; }
        @Override public RandomSource getRandom() { return this.randomSource; }
    }

    private static final class ProbeVillager extends Villager {
        Brain<Villager> fixtureBrain;
        ProbeLevel fixtureLevel;

        private ProbeVillager() {
            super(EntityType.VILLAGER, null);
            throw new AssertionError("Allocated without entity world state");
        }

        @Override public Brain<Villager> getBrain() { return this.fixtureBrain; }
        @Override public EntityType<?> getType() { return EntityType.VILLAGER; }
        @Override public Level level() { return this.fixtureLevel; }
        @Override public double getAttributeValue(Holder<Attribute> attribute) { return 16.0; }
    }
}
