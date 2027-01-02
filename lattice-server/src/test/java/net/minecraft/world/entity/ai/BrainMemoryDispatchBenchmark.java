package net.minecraft.world.entity.ai;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.kinds.Const;
import com.mojang.datafixers.util.Pair;
import com.mojang.datafixers.util.Unit;
import com.sun.management.ThreadMXBean;
import io.papermc.paper.configuration.WorldConfiguration;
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
import java.util.function.Function;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.schedule.Activity;
import sun.misc.Unsafe;

/**
 * Frozen-jar comparison of the public BehaviorBuilder.create/OneShot.trigger path.
 *
 * <p>Compile this fixture once and use the same fixture classes for both jars, with
 * no locally compiled Minecraft classes on either runtime classpath. All production
 * interaction uses public APIs; Unsafe only allocates the minimal owner/world shells.
 * Each case owns 2000 normally constructed, independent Brains. The direct cases
 * share one, three, or four declarative controls, at the same trigger call site.
 * The three ap3 mapper lambdas have distinct source locations. Patterns are PA,
 * PAP and PAPP; the generic control identity-maps its first condition.
 *
 * <p>The brain case retains the priority, activity, top-level category and width of
 * adult fisherman WORK then CORE packages. OneShots become real declarative controls;
 * real Behavior and ORDERED Gate lifecycles remain. Gate children, durations, memory
 * inputs and callback bodies are synthetic. The fixture does not run original world
 * actions, sensors, TTL expiry, activity transitions or reentrant callbacks, and is
 * not evidence of whole-server speedup. The shared world shell supplies only game
 * time, a seeded random source and the default behavior tick-rate table.
 *
 * <p>Input phase is (time + owner index) modulo 32 or 64. Phase modulo five selects
 * all-success or a single failing PA(PP) condition; positions beyond a shape's arity
 * leave that shape successful. Values also change each phase. All four public memory
 * updates, public dispatch, accessor reads, synthetic mapper/body work and
 * ordered result consumption are timed. Fixture construction, the independent oracle,
 * per-controller status checks and formatting are outside timing.
 *
 * <p>Options use --key=value: --label=before --expected-server-jar=...,
 * --mode=calibrate|measure --case=all|pure-single|pure-multi|mixed|brain,
 * --phase=32|64 --iterations=N --reverse=false|true. Java 25 is required at runtime.
 * Calibrate starts at N (default 1), doubles until CPU >=200ms, prints a suggestion
 * and does not publish samples. For measure, N is mandatory and immutable: the parent
 * must choose the same N for matching before/after cases in ABBA, normally the maximum
 * suggestion. Each case runs 5 initial warmups, a >=200ms CPU qualification window,
 * 5 post-qualification warmups and 9 samples requiring CPU >=100ms and wall <=5s.
 * There is no retry, dropped sample or automatic change to formal iterations.
 * Case order shares a JVM's JIT profiles; --reverse only reverses case order.
 */
public final class BrainMemoryDispatchBenchmark {
    private static final int BRAINS = 2_000;
    private static final int WARMUPS = 5;
    private static final int SAMPLES = 9;
    private static final long CALIBRATION_CPU = 200_000_000L;
    private static final long SAMPLE_CPU = 100_000_000L;
    private static final long MAX_WALL = 5_000_000_000L;
    private static final long HASH_SEED = 0xcbf29ce484222325L;
    private static final long HASH_PRIME = 0x100000001b3L;
    private static final int AP3_A = 0;
    private static final int AP3_B = 1;
    private static final int AP3_C = 2;
    private static final int AP2 = 3;
    private static final int AP4 = 4;
    private static final int MAPPED = 5;
    private static final String[] SHAPES = {"ap3-a", "ap3-b", "ap3-c", "ap2", "ap4", "mapped-ap3"};
    private static final int[] ARITY = {3, 3, 3, 2, 4, 3};
    private static volatile long sink;

    // First accessed during fixture construction, after registry bootstrap.
    private static final class MemoryInputs {
        static final List<MemoryModuleType<Integer>> TYPES = List.of(
            MemoryModuleType.PLAY_DEAD_TICKS, MemoryModuleType.TEMPTATION_COOLDOWN_TICKS,
            MemoryModuleType.GAZE_COOLDOWN_TICKS, MemoryModuleType.LONG_JUMP_COOLDOWN_TICKS
        );
    }

