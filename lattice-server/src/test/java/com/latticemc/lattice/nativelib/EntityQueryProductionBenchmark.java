package com.latticemc.lattice.nativelib;

import com.latticemc.lattice.bridge.NativeGoalQuerySupport;
import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/**
 * Measures entity getters, column packing, ID lookup, query and caller consumption together.
 *
 * <p>Arguments: {@code [sorted|unsorted|both] [32,128,256,257,512,1024] [1|full|both]}.
 * Defaults are sorted, widths {@code 32,128,256,512,1024}, and both caps.
 * Select {@code 256,257} to compare the adjacent full-entry widths. Set
 * {@code -Dlattice.entityQueryProductionBenchmark.reverse=true} for reversed backend order.
 * Native access and the JNI library must already be configured by the runner; missing JNI
 * or FFM is a hard failure. This main method is deliberately not a JUnit test.
 *
 * <p>The production-sorted group calls the actual private Java fallback in
 * {@link NativeGoalQuerySupport} through a setup-resolved MethodHandle. Its three column
 * paths mirror that class's Scratch.fill/result/release and sortByDistance consumption,
 * while selecting the backend explicitly. The reference-unsorted group has no equivalent
 * production fallback: its direct path is a reverse entity traversal reference only.
 * Both groups query all built-in matches, apply the same pure Java predicate, materialize
 * the complete filtered list, and only then consume cap=1 or the full list.
 *
 * <p>Unsafe is used only during setup to allocate concrete Villagers without a world.
 * Setup initializes the fields read here and builds all inherited synched data using the
 * real definitions. Timed code uses unmodified production getters, never mocks, reflection
 * or Unsafe. The fixture is intentionally monomorphic, has no spectators, and all boxes
 * are inside the query area. It models already-collected candidates and a cheap predicate,
 * not world collection, entity construction, a full tick, or TargetingConditions.
 * Candidate permutations, reference points and predicate parameters vary between operations
 * and sample rounds; the same bounded inputs and reusable scratch serve all four paths.
 * ThreadLocal scratch acquisition and the automatic production backend selector are outside
 * this boundary. These explicit backend comparisons alone cannot establish selector policy.
 *
 * <p>Windows thread CPU counters can advance in 15.625ms steps. All four paths use common
 * iterations, calibrated to at least 200ms CPU on the fastest path. Five warmup rounds use
 * the calibrated iterations, followed by recalibration and nine measured rounds. Every
 * measured sample must cover at least 100ms CPU. Raw wall/CPU counters are reported;
 * zero CPU ticks are calibration hints only. A sample exceeding five seconds is rejected,
 * never truncated and scored as a shorter run.
 *
 * <p>Use the same compiled benchmark class and dependencies for before/after runs, replacing
 * only the production artifact. Every run checks the fallback's signature and all result
 * orders, including ties. Compilation and execution are the runner's responsibility.
 */
public final class EntityQueryProductionBenchmark {
    private static final Backend[] BACKENDS = Backend.values();
    private static final int PHASES = 64;
    private static final int WARMUPS = 5;
    private static final int SAMPLES = 9;
    private static final long CALIBRATION_CPU_NS = 200_000_000L;
    private static final long MIN_SAMPLE_CPU_NS = 100_000_000L;
    private static final long MAX_SAMPLE_WALL_NS = 5_000_000_000L;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static final Predicate<LivingEntity> BUILTIN =
        entity -> entity.isAlive() && !entity.isSpectator();
    private static volatile long blackhole;

    private EntityQueryProductionBenchmark() {}