    private BrainMemoryDispatchBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        for (Class<?> type : List.of(Brain.class, BehaviorBuilder.class, MemoryAccessor.class,
                OneShot.class, Behavior.class, GateBehavior.class, VillagerGoalPackages.class)) {
            requireOrigin(type, options.jar);
        }
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
                || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Current-thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        if (bean.getCurrentThreadCpuTime() < 0 || bean.getCurrentThreadAllocatedBytes() < 0) {
            throw new IllegalStateException("Counters are unavailable");
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Unsafe allocator = allocator();
        Holder<VillagerProfession> profession = BuiltInRegistries.VILLAGER_PROFESSION
            .getOrThrow(VillagerProfession.FISHERMAN);
        List<GoalPackage> topology = List.of(
            new GoalPackage(Activity.WORK, VillagerGoalPackages.getWorkPackage(profession, 0.5F, false)),
            new GoalPackage(Activity.CORE, VillagerGoalPackages.getCorePackage(profession, 0.5F))
        );
        List<Case> cases = new ArrayList<>();
        for (Case candidate : Case.values()) {
            if (options.selected.equals("all") || options.selected.equals(candidate.label)) {
                cases.add(candidate);
            }
        }
        if (options.reverse) {
            java.util.Collections.reverse(cases);
        }
        print("BRAIN_MEMORY_CONFIG label=%s jar=%s java=%s mode=%s phase=%d brains=%d "
                + "initialWarmup=5 postWarmup=5 samples=9 fixedIterations=%d reverse=%s "
                + "timedMemoryUpdates=true syntheticBody=true wholeServerEvidence=false",
            options.label, options.jar, System.getProperty("java.version"), options.mode,
            options.phase, BRAINS, options.iterations, options.reverse);
        for (Case selected : cases) {
            Population population = new Population(allocator, topology, selected, options.phase);
            population.verifyItems();
            if (options.mode.equals("calibrate")) {
                calibrate(options, population, bean);
            } else {
                measure(options, population, bean);
            }
        }
        print("BRAIN_MEMORY_DONE label=%s mode=%s cases=%d sink=%016x",
            options.label, options.mode, cases.size(), sink);
    }

    private static void calibrate(Options options, Population population, ThreadMXBean bean) {
        int iterations = options.iterations;
        warmup(population, bean, iterations);
        for (int candidate = 1; ; candidate++) {
            Window window = window(population, bean, iterations);
            report("CALIBRATION", options, population, candidate, iterations, window);
            if (window.cpu >= CALIBRATION_CPU) {
                print("BRAIN_MEMORY_SUGGEST label=%s case=%s phase=%d iterations=%d "
                        + "parentMustFixCommonIterations=true",
                    options.label, population.selected.label, options.phase, iterations);
                return;
            }
            if (iterations > Integer.MAX_VALUE / 2) {
                throw new IllegalStateException("Calibration iterations overflow");
            }
            iterations *= 2;
        }
    }

    private static void measure(Options options, Population population, ThreadMXBean bean) {
        int iterations = options.iterations;
        warmup(population, bean, iterations);
        Window qualification = window(population, bean, iterations);
        report("QUALIFICATION", options, population, 1, iterations, qualification);
        requireCpu(qualification, CALIBRATION_CPU, "qualification");
        warmup(population, bean, iterations);
        long[] cpus = new long[SAMPLES];
        long[] walls = new long[SAMPLES];
        long[] bytes = new long[SAMPLES];
        for (int round = 0; round < SAMPLES; round++) {
            Window sample = window(population, bean, iterations);
            // Print rejected windows too; no replacement or selective publication.
            report("SAMPLE", options, population, round + 1, iterations, sample);
            requireCpu(sample, SAMPLE_CPU, "sample " + (round + 1));
            cpus[round] = sample.cpu;
            walls[round] = sample.wall;
            bytes[round] = sample.bytes;
        }
        double operations = (double) iterations * BRAINS;
        print("BRAIN_MEMORY_MEDIAN label=%s case=%s phase=%d iterations=%d "
                + "cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f bytesPerBrainTick=%.4f "
                + "cpuMsPer2000=%.6f",
            options.label, population.selected.label, options.phase, iterations,
            median(cpus) / operations, median(walls) / operations, median(bytes) / operations,
            median(cpus) / iterations / 1_000_000.0);
    }

    private static void warmup(Population population, ThreadMXBean bean, int iterations) {
        for (int round = 0; round < WARMUPS; round++) {
            window(population, bean, iterations);
        }
    }

    private static Window window(Population population, ThreadMXBean bean, int iterations) {
        // The oracle advances only plain Java model state, never production controls.
        population.predict(iterations);
        population.actual.reset();
        long bytesStart = bean.getCurrentThreadAllocatedBytes();
        long wallStart = System.nanoTime();
        long cpuStart = bean.getCurrentThreadCpuTime();
        population.run(iterations, wallStart);
        long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
        long wall = System.nanoTime() - wallStart;
        long bytes = bean.getCurrentThreadAllocatedBytes() - bytesStart;
        population.check();
        if (cpu < 0 || wall <= 0 || wall > MAX_WALL || bytes < 0) {
            throw new IllegalStateException("Rejected window: cpuNs=" + cpu + ", wallNs=" + wall
                + ", allocatedBytes=" + bytes + ", iterations=" + iterations);
        }
        sink = population.actual.hash ^ population.actual.events;
        return new Window(cpu, wall, bytes, population.actual.hash, population.actual.events,
            population.actual.successes.clone(), population.actual.mappers.clone());
    }

    private static void requireCpu(Window window, long minimum, String stage) {
        if (window.cpu < minimum) {
            throw new IllegalStateException("Rejected " + stage + ": cpuNs=" + window.cpu
                + ", required=" + minimum + "; increase common iterations for both jars, no retry");
        }
    }

    private static void report(String kind, Options options, Population population, int round,
                               int iterations, Window window) {
        print("BRAIN_MEMORY_%s label=%s case=%s phase=%d round=%d iterations=%d brains=%d "
                + "cpuNs=%d wallNs=%d allocatedBytes=%d checksum=%016x events=%d successes=%s mappers=%s",
            kind, options.label, population.selected.label, options.phase, round, iterations, BRAINS,
            window.cpu, window.wall, window.bytes, window.hash, window.events,
            counts(window.successes), counts(window.mappers));
    }

    private static String counts(long[] counts) {
        StringBuilder result = new StringBuilder();
        for (int shape = 0; shape < SHAPES.length; shape++) {
            if (shape != 0) {
                result.append(',');
            }
            result.append(SHAPES[shape]).append(':').append(counts[shape]);
        }
        return result.toString();
    }

    // These three mapper and body lambda sites must stay distinct.
    private static OneShot<Villager> ap3A(int id, Trace trace) {
        return BehaviorBuilder.<Villager>create(instance -> instance.group(
            instance.present(MemoryInputs.TYPES.get(0)), instance.absent(MemoryInputs.TYPES.get(1)),
            instance.present(MemoryInputs.TYPES.get(2))
        ).apply(instance, (a, b, c) -> {
            trace.mapper(id, AP3_A);
            return (level, owner, time) -> trace.body(id, AP3_A, owner, time,
                3L * instance.get(a) + 5L * absent(b) + 7L * instance.get(c));
        }));
    }

    private static OneShot<Villager> ap3B(int id, Trace trace) {
        return BehaviorBuilder.<Villager>create(instance -> instance.group(
            instance.present(MemoryInputs.TYPES.get(0)), instance.absent(MemoryInputs.TYPES.get(1)),
            instance.present(MemoryInputs.TYPES.get(2))
        ).apply(instance, (a, b, c) -> {
            trace.mapper(id, AP3_B);
            return (level, owner, time) -> trace.body(id, AP3_B, owner, time,
                3L * instance.get(a) + 5L * absent(b) + 7L * instance.get(c));
        }));
    }

    private static OneShot<Villager> ap3C(int id, Trace trace) {
        return BehaviorBuilder.<Villager>create(instance -> instance.group(
            instance.present(MemoryInputs.TYPES.get(0)), instance.absent(MemoryInputs.TYPES.get(1)),
            instance.present(MemoryInputs.TYPES.get(2))
        ).apply(instance, (a, b, c) -> {
            trace.mapper(id, AP3_C);
            return (level, owner, time) -> trace.body(id, AP3_C, owner, time,
                3L * instance.get(a) + 5L * absent(b) + 7L * instance.get(c));
        }));
    }