    public static void main(String[] args) throws Throwable {
        if (args.length > 3) throw new IllegalArgumentException("Expected group, widths, cap");
        final String group = args.length > 0 ? args[0] : "sorted";
        final String capOption = args.length > 2 ? args[2] : "both";
        if (!List.of("sorted", "unsorted", "both").contains(group)) {
            throw new IllegalArgumentException("Group must be sorted, unsorted or both");
        }
        if (!List.of("1", "full", "both").contains(capOption)) {
            throw new IllegalArgumentException("Cap must be 1, full or both");
        }
        final int[] widths = args.length > 1
            ? Arrays.stream(args[1].split(",")).mapToInt(Integer::parseInt).toArray()
            : new int[] {32, 128, 256, 512, 1024};
        if (widths.length == 0 || widths.length > 6 || Arrays.stream(widths).distinct().count() != widths.length) {
            throw new IllegalArgumentException("Select one to six distinct supported widths");
        }
        for (int width : widths) {
            if (width != 32 && width != 128 && width != 256 && width != 257 && width != 512 && width != 1024) {
                throw new IllegalArgumentException("Unsupported width: " + width);
            }
        }

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        LatticeNative.ensureLoaded();
        if (!LatticeNative.isLoaded()) {
            throw new IllegalStateException("Native entity library unavailable: " + LatticeNative.failureReason());
        }
        final ThreadMXBean bean = measurementBean();
        final FixtureFactory factory = new FixtureFactory();
        final boolean reverse = Boolean.getBoolean("lattice.entityQueryProductionBenchmark.reverse");
        emit("java=%s cpu=%s reverse=%b group=%s warmup=%d samples=%d cpu-target-ns=%d cpu-min-ns=%d wall-limit-ns=%d",
            Runtime.version(), LatticeNative.cpuSummary(), reverse, group, WARMUPS, SAMPLES,
            CALIBRATION_CPU_NS, MIN_SAMPLE_CPU_NS, MAX_SAMPLE_WALL_NS);
        emit("boundary=real-villager-getters+packing+id-map+explicit-backend+predicate+list+post-predicate-cap-consumption");
        emit("sample,group,width,output-capacity,cap,stage,round,backend,iterations,wall-ns,cpu-ns,allocated-bytes,checksum");
        emit("summary,group,width,output-capacity,cap,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,cpu-p50-ns/op,cpu-p90-ns/op,bytes-p50/op,parity-checksum");
        for (int width : widths) {
            for (boolean sorted : new boolean[] {true, false}) {
                if (sorted && group.equals("unsorted") || !sorted && group.equals("sorted")) continue;
                for (int cap : new int[] {1, width}) {
                    if (cap == 1 && capOption.equals("full") || cap != 1 && capOption.equals("1")) continue;
                    int[] outputCapacities = sorted && width == 512 ? new int[] {512, 768} : new int[] {width};
                    for (int outputCapacity : outputCapacities) {
                        measure(new Probe(factory, width, outputCapacity, cap, sorted), bean, reverse);
                    }
                }
            }
        }
        emit("blackhole=%d", blackhole);
    }

    private static void measure(Probe probe, ThreadMXBean bean, boolean reverse) throws Throwable {
        final long parity = probe.verify();
        int iterations = calibrate(probe, bean, reverse, Math.max(64, 16_384 / probe.width), "calibrate-before-warmup");
        for (int round = 0; round < WARMUPS; ++round) {
            runRound(probe, bean, reverse, "warmup", round, iterations, null);
        }
        iterations = calibrate(probe, bean, reverse, iterations, "calibrate-after-warmup");
        final Sample[][] measured = new Sample[BACKENDS.length][SAMPLES];
        for (int round = 0; round < SAMPLES; ++round) {
            runRound(probe, bean, reverse, "measure", round, iterations, measured);
        }
        for (Backend backend : BACKENDS) {
            final Sample[] values = measured[backend.ordinal()];
            final double[] wall = new double[SAMPLES];
            final double[] cpu = new double[SAMPLES];
            final double[] bytes = new double[SAMPLES];
            for (int i = 0; i < SAMPLES; ++i) {
                wall[i] = (double) values[i].wallNanos / iterations;
                cpu[i] = (double) values[i].cpuNanos / iterations;
                bytes[i] = (double) values[i].allocatedBytes / iterations;
            }
            Arrays.sort(wall);
            Arrays.sort(cpu);
            Arrays.sort(bytes);
            emit("summary,%s,%d,%d,%s,%s,%d,%.2f,%.2f,%.2f,%.2f,%.2f,%d",
                probe.group(), probe.width, probe.outputCapacity, probe.capLabel(), probe.label(backend), iterations,
                wall[4], wall[8], cpu[4], cpu[8], bytes[4], parity);
        }
    }