    private static OneShot<Villager> declarative(int shape, int id, Trace trace) {
        return switch (shape) {
            case AP3_A -> ap3A(id, trace);
            case AP3_B -> ap3B(id, trace);
            case AP3_C -> ap3C(id, trace);
            case AP2 -> BehaviorBuilder.<Villager>create(instance -> instance.group(
                instance.present(MemoryInputs.TYPES.get(0)), instance.absent(MemoryInputs.TYPES.get(1))
            ).apply(instance, (a, b) -> {
                trace.mapper(id, AP2);
                return (level, owner, time) -> trace.body(id, AP2, owner, time,
                    3L * instance.get(a) + 5L * absent(b));
            }));
            case AP4 -> BehaviorBuilder.<Villager>create(instance -> instance.group(
                instance.present(MemoryInputs.TYPES.get(0)), instance.absent(MemoryInputs.TYPES.get(1)),
                instance.present(MemoryInputs.TYPES.get(2)), instance.present(MemoryInputs.TYPES.get(3))
            ).apply(instance, (a, b, c, d) -> {
                trace.mapper(id, AP4);
                return (level, owner, time) -> trace.body(id, AP4, owner, time,
                    3L * instance.get(a) + 5L * absent(b) + 7L * instance.get(c) + 11L * instance.get(d));
            }));
            case MAPPED -> BehaviorBuilder.<Villager>create(instance -> instance.group(
                instance.map(Function.identity(), instance.present(MemoryInputs.TYPES.get(0))),
                instance.absent(MemoryInputs.TYPES.get(1)), instance.present(MemoryInputs.TYPES.get(2))
            ).apply(instance, (a, b, c) -> {
                trace.mapper(id, MAPPED);
                return (level, owner, time) -> trace.body(id, MAPPED, owner, time,
                    3L * instance.get(a) + 5L * absent(b) + 7L * instance.get(c));
            }));
            default -> throw new IllegalArgumentException("Unknown shape " + shape);
        };
    }

    private static int absent(MemoryAccessor<Const.Mu<Unit>, Integer> accessor) {
        if (Const.unbox(accessor.value()) != Unit.INSTANCE) {
            throw new IllegalStateException("Invalid absent accessor");
        }
        return 1;
    }

    private static boolean invoke(OneShot<Villager> control, ServerLevel level, Villager owner, long time) {
        return control.trigger(level, owner, time);
    }

    private static int phase(int index, long time, int period) {
        return (int) ((time + index) & (period - 1));
    }

    private static int value(int index, int slot, int phase) {
        return 1_000 + (index % 1_024) * 256 + phase * 4 + slot;
    }

    private static boolean oracleDeclarative(int shape, int id, int index, long time, int period, Trace trace) {
        int phase = phase(index, time, period);
        int failure = phase % 5;
        trace.outcomes[shape][failure <= ARITY[shape] ? failure : 0]++;
        if (failure > 0 && failure <= ARITY[shape]) {
            return false;
        }
        trace.mapper(id, shape);
        long payload = 3L * value(index, 0, phase) + 5;
        if (ARITY[shape] >= 3) {
            payload += 7L * value(index, 2, phase);
        }
        if (ARITY[shape] == 4) {
            payload += 11L * value(index, 3, phase);
        }
        boolean accepted = (index + time + id) % 7 != 0;
        trace.recordBody(id, shape, time, payload, accepted);
        return accepted;
    }

    private enum Case {
        SINGLE("pure-single"), MULTI("pure-multi"), MIXED("mixed"), BRAIN("brain");

        final String label;

        Case(String label) {
            this.label = label;
        }

        int shape(int index, long time) {
            return switch (this) {
                case SINGLE -> AP3_A;
                case MULTI -> (int) ((time + index) % 3);
                case MIXED -> switch ((int) ((time + index) & 3)) {
                    case 0 -> AP2;
                    case 1 -> AP3_B;
                    case 2 -> AP4;
                    default -> MAPPED;
                };
                case BRAIN -> throw new IllegalStateException("Brain uses registered controls");
            };
        }
    }

    private static final class Population {
        final Case selected;
        final int period;
        final ProbeLevel level;
        final Trace actual = new Trace();
        final Trace expected = new Trace();
        final List<Fixture> fixtures = new ArrayList<>(BRAINS);
        final List<OneShot<Villager>> direct = new ArrayList<>();
        long actualTime;
        long oracleTime;

        Population(Unsafe allocator, List<GoalPackage> topology, Case selected, int period) throws Exception {
            this.selected = selected;
            this.period = period;
            this.level = (ProbeLevel) allocator.allocateInstance(ProbeLevel.class);
            this.level.randomSource = RandomSource.create(0L);
            this.level.config = (WorldConfiguration) allocator.allocateInstance(WorldConfiguration.class);
            this.level.config.tickRates = this.level.config.new TickRates();
            for (int shape = 0; shape < SHAPES.length; shape++) {
                this.direct.add(declarative(shape, shape + 1, this.actual));
            }
            for (int index = 0; index < BRAINS; index++) {
                this.fixtures.add(new Fixture(allocator, topology, selected, index, this.actual));
            }
        }

        void verifyItems() {
            for (int tick = 0; tick < this.period * 2; tick++) {
                this.level.time = ++this.actualTime;
                ++this.oracleTime;
                this.actual.time = this.actualTime;
                this.expected.time = this.oracleTime;
                for (Fixture fixture : this.fixtures) {
                    boolean predicted = this.predictItem(fixture);
                    boolean observed = this.runItem(fixture);
                    if (this.selected != Case.BRAIN && predicted != observed) {
                        throw new IllegalStateException("Return mismatch: owner=" + fixture.index + ", time=" + this.actualTime);
                    }
                    this.checkTrace();
                    fixture.checkStatuses();
                }
            }
            boolean[] used = switch (this.selected) {
                case SINGLE -> new boolean[] {true, false, false, false, false, false};
                case MULTI -> new boolean[] {true, true, true, false, false, false};
                case MIXED -> new boolean[] {false, true, false, true, true, true};
                case BRAIN -> new boolean[] {true, true, true, true, true, true};
            };
            for (int shape = 0; shape < SHAPES.length; shape++) {
                if (!used[shape]) {
                    continue;
                }
                for (int outcome = 0; outcome <= ARITY[shape]; outcome++) {
                    if (this.expected.outcomes[shape][outcome] == 0) {
                        throw new IllegalStateException("Missing success/failure coverage: " + SHAPES[shape] + "/" + outcome);
                    }
                }
                if (this.actual.successes[shape] == 0 || this.actual.mappers[shape] == 0) {
                    throw new IllegalStateException("Unexercised mapper/body: " + SHAPES[shape]);
                }
                print("BRAIN_MEMORY_COVERAGE case=%s phase=%d shape=%s oracleSuccessFail0to4=%s",
                    this.selected.label, this.period, SHAPES[shape], Arrays.toString(this.expected.outcomes[shape]));
            }
            if (this.selected == Case.BRAIN
                    && (this.actual.actions[5] == 0 || this.actual.actions[6] == 0 || this.actual.actions[7] == 0)) {
                throw new IllegalStateException("Missing Behavior start/tick/stop lifecycle");
            }
            print("BRAIN_MEMORY_PARITY case=%s phase=%d brains=%d ticks=%d "
                    + "perItemTrace=true perControllerStatus=true checksum=%016x events=%d",
                this.selected.label, this.period, BRAINS, this.period * 2, this.actual.hash, this.actual.events);
        }

        void predict(int iterations) {
            this.expected.reset();
            for (int tick = 0; tick < iterations; tick++) {
                this.expected.time = ++this.oracleTime;
                for (Fixture fixture : this.fixtures) {
                    this.predictItem(fixture);
                }
            }
        }

        boolean predictItem(Fixture fixture) {
            this.expected.owner = fixture.index;
            if (this.selected == Case.BRAIN) {
                fixture.predict(this.oracleTime, this.period, this.expected);
                return false;
            }
            int shape = this.selected.shape(fixture.index, this.oracleTime);
            boolean success = oracleDeclarative(shape, shape + 1, fixture.index, this.oracleTime, this.period, this.expected);
            this.expected.record(shape + 1, success ? 9 : 8, this.oracleTime, 0);
            return success;
        }

        void run(int iterations, long wallStart) {
            for (int tick = 0; tick < iterations; tick++) {
                this.level.time = ++this.actualTime;
                this.actual.time = this.actualTime;
                for (Fixture fixture : this.fixtures) {
                    this.runItem(fixture);
                }
                if (System.nanoTime() - wallStart > MAX_WALL) {
                    throw new IllegalStateException("Window exceeded 5s: case=" + this.selected.label + ", tick=" + tick);
                }
            }
            if (System.nanoTime() - wallStart > MAX_WALL) {
                throw new IllegalStateException("Final window wall check exceeded 5s");
            }
        }

        boolean runItem(Fixture fixture) {
            this.actual.owner = fixture.index;
            fixture.update(this.actualTime, this.period);
            if (this.selected == Case.BRAIN) {
                fixture.brain.tick(this.level, fixture.owner);
                return false;
            }
            int shape = this.selected.shape(fixture.index, this.actualTime);
            boolean success = invoke(this.direct.get(shape), this.level, fixture.owner, this.actualTime);
            this.actual.record(shape + 1, success ? 9 : 8, this.actualTime, 0);
            return success;
        }

        void checkTrace() {
            if (this.actual.hash != this.expected.hash || this.actual.events != this.expected.events
                    || !Arrays.equals(this.actual.successes, this.expected.successes)
                    || !Arrays.equals(this.actual.mappers, this.expected.mappers)
                    || !Arrays.equals(this.actual.actions, this.expected.actions)) {
                throw new IllegalStateException("Oracle mismatch: case=" + this.selected.label + ", time=" + this.actualTime
                    + ", owner=" + this.actual.owner + ", checksum=" + Long.toHexString(this.actual.hash)
                    + ", expected=" + Long.toHexString(this.expected.hash));
            }
        }