    private static int calibrate(Probe probe, ThreadMXBean bean, boolean reverse,
                                 int initial, String stage) throws Throwable {
        int iterations = initial;
        for (int round = 0; round < 10; ++round) {
            final Sample[] values = runRound(probe, bean, reverse, stage, round, iterations, null);
            long minimumCpu = Long.MAX_VALUE;
            double factor = 1.25;
            for (Sample value : values) {
                minimumCpu = Math.min(minimumCpu, value.cpuNanos);
                // Zero coarse CPU ticks guide calibration only; they are never scored.
                final double estimate = value.cpuNanos > 0
                    ? (double) CALIBRATION_CPU_NS / value.cpuNanos
                    : 2.0 * CALIBRATION_CPU_NS / Math.max(1L, value.wallNanos);
                factor = Math.max(factor, estimate * 1.25);
            }
            if (minimumCpu >= CALIBRATION_CPU_NS) {
                emit("calibrated,%s,%d,%d,%s,stage=%s,iterations=%d,min-cpu-ns=%d",
                    probe.group(), probe.width, probe.outputCapacity, probe.capLabel(), stage, iterations, minimumCpu);
                return iterations;
            }
            final int next = (int) Math.min(MAX_ITERATIONS, Math.ceil(iterations * Math.min(16.0, factor)));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException("Common-iterations CPU calibration failed: " + probe.description());
    }

    private static Sample[] runRound(Probe probe, ThreadMXBean bean, boolean reverse, String stage,
                                     int round, int iterations, Sample[][] measured) throws Throwable {
        final int seed = (round * 11 + (stage.equals("measure") ? 29 : stage.equals("warmup") ? 7 : 43)) & (PHASES - 1);
        final long expected = probe.expectedChecksum(iterations, seed);
        final Sample[] values = new Sample[BACKENDS.length];
        for (int slot = 0; slot < BACKENDS.length; ++slot) {
            final int forward = (round + slot) % BACKENDS.length;
            final int index = reverse ? BACKENDS.length - 1 - forward : forward;
            final Backend backend = BACKENDS[index];
            final Sample value = sample(probe, bean, backend, iterations, seed);
            if (value.checksum != expected) {
                throw new AssertionError("Timed checksum mismatch: " + probe.description()
                    + " stage=" + stage + " round=" + round + " backend=" + backend
                    + " expected=" + expected + " actual=" + value.checksum);
            }
            blackhole = Long.rotateLeft(blackhole, 1) ^ value.checksum;
            emit("sample,%s,%d,%d,%s,%s,%d,%s,%d,%d,%d,%d,%d",
                probe.group(), probe.width, probe.outputCapacity, probe.capLabel(), stage, round, probe.label(backend),
                iterations, value.wallNanos, value.cpuNanos, value.allocatedBytes, value.checksum);
            if (measured != null) {
                if (value.cpuNanos < MIN_SAMPLE_CPU_NS) {
                    throw new IllegalStateException("CPU sample below 100ms; no summary accepted: "
                        + probe.description() + " backend=" + backend + " cpu-ns=" + value.cpuNanos);
                }
                measured[index][round] = value;
            }
            values[index] = value;
        }
        return values;
    }

    private static Sample sample(Probe probe, ThreadMXBean bean, Backend backend,
                                  int iterations, int seed) throws Throwable {
        final long threadId = Thread.currentThread().threadId();
        final long beforeBytes = bean.getThreadAllocatedBytes(threadId);
        final long beforeCpu = bean.getCurrentThreadCpuTime();
        final long start = System.nanoTime();
        if (beforeBytes < 0 || beforeCpu < 0) throw new IllegalStateException("Measurement counter unavailable");
        long consumed = 0;
        for (int base = 0; base < iterations; base += 64) {
            final int end = Math.min(iterations, base + 64);
            for (int i = base; i < end; ++i) {
                final Input input = probe.inputs[(i + seed) & (PHASES - 1)];
                consumed = consumed * 31 + probe.consume(probe.query(backend, input), input);
            }
            if (System.nanoTime() - start > MAX_SAMPLE_WALL_NS) {
                throw new IllegalStateException("Sample exceeded 5s; aborted without scoring: "
                    + probe.description() + " backend=" + backend + " iterations=" + iterations);
            }
        }
        final long wall = System.nanoTime() - start;
        final long cpu = bean.getCurrentThreadCpuTime() - beforeCpu;
        final long bytes = bean.getThreadAllocatedBytes(threadId) - beforeBytes;
        if (wall > MAX_SAMPLE_WALL_NS || cpu < 0 || bytes < 0) {
            throw new IllegalStateException("Invalid sample counters: " + probe.description() + " backend=" + backend);
        }
        return new Sample(wall, cpu, bytes, consumed);
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        return bean;
    }

    private record Sample(long wallNanos, long cpuNanos, long allocatedBytes, long checksum) {}

    private enum Backend { DIRECT_JAVA, JAVA_COLUMNS, JNI, FFM }

    private record Input(List<LivingEntity> candidates, double x, double y, double z,
                         Predicate<LivingEntity> filter) {}

    private record Filter(double x, double y, double z, double radiusSquared, int salt,
                          int rejectId) implements Predicate<LivingEntity> {
        @Override
        public boolean test(LivingEntity entity) {
            return entity.isAlive() && !entity.isSpectator() && entity.getId() != this.rejectId
                && ((entity.getId() + this.salt) & 7) != 0
                && entity.distanceToSqr(this.x, this.y, this.z) <= this.radiusSquared;
        }
    }

    private static final class Probe {
        private final FixtureFactory factory;
        private final int width;
        private final int outputCapacity;
        private final int cap;
        private final boolean sorted;
        private final Input[] inputs = new Input[PHASES];
        private final long[] expectedHashes = new long[PHASES];
        private final Int2ObjectOpenHashMap<LivingEntity> byId = new Int2ObjectOpenHashMap<>();
        private final int[] ids;
        private final int[] types;
        private final double[] positions;
        private final double[] boxes;
        private final boolean[] alive;
        private final boolean[] spectators;
        private final int[] outputIds;
        private final double[] distances;
        private int lastMatches;

        private Probe(FixtureFactory factory, int width, int outputCapacity, int cap, boolean sorted) throws Throwable {
            this.factory = factory;
            this.width = width;
            this.outputCapacity = outputCapacity;
            this.cap = cap;
            this.sorted = sorted;
            this.ids = new int[width];
            this.types = new int[width];
            this.positions = new double[width * NativeEntityQuery.POSITION_STRIDE];
            this.boxes = new double[width * NativeEntityQuery.AABB_STRIDE];
            this.alive = new boolean[width];
            this.spectators = new boolean[width];
            this.outputIds = new int[outputCapacity];
            this.distances = sorted ? new double[outputCapacity * 2] : null;
            this.byId.ensureCapacity(width);
            final List<LivingEntity> entities = new ArrayList<>(width);
            for (int i = 0; i < width; ++i) entities.add(factory.create(i));
            for (int phase = 0; phase < PHASES; ++phase) {
                final List<LivingEntity> candidates = new ArrayList<>(entities);
                Collections.shuffle(candidates, new Random(81721L + phase * 131L));
                final double x = (phase % 9 - 4) * 0.25;
                final double y = (phase % 3) * 0.125;
                final double z = (phase % 11 - 5) * 0.25;
                final Input builtinInput = new Input(candidates, x, y, z, BUILTIN);
                final List<LivingEntity> builtin = this.direct(builtinInput);
                if (builtin.isEmpty()) throw new AssertionError("Empty built-in fixture");
                // Reject the first built-in match: pre-predicate cap=1 must fail parity.
                final Filter filter = new Filter(x, y, z, phase % 2 == 0 ? 400.0 : 576.0,
                    phase, builtin.getFirst().getId());
                this.inputs[phase] = new Input(candidates, x, y, z, filter);
            }
        }

        private String group() {
            return this.sorted ? "production-sorted" : "reference-unsorted";
        }

        private String capLabel() {
            return this.cap == 1 ? "1" : "full";
        }

        private String label(Backend backend) {
            return backend == Backend.DIRECT_JAVA
                ? this.sorted ? "DIRECT_JAVA_PRODUCTION_FALLBACK" : "DIRECT_JAVA_UNSORTED_REFERENCE"
                : backend.name();
        }

        private String description() {
            return this.group() + " width=" + this.width + " output-capacity=" + this.outputCapacity
                + " cap=" + this.capLabel();
        }

        private List<LivingEntity> direct(Input input) throws Throwable {
            if (this.sorted) return this.factory.sorted(input);
            final List<LivingEntity> result = new ArrayList<>(input.candidates.size());
            for (int i = input.candidates.size() - 1; i >= 0; --i) {
                final LivingEntity entity = input.candidates.get(i);
                if (input.filter.test(entity)) result.add(entity);
            }
            return result;
        }

        private List<LivingEntity> query(Backend backend, Input input) throws Throwable {
            if (backend == Backend.DIRECT_JAVA) return this.direct(input);
            try {
                this.fill(input.candidates);
                // maxResults=0 and width-sized outputs deliberately precede the Java predicate.
                final int matches = switch (backend) {
                    case JAVA_COLUMNS -> NativeEntityQuery.javaQuery(-64, -8, -64, 64, 16, 64,
                        this.ids, this.types, this.positions, this.boxes, this.alive, this.spectators,
                        null, NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC, -1,
                        this.sorted, 0, input.x, input.y, input.z, this.outputIds, this.distances);
                    case JNI -> NativeEntityQuery.queryJniCounted(-64, -8, -64, 64, 16, 64,
                        this.ids, this.types, this.positions, this.boxes, this.alive, this.spectators, this.width,
                        null, 3, -1, this.sorted, 0, input.x, input.y, input.z, this.outputIds, this.distances);
                    case FFM -> NativeEntityQuery.queryFfmCounted(-64, -8, -64, 64, 16, 64,
                        this.ids, this.types, this.positions, this.boxes, this.alive, this.spectators, this.width,
                        null, 3, -1, this.sorted, 0, input.x, input.y, input.z, this.outputIds, this.distances);
                    default -> throw new AssertionError(backend);
                };
                if (matches < 0 || matches > this.width) {
                    throw new IllegalStateException("Requested " + backend + " unavailable or invalid count=" + matches);
                }
                this.lastMatches = matches;
                final List<LivingEntity> result = new ObjectArrayList<>(matches);
                for (int i = 0; i < matches; ++i) {
                    final LivingEntity candidate = this.byId.get(this.outputIds[i]);
                    if (candidate != null && input.filter.test(candidate)) result.add(candidate);
                }
                return result;
            } finally {
                this.byId.clear();
            }
        }

        private void fill(List<LivingEntity> candidates) {
            int count = 0;
            // Keep getter order and reverse traversal aligned with production Scratch.fill.
            for (int i = candidates.size() - 1; i >= 0; --i) {
                final LivingEntity entity = candidates.get(i);
                final AABB box = entity.getBoundingBox();
                this.byId.put(entity.getId(), entity);
                this.set(count++, entity.getId(), BuiltInRegistries.ENTITY_TYPE.getId(entity.getType()),
                    entity.getX(), entity.getY(), entity.getZ(),
                    box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ,
                    entity.isAlive(), entity.isSpectator());
            }
        }

        private void set(int index, int id, int typeId, double x, double y, double z,
                         double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                         boolean isAlive, boolean isSpectator) {
            this.ids[index] = id;
            this.types[index] = typeId;
            final int positionBase = index * NativeEntityQuery.POSITION_STRIDE;
            this.positions[positionBase] = x;
            this.positions[positionBase + 1] = y;
            this.positions[positionBase + 2] = z;
            final int boxBase = index * NativeEntityQuery.AABB_STRIDE;
            this.boxes[boxBase] = minX;
            this.boxes[boxBase + 1] = minY;
            this.boxes[boxBase + 2] = minZ;
            this.boxes[boxBase + 3] = maxX;
            this.boxes[boxBase + 4] = maxY;
            this.boxes[boxBase + 5] = maxZ;
            this.alive[index] = isAlive;
            this.spectators[index] = isSpectator;
        }

        private long consume(List<LivingEntity> result, Input input) {
            long hash = result.size();
            final int count = Math.min(this.cap, result.size());
            for (int i = 0; i < count; ++i) {
                final LivingEntity entity = result.get(i);
                hash = hash * 31 + entity.getId();
                hash = hash * 31 + Double.doubleToRawLongBits(entity.distanceToSqr(input.x, input.y, input.z));
                hash = hash * 31 + Float.floatToRawIntBits(entity.getHealth());
            }
            return hash;
        }

        private long expectedChecksum(int iterations, int seed) {
            long hash = 0;
            for (int i = 0; i < iterations; ++i) {
                hash = hash * 31 + this.expectedHashes[(i + seed) & (PHASES - 1)];
            }
            return hash;
        }

        private long verify() throws Throwable {
            long parity = 0;
            for (int phase = 0; phase < PHASES; ++phase) {
                final Input input = this.inputs[phase];
                final List<LivingEntity> expected = this.direct(input);
                final List<LivingEntity> rawExpected = this.direct(
                    new Input(input.candidates, input.x, input.y, input.z, BUILTIN));
                if (expected.isEmpty() || rawExpected.getFirst() == expected.getFirst()) {
                    throw new AssertionError("Fixture must accept a later match after rejecting the first");
                }
                final long expectedHash = this.consume(expected, input);
                this.expectedHashes[phase] = expectedHash;
                parity = parity * 31 + expectedHash;
                for (Backend backend : BACKENDS) {
                    final List<LivingEntity> actual = this.query(backend, input);
                    if (actual.size() != expected.size()) {
                        throw new AssertionError(this.description() + " phase=" + phase + " count " + backend);
                    }
                    for (int i = 0; i < expected.size(); ++i) {
                        final LivingEntity wanted = expected.get(i);
                        final LivingEntity found = actual.get(i);
                        if (found != wanted || found.getId() != wanted.getId()
                            || Double.doubleToRawLongBits(found.distanceToSqr(input.x, input.y, input.z))
                                != Double.doubleToRawLongBits(wanted.distanceToSqr(input.x, input.y, input.z))) {
                            throw new AssertionError(this.description() + " phase=" + phase + " result=" + i + " " + backend);
                        }
                    }
                    if (this.consume(actual, input) != expectedHash) {
                        throw new AssertionError("Consumption parity " + backend);
                    }
                    if (backend != Backend.DIRECT_JAVA) this.verifyRaw(rawExpected, input, backend, phase);
                    if (!this.byId.isEmpty()) throw new AssertionError("Scratch map not released");
                }
            }
            emit("parity,%s,%d,%d,%s,phases=%d,checksum=%d,JNI=required,FFM=required",
                this.group(), this.width, this.outputCapacity, this.capLabel(), PHASES, parity);
            return parity;
        }

        private void verifyRaw(List<LivingEntity> expected, Input input, Backend backend, int phase) {
            if (this.lastMatches != expected.size()) throw new AssertionError("Raw count " + backend);
            for (int i = 0; i < expected.size(); ++i) {
                final LivingEntity entity = expected.get(i);
                if (this.outputIds[i] != entity.getId()
                    || this.sorted && Double.doubleToRawLongBits(this.distances[i])
                        != Double.doubleToRawLongBits(entity.distanceToSqr(input.x, input.y, input.z))) {
                    throw new AssertionError(this.description() + " phase=" + phase + " raw-result=" + i + " " + backend);
                }
            }
        }
    }

    private static final class FixtureFactory {
        private final Unsafe allocator;
        private final MethodHandle defineData;
        private final MethodHandle fallback;
        private final Field type = field(Entity.class, "type");
        private final Field position = field(Entity.class, "position");
        private final Field box = field(Entity.class, "bb");
        private final Field entityData = field(Entity.class, "entityData");
        private final Field dead = field(LivingEntity.class, "dead");

        private FixtureFactory() throws ReflectiveOperationException {
            final Field unsafe = field(Unsafe.class, "theUnsafe");
            this.allocator = (Unsafe) unsafe.get(null);
            this.defineData = MethodHandles.privateLookupIn(Villager.class, MethodHandles.lookup())
                .findVirtual(Villager.class, "defineSynchedData",
                    MethodType.methodType(void.class, SynchedEntityData.Builder.class));
            this.fallback = MethodHandles.privateLookupIn(NativeGoalQuerySupport.class, MethodHandles.lookup())
                .findStatic(NativeGoalQuerySupport.class, "lattice$sortByDistanceFallback",
                    MethodType.methodType(List.class, List.class, double.class, double.class, double.class, Predicate.class));
        }

        @SuppressWarnings("unchecked")
        private List<LivingEntity> sorted(Input input) throws Throwable {
            return (List<LivingEntity>) this.fallback.invokeExact(
                input.candidates, input.x, input.y, input.z, input.filter);
        }

        private Villager create(int index) throws Throwable {
            final Villager entity = (Villager) this.allocator.allocateInstance(Villager.class);
            this.type.set(entity, EntityType.VILLAGER);
            entity.setId(10_000 + index * 17);
            // Adjacent entities share coordinates to exercise stable equal-distance ordering.
            final int pair = index / 2;
            final double x = (pair * 37 % 101 - 50) * 0.375;
            final double y = (pair % 7) * 0.125;
            final double z = (pair * 53 % 103 - 51) * 0.375;
            this.position.set(entity, new Vec3(x, y, z));
            this.box.set(entity, new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.95, z + 0.3));
            final SynchedEntityData.Builder builder = new SynchedEntityData.Builder(entity);
            defineBase(builder, "DATA_SHARED_FLAGS_ID", (byte) 0);
            defineBase(builder, "DATA_AIR_SUPPLY_ID", 300);
            defineBase(builder, "DATA_CUSTOM_NAME_VISIBLE", false);
            defineBase(builder, "DATA_CUSTOM_NAME", Optional.empty());
            defineBase(builder, "DATA_SILENT", false);
            defineBase(builder, "DATA_NO_GRAVITY", false);
            defineBase(builder, "DATA_POSE", Pose.STANDING);
            defineBase(builder, "DATA_TICKS_FROZEN", 0);
            this.defineData.invokeExact(entity, builder);
            this.entityData.set(entity, builder.build());
            this.dead.setBoolean(entity, index % 17 == 0);
            if (entity.getType() != EntityType.VILLAGER || entity.getX() != x || entity.getY() != y || entity.getZ() != z
                || entity.getBoundingBox() == null || entity.getHealth() != 1.0F
                || entity.isAlive() != (index % 17 != 0) || entity.isSpectator()) {
                throw new AssertionError("Real entity fixture initialization failed at " + index);
            }
            return entity;
        }

        @SuppressWarnings("unchecked")
        private static <T> void defineBase(SynchedEntityData.Builder builder, String name, T value)
            throws ReflectiveOperationException {
            builder.define((EntityDataAccessor<T>) field(Entity.class, name).get(null), value);
        }

        private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
            final Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
    }

    private static void emit(String format, Object... values) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, values));
    }
}