        void check() {
            if (this.actualTime != this.oracleTime) {
                throw new IllegalStateException("Oracle and production clocks differ");
            }
            this.checkTrace();
            for (Fixture fixture : this.fixtures) {
                fixture.checkStatuses();
            }
        }
    }

    private static final class Fixture {
        final int index;
        final Brain<Villager> brain = new Brain<>(MemoryInputs.TYPES, List.of(), ImmutableList.of(), () -> null);
        final ProbeVillager owner;
        final List<Node> nodes = new ArrayList<>();
        final List<Slot> startOrder = new ArrayList<>();
        final List<Slot> tickOrder = new ArrayList<>();
        int nextId;

        Fixture(Unsafe allocator, List<GoalPackage> topology, Case selected, int index, Trace trace) throws Exception {
            this.index = index;
            this.owner = (ProbeVillager) allocator.allocateInstance(ProbeVillager.class);
            this.owner.fixtureBrain = this.brain;
            this.owner.index = index;
            this.nextId = index * 1_000;
            if (selected != Case.BRAIN) {
                return;
            }
            int declaratives = 0;
            int behaviors = 0;
            int gates = 0;
            for (GoalPackage pack : topology) {
                ImmutableList.Builder<Pair<Integer, ? extends BehaviorControl<? super Villager>>> tasks = ImmutableList.builder();
                for (Pair<Integer, ? extends BehaviorControl<? super Villager>> task : pack.tasks) {
                    Node node;
                    if (task.getSecond() instanceof OneShot<?>) {
                        node = this.declarative(declaratives++ % SHAPES.length, trace);
                    } else if (task.getSecond() instanceof Behavior<?>) {
                        node = this.behavior(trace);
                        behaviors++;
                    } else if (task.getSecond() instanceof GateBehavior<?>) {
                        node = new Node(++this.nextId, Kind.GATE, -1);
                        node.runOne = (gates++ & 1) == 0;
                        node.children = List.of(this.declarative(declaratives++ % SHAPES.length, trace), this.behavior(trace));
                        node.actual = new GateBehavior<>(Map.of(), Set.of(), GateBehavior.OrderPolicy.ORDERED,
                            node.runOne ? GateBehavior.RunningPolicy.RUN_ONE : GateBehavior.RunningPolicy.TRY_ALL,
                            List.of(Pair.of(node.children.get(0).actual, 1), Pair.of(node.children.get(1).actual, 1)));
                        this.nodes.add(node);
                    } else {
                        throw new IllegalStateException("Unsupported real goal category: " + task.getSecond().getClass());
                    }
                    tasks.add(Pair.of(task.getFirst(), node.actual));
                    Slot slot = new Slot(task.getFirst(), pack.activity, node);
                    this.startOrder.add(slot);
                    this.tickOrder.add(slot);
                }
                this.brain.addActivity(pack.activity, tasks.build());
            }
            this.brain.setCoreActivities(Set.of(Activity.CORE));
            this.brain.setDefaultActivity(Activity.WORK);
            this.brain.useDefaultActivity();
            this.startOrder.sort(Comparator.comparingInt(Slot::priority).thenComparingInt(slot -> slot.activity.id));
            // Stable sort retains WORK-before-CORE registration within a priority.
            this.tickOrder.sort(Comparator.comparingInt(Slot::priority));
            if (declaratives < SHAPES.length || behaviors == 0 || gates < 2) {
                throw new IllegalStateException("Real WORK/CORE topology does not cover the required categories");
            }
            if (index == 0) {
                print("BRAIN_MEMORY_TOPOLOGY topSlots=%d declarativesIncludingGate=%d topBehaviors=%d topGates=%d "
                        + "activities=WORK,CORE gatePolicies=RUN_ONE,TRY_ALL sensors=0",
                    this.startOrder.size(), declaratives, behaviors, gates);
            }
        }

        Node declarative(int shape, Trace trace) {
            Node node = new Node(++this.nextId, Kind.DECLARATIVE, shape);
            node.actual = BrainMemoryDispatchBenchmark.declarative(shape, node.id, trace);
            this.nodes.add(node);
            return node;
        }

        Node behavior(Trace trace) {
            Node node = new Node(++this.nextId, Kind.BEHAVIOR, -1);
            node.actual = new ScheduledBehavior(node, trace);
            this.nodes.add(node);
            return node;
        }

        void update(long time, int period) {
            int phase = phase(this.index, time, period);
            int failure = phase % 5;
            for (int slot = 0; slot < MemoryInputs.TYPES.size(); slot++) {
                boolean present = slot == 1 ? failure == 2 : failure != slot + 1;
                if (present) {
                    this.brain.setMemory(MemoryInputs.TYPES.get(slot), Integer.valueOf(value(this.index, slot, phase)));
                } else {
                    this.brain.eraseMemory(MemoryInputs.TYPES.get(slot));
                }
            }
        }

        void predict(long time, int period, Trace trace) {
            for (Slot slot : this.startOrder) {
                if (!slot.node.running) {
                    slot.node.start(this.index, time, period, trace);
                }
            }
            for (Slot slot : this.tickOrder) {
                if (slot.node.running) {
                    slot.node.tick(this.index, time, trace);
                }
            }
        }

        void checkStatuses() {
            for (Node node : this.nodes) {
                boolean actual = node.actual.getStatus() == Behavior.Status.RUNNING;
                if (actual != node.running) {
                    throw new IllegalStateException("Lifecycle status mismatch: owner=" + this.index + ", node=" + node.id);
                }
            }
        }
    }

    private enum Kind {
        DECLARATIVE, BEHAVIOR, GATE
    }

    /** Independent lifecycle model: does not call any production control method. */
    private static final class Node {
        final int id;
        final Kind kind;
        final int shape;
        final int duration;
        final int period;
        BehaviorControl<Villager> actual;
        List<Node> children = List.of();
        boolean runOne;
        boolean running;
        long nextStart;
        long end;

        Node(int id, Kind kind, int shape) {
            this.id = id;
            this.kind = kind;
            this.shape = shape;
            this.duration = 3 + (id & 3);
            this.period = 12 + (id & 3);
            this.nextStart = 1 + Math.floorMod(id, 8);
        }

        boolean start(int index, long time, int phasePeriod, Trace trace) {
            if (this.kind == Kind.DECLARATIVE) {
                this.running = oracleDeclarative(this.shape, this.id, index, time, phasePeriod, trace);
                return this.running;
            }
            if (this.kind == Kind.BEHAVIOR) {
                boolean ready = time >= this.nextStart;
                trace.record(this.id, ready ? 4 : 3, time, 0);
                if (ready) {
                    this.running = true;
                    this.nextStart = time + this.period;
                    this.end = time + this.duration;
                    trace.record(this.id, 5, time, 0);
                }
                return ready;
            }
            this.running = true;
            for (Node child : this.children) {
                if (!child.running && child.start(index, time, phasePeriod, trace) && this.runOne) {
                    break;
                }
            }
            return true;
        }

        void tick(int index, long time, Trace trace) {
            if (this.kind == Kind.DECLARATIVE) {
                this.running = false;
            } else if (this.kind == Kind.BEHAVIOR) {
                if (time > this.end) {
                    this.running = false;
                    trace.record(this.id, 7, time, 0);
                } else {
                    trace.record(this.id, 6, time, 0);
                }
            } else {
                boolean anyRunning = false;
                for (Node child : this.children) {
                    if (child.running) {
                        child.tick(index, time, trace);
                    }
                    anyRunning |= child.running;
                }
                this.running = anyRunning;
            }
        }
    }

    private static final class ScheduledBehavior extends Behavior<Villager> {
        final Node descriptor;
        final Trace trace;
        long nextStart;

        ScheduledBehavior(Node descriptor, Trace trace) {
            super(Map.of(), descriptor.duration);
            this.descriptor = descriptor;
            this.trace = trace;
            this.nextStart = 1 + Math.floorMod(descriptor.id, 8);
        }

        @Override
        protected boolean checkExtraStartConditions(ServerLevel level, Villager owner) {
            boolean ready = level.getGameTime() >= this.nextStart;
            this.trace.record(this.descriptor.id, ready ? 4 : 3, level.getGameTime(), 0);
            return ready;
        }

        @Override
        protected void start(ServerLevel level, Villager owner, long time) {
            this.nextStart = time + this.descriptor.period;
            this.trace.record(this.descriptor.id, 5, time, 0);
        }

        @Override
        protected boolean canStillUse(ServerLevel level, Villager owner, long time) {
            return true;
        }

        @Override
        protected void tick(ServerLevel level, Villager owner, long time) {
            this.trace.record(this.descriptor.id, 6, time, 0);
        }

        @Override
        protected void stop(ServerLevel level, Villager owner, long time) {
            this.trace.record(this.descriptor.id, 7, time, 0);
        }
    }

    private static final class Trace {
        long hash = HASH_SEED;
        long events;
        long time;
        int owner;
        final long[] successes = new long[SHAPES.length];
        final long[] mappers = new long[SHAPES.length];
        final long[] actions = new long[10];
        final long[][] outcomes = new long[SHAPES.length][5];

        void reset() {
            this.hash = HASH_SEED;
            this.events = 0;
            Arrays.fill(this.successes, 0);
            Arrays.fill(this.mappers, 0);
            Arrays.fill(this.actions, 0);
            for (long[] counts : this.outcomes) {
                Arrays.fill(counts, 0);
            }
        }

        void mapper(int id, int shape) {
            this.mappers[shape]++;
            this.record(id, 1, this.time, shape);
        }

        boolean body(int id, int shape, Villager owner, long time, long payload) {
            boolean accepted = (((ProbeVillager) owner).index + time + id) % 7 != 0;
            this.recordBody(id, shape, time, payload, accepted);
            return accepted;
        }

        void recordBody(int id, int shape, long time, long payload, boolean accepted) {
            if (accepted) {
                this.successes[shape]++;
            }
            this.record(id, accepted ? 2 : 0, time, payload + 17L * shape);
        }

        void record(int id, int action, long time, long payload) {
            this.events++;
            this.actions[action]++;
            this.hash = (this.hash ^ this.owner) * HASH_PRIME;
            this.hash = (this.hash ^ ((long) id * 16 + action)) * HASH_PRIME;
            this.hash = (this.hash ^ time) * HASH_PRIME;
            this.hash = (this.hash ^ payload) * HASH_PRIME;
        }
    }

    private static final class ProbeLevel extends ServerLevel {
        long time;
        WorldConfiguration config;
        RandomSource randomSource;

        private ProbeLevel() {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Allocate the minimal world shell without starting a server");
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
        int index;

        private ProbeVillager() {
            super(EntityType.VILLAGER, null);
            throw new AssertionError("Allocate the minimal owner shell; Brain construction remains normal");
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

    private record GoalPackage(Activity activity,
                               ImmutableList<Pair<Integer, ? extends BehaviorControl<? super Villager>>> tasks) {
    }

    private record Slot(int priority, Activity activity, Node node) {
    }

    private record Window(long cpu, long wall, long bytes, long hash, long events,
                          long[] successes, long[] mappers) {
    }

    private record Options(String label, Path jar, String mode, String selected,
                           int phase, int iterations, boolean reverse) {
        static Options parse(String[] args) throws Exception {
            String label = "unlabeled";
            Path jar = null;
            String mode = "measure";
            String selected = "all";
            int phase = 64;
            int iterations = 1;
            boolean fixedIterations = false;
            boolean reverse = false;
            Set<String> seen = new java.util.HashSet<>();
            for (String argument : args) {
                int separator = argument.indexOf('=');
                if (!argument.startsWith("--") || separator <= 2 || separator == argument.length() - 1) {
                    throw new IllegalArgumentException("Expected --key=value: " + argument);
                }
                String key = argument.substring(2, separator);
                String value = argument.substring(separator + 1);
                if (!seen.add(key)) {
                    throw new IllegalArgumentException("Duplicate option: " + key);
                }
                switch (key) {
                    case "label" -> {
                        if (!value.matches("[A-Za-z0-9_.-]+")) {
                            throw new IllegalArgumentException("Label must be a single ASCII token");
                        }
                        label = value;
                    }
                    case "expected-server-jar" -> jar = Path.of(value).toRealPath();
                    case "mode" -> mode = value;
                    case "case" -> selected = value;
                    case "phase" -> phase = Integer.parseInt(value);
                    case "iterations" -> {
                        iterations = Integer.parseInt(value);
                        fixedIterations = true;
                    }
                    case "reverse" -> {
                        if (!value.equals("true") && !value.equals("false")) {
                            throw new IllegalArgumentException("--reverse must be true or false");
                        }
                        reverse = Boolean.parseBoolean(value);
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + key);
                }
            }
            boolean validCase = selected.equals("all");
            for (Case candidate : Case.values()) {
                validCase |= selected.equals(candidate.label);
            }
            if (Runtime.version().feature() != 25 || jar == null || !validCase
                    || !Set.of("calibrate", "measure").contains(mode) || (phase != 32 && phase != 64)
                    || iterations <= 0 || (mode.equals("measure") && !fixedIterations)) {
                throw new IllegalArgumentException("Java25, expected-server-jar, valid case/mode, phase32/64, "
                    + "positive iterations required; measure requires parent-selected fixed --iterations");
            }
            return new Options(label, jar, mode, selected, phase, iterations, reverse);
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

    private static double median(long[] values) {
        long[] copy = values.clone();
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static void print(String format, Object... values) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, values));
    }
}
