package com.latticemc.lattice.nativelib;

import com.latticemc.lattice.nativelib.NativeApproachTargetSampler.ForeignSamplers;
import com.latticemc.lattice.nativelib.NativeApproachTargetSampler.PreferredDistanceSampler;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Random;

/**
 * Direct Java/JNI/FFM sampler comparison, including caller packing and selected-target consumption.
 *
 * <p>Arguments: families widths obstacles input buffers. Families accept comma-separated
 * approach,flee,home,water or all; widths accept 5,8,32,128,154,155,157,158,170,171,256 or all; obstacles
 * accept 0,8,64 or all. Input is reuse,deform,both; buffers is fresh,reused,both.
 * Defaults: approach 128 8 both fresh. Water always uses zero obstacles.
 * At most 24 shapes may be selected per process; split larger matrices into separate runs.</p>
 *
 * <p>Widths 154/155 straddle the 4KiB FFM buffer with eight obstacles (4080/4104 bytes).
 * Five initial warmup rounds precede independent backend CPU calibration, followed by five
 * further warmup rounds and nine measured rounds. Each calibration candidate must pass three
 * consecutive checksum-verified windows at the same iteration count, each with at least 300ms
 * thread CPU time. Otherwise the count grows from the minimum CPU time across those windows,
 * capped at 20,000,000 iterations and eight candidates. Every window must finish within 5s wall
 * time; every measured round must reach 100ms CPU time or the run fails without resampling.
 * Individual calibration and measured window timings go to stderr.</p>
 *
 * <p>Compile with Java 21; execution requires Java 25, the Java 25 implementation on the
 * classpath, the real native library, and --enable-native-access=ALL-UNNAMED.
 * Run again with -Dlattice.entityFfmBenchmark.reverse=true for the opposite backend order.
 * The production request-size gate is bypassed, never changed.</p>
 */
public final class EntityTargetSamplerBenchmark {
    private static final ThreadMXBean COUNTERS = counters();
    private static final Backend[] BACKENDS = Backend.values();
    private static final int[] WIDTHS = {5, 8, 32, 128, 154, 155, 157, 158, 170, 171, 256};
    private static final int[] OBSTACLES = {0, 8, 64};
    private static final int WARMUP_ROUNDS = 5;
    private static final int MEASURE_ROUNDS = 9;
    private static final int CALIBRATION_WINDOWS = 3;
    private static final int PARITY_SAMPLES = 64;
    private static final int MAX_SHAPES = 24;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static final long MIN_SAMPLE_CPU_NS = 100_000_000L;
    private static final long TARGET_SAMPLE_CPU_NS = 300_000_000L;
    private static final long MAX_SAMPLE_WALL_NS = 5_000_000_000L;
    private static volatile long checksum;

    private EntityTargetSamplerBenchmark() {}

    public static void main(String[] args) {
        if (args.length > 5) throw new IllegalArgumentException("Expected: families widths obstacles input buffers");
        final Family[] families = args.length > 0 ? families(args[0]) : new Family[] {Family.APPROACH};
        final int[] widths = args.length > 1 ? counts(args[1], WIDTHS) : new int[] {128};
        final int[] obstacles = args.length > 2 ? counts(args[2], OBSTACLES) : new int[] {8};
        final Input[] inputs = switch (args.length > 3 ? args[3] : "both") {
            case "reuse" -> new Input[] {Input.REUSE};
            case "deform" -> new Input[] {Input.DEFORM};
            case "both" -> Input.values();
            default -> throw new IllegalArgumentException("Input must be reuse, deform or both");
        };
        final Buffers[] buffers = switch (args.length > 4 ? args[4] : "fresh") {
            case "fresh" -> new Buffers[] {Buffers.FRESH};
            case "reused" -> new Buffers[] {Buffers.REUSED};
            case "both" -> Buffers.values();
            default -> throw new IllegalArgumentException("Buffers must be fresh, reused or both");
        };
        final int shapes = Arrays.stream(families).mapToInt(family -> family == Family.WATER ? 1 : obstacles.length)
            .sum() * widths.length * inputs.length * buffers.length;
        if (shapes > MAX_SHAPES) {
            throw new IllegalArgumentException("Selected " + shapes + " shapes; limit is " + MAX_SHAPES
                + ". Select fewer families, widths, obstacles or modes per process.");
        }
        final ForeignSamplers foreign = requireCapabilities();
        final boolean reverse = Boolean.getBoolean("lattice.entityFfmBenchmark.reverse");
        System.err.printf(Locale.ROOT, "java=%s cpu=%s reverse=%b shapes=%d%n",
            Runtime.version(), LatticeNative.cpuSummary(), reverse, shapes);
        verifyTies(foreign);
        System.out.println("family,width,obstacles,input,buffers,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,"
            + "cpu-p50-ns/op,cpu-p90-ns/op,bytes/op,checksum,parity-checksum");
        for (Family family : families) {
            for (int width : widths) {
                for (int count : family == Family.WATER ? new int[] {0} : obstacles) {
                    for (Input input : inputs) {
                        for (Buffers storage : buffers) {
                            measure(new Probe(family, width, count, input, storage, foreign), reverse);
                        }
                    }
                }
            }
        }
        System.err.println("checksum=" + checksum);
    }

    private static ThreadMXBean counters() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)) {
            throw new IllegalStateException("Thread allocation counter unavailable");
        }
        return bean;
    }

    private static ForeignSamplers requireCapabilities() {
        if (Runtime.version().feature() < 25 || !LatticeNative.isEntityFfmAllowed()) {
            throw new IllegalStateException("All four FFM samplers require Java 25 and enabled native access");
        }
        LatticeNative.ensureLoaded();
        if (!LatticeNative.isLoaded()) throw new IllegalStateException("Native library unavailable: " + LatticeNative.failureReason());
        final ForeignSamplers foreign = Objects.requireNonNull(
            NativeApproachTargetSampler.foreignSamplers(), "TargetSamplersFfm unavailable");
        Objects.requireNonNull(foreign.approach(), "Missing lattice_approach_target_v1");
        Objects.requireNonNull(foreign.flee(), "Missing lattice_flee_target_v1");
        Objects.requireNonNull(foreign.home(), "Missing lattice_home_target_v1");
        Objects.requireNonNull(foreign.water(), "Missing lattice_water_target_v1");
        if (!COUNTERS.isThreadAllocatedMemorySupported() || !COUNTERS.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread allocation and CPU counters are required");
        }
        COUNTERS.setThreadAllocatedMemoryEnabled(true);
        COUNTERS.setThreadCpuTimeEnabled(true);
        return foreign;
    }

    private static Family[] families(String text) {
        if (text.equals("all")) return Family.values();
        return Arrays.stream(text.split(",", -1))
            .map(name -> Family.valueOf(name.toUpperCase(Locale.ROOT))).distinct().toArray(Family[]::new);
    }

    private static int[] counts(String text, int[] allowed) {
        if (text.equals("all")) return allowed.clone();
        return Arrays.stream(text.split(",", -1)).mapToInt(Integer::parseInt).peek(value -> {
            if (Arrays.stream(allowed).noneMatch(candidate -> candidate == value)) {
                throw new IllegalArgumentException("Unsupported shape size: " + value);
            }
        }).distinct().toArray();
    }

    private static void verifyTies(ForeignSamplers foreign) {
        for (Family family : Family.values()) {
            final Probe probe = new Probe(family, 8, 0, Input.REUSE, Buffers.REUSED, foreign);
            Arrays.fill(probe.points, new Point(1, 0, 1, true));
            for (Backend backend : BACKENDS) {
                probe.run(backend, 0);
                if (probe.index != 0) throw new AssertionError(family + " " + backend + " must keep the first equal score");
            }
        }
    }

    private static long verify(Probe probe, long[] queryHashes) {
        long parityChecksum = 0;
        for (int sample = 0; sample < PARITY_SAMPLES; ++sample) {
            final long expected = probe.run(Backend.JAVA, sample);
            queryHashes[sample] = expected;
            final int index = probe.index;
            final long score = probe.scoreBits;
            parityChecksum = parityChecksum * 31 + expected;
            for (Backend backend : new Backend[] {Backend.JNI, Backend.FFM}) {
                final long actual = probe.run(backend, sample);
                if (probe.index != index || probe.scoreBits != score || actual != expected) {
                    throw new AssertionError(probe.label() + " " + backend + " parity sample=" + sample
                        + " index=" + probe.index + " expected=" + index + " score-bits=" + probe.scoreBits + " expected=" + score);
                }
            }
        }
        return parityChecksum;
    }

    private static void measure(Probe probe, boolean reverse) {
        final long[] queryHashes = new long[PARITY_SAMPLES];
        final long parityChecksum = verify(probe, queryHashes);
        final int seed = Math.max(1_000, 50_000 / probe.width);
        final long seedChecksum = expectedChecksum(queryHashes, seed);
        for (int round = 0; round < WARMUP_ROUNDS; ++round) {
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                final Backend backend = ordered(round, slot, reverse);
                final Sample result = sample(probe, backend, seed);
                requireChecksum(probe, backend, result, seedChecksum);
                checksum += result.consumed;
            }
        }
        final int[] iterations = new int[BACKENDS.length];
        final long[] expectedChecksums = new long[BACKENDS.length];
        for (int slot = 0; slot < BACKENDS.length; ++slot) {
            final Backend backend = ordered(0, slot, reverse);
            final int i = backend.ordinal();
            iterations[i] = calibrate(probe, backend, seed, queryHashes);
            expectedChecksums[i] = expectedChecksum(queryHashes, iterations[i]);
        }
        final double[][] wall = new double[BACKENDS.length][MEASURE_ROUNDS];
        final double[][] cpu = new double[BACKENDS.length][MEASURE_ROUNDS];
        final double[][] bytes = new double[BACKENDS.length][MEASURE_ROUNDS];
        final long[] sums = new long[BACKENDS.length];
        for (int round = -WARMUP_ROUNDS; round < MEASURE_ROUNDS; ++round) {
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                final Backend backend = ordered(round + WARMUP_ROUNDS, slot, reverse);
                final int i = backend.ordinal();
                final int count = iterations[i];
                final Sample result = sample(probe, backend, count);
                requireChecksum(probe, backend, result, expectedChecksums[i]);
                checksum += result.consumed;
                sums[i] = result.consumed;
                if (round >= 0) {
                    System.err.printf(Locale.ROOT,
                        "sample %s backend=%s round=%d iterations=%d cpu-ns=%d wall-ns=%d bytes=%d checksum=%d%n",
                        probe.label(), backend, round + 1, count, result.cpuNanos, result.nanos,
                        result.bytes, result.consumed);
                    if (result.cpuNanos < MIN_SAMPLE_CPU_NS) {
                        throw new IllegalStateException(probe.label() + " " + backend + " CPU sample too short: "
                            + result.cpuNanos + "ns; no result accepted (iterations=" + count + ")");
                    }
                    wall[i][round] = (double) result.nanos / count;
                    cpu[i][round] = (double) result.cpuNanos / count;
                    bytes[i][round] = (double) result.bytes / count;
                }
            }
        }
        for (Backend backend : BACKENDS) {
            final int i = backend.ordinal();
            Arrays.sort(wall[i]);
            Arrays.sort(cpu[i]);
            Arrays.sort(bytes[i]);
            final int p90 = (int) Math.ceil(MEASURE_ROUNDS * 0.9) - 1;
            System.out.printf(Locale.ROOT, "%s,%d,%d,%s,%s,%s,%d,%.2f,%.2f,%.2f,%.2f,%.1f,%d,%d%n",
                probe.family, probe.width, probe.obstacleCount, probe.input, probe.buffers, backend, iterations[i],
                wall[i][MEASURE_ROUNDS / 2], wall[i][p90], cpu[i][MEASURE_ROUNDS / 2], cpu[i][p90],
                bytes[i][MEASURE_ROUNDS / 2], sums[i], parityChecksum);
        }
    }

    private static long expectedChecksum(long[] queryHashes, int iterations) {
        long expected = 0;
        for (int i = 0; i < iterations; ++i) {
            expected = expected * 31 + queryHashes[i & (PARITY_SAMPLES - 1)];
        }
        return expected;
    }

    private static void requireChecksum(Probe probe, Backend backend, Sample result, long expected) {
        if (result.consumed != expected) {
            throw new AssertionError(probe.label() + " " + backend + " timed checksum=" + result.consumed
                + " expected=" + expected);
        }
    }

    private static int calibrate(Probe probe, Backend backend, int seed, long[] queryHashes) {
        int iterations = seed;
        for (int round = 0; round < 8; ++round) {
            final long expected = expectedChecksum(queryHashes, iterations);
            long minimumCpu = Long.MAX_VALUE;
            for (int window = 0; window < CALIBRATION_WINDOWS; ++window) {
                final Sample result = sample(probe, backend, iterations);
                requireChecksum(probe, backend, result, expected);
                checksum += result.consumed;
                minimumCpu = Math.min(minimumCpu, result.cpuNanos);
                System.err.printf(Locale.ROOT,
                    "calibration-window %s backend=%s candidate=%d window=%d iterations=%d cpu-ns=%d wall-ns=%d checksum=%d%n",
                    probe.label(), backend, round + 1, window + 1, iterations,
                    result.cpuNanos, result.nanos, result.consumed);
            }
            if (minimumCpu >= TARGET_SAMPLE_CPU_NS) {
                System.err.printf(Locale.ROOT, "calibration %s backend=%s iterations=%d windows=%d min-cpu-ms=%.2f%n",
                    probe.label(), backend, iterations, CALIBRATION_WINDOWS, minimumCpu / 1_000_000.0);
                return iterations;
            }
            // A zero CPU tick takes the bounded maximum growth and cannot qualify a candidate.
            final double estimate = (double) TARGET_SAMPLE_CPU_NS / Math.max(1L, minimumCpu);
            final double factor = Math.max(2.0, estimate * 1.25);
            final int next = (int) Math.min(MAX_ITERATIONS, Math.ceil(iterations * Math.min(16.0, factor)));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException(probe.label() + " " + backend + " CPU calibration failed within 8 rounds / "
            + MAX_ITERATIONS + " iterations; no result accepted");
    }

    private static Backend ordered(int round, int slot, boolean reverse) {
        final int forward = Math.floorMod(round + slot, BACKENDS.length);
        return BACKENDS[reverse ? BACKENDS.length - 1 - forward : forward];
    }

    private static Sample sample(Probe probe, Backend backend, int iterations) {
        final long thread = Thread.currentThread().threadId();
        final long beforeBytes = COUNTERS.getThreadAllocatedBytes(thread);
        final long beforeCpu = COUNTERS.getCurrentThreadCpuTime();
        if (beforeBytes < 0 || beforeCpu < 0) throw new IllegalStateException("Thread counters returned unavailable values");
        final long start = System.nanoTime();
        long consumed = 0;
        for (int base = 0; base < iterations; base += 1_024) {
            final int end = Math.min(iterations, base + 1_024);
            for (int i = base; i < end; ++i) consumed = consumed * 31 + probe.run(backend, i);
            if (System.nanoTime() - start > MAX_SAMPLE_WALL_NS) {
                throw new IllegalStateException(probe.label() + " " + backend + " sample exceeded 5s; no result accepted");
            }
        }
        final long elapsed = System.nanoTime() - start;
        if (elapsed > MAX_SAMPLE_WALL_NS) {
            throw new IllegalStateException(probe.label() + " " + backend + " sample exceeded 5s; no result accepted");
        }
        final long cpuElapsed = COUNTERS.getCurrentThreadCpuTime() - beforeCpu;
        final long allocated = COUNTERS.getThreadAllocatedBytes(thread) - beforeBytes;
        if (cpuElapsed < 0 || allocated < 0) throw new IllegalStateException("Thread counters moved backwards");
        return new Sample(elapsed, cpuElapsed, allocated, consumed);
    }

    private enum Backend { JAVA, JNI, FFM }
    private enum Family { APPROACH, FLEE, HOME, WATER }
    private enum Input { REUSE, DEFORM }
    private enum Buffers { FRESH, REUSED }
    private record Sample(long nanos, long cpuNanos, long bytes, long consumed) {}
    private record Point(double x, double y, double z, boolean water) {}
    private record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {}

    private static final class Probe {
        private final Family family;
        private final int width;
        private final int obstacleCount;
        private final Input input;
        private final Buffers buffers;
        private final Point[] points;
        private final Box[] boxes;
        private final PreferredDistanceSampler javaSpatial;
        private final PreferredDistanceSampler jniSpatial;
        private final PreferredDistanceSampler ffmSpatial;
        private final NativeWaterTargetSampler.WaterSampler ffmWater;
        private final double[] reusedXyz;
        private final double[] reusedObstacles;
        private final boolean[] reusedWater;
        private int index;
        private long scoreBits;

        Probe(Family family, int width, int obstacleCount, Input input, Buffers buffers, ForeignSamplers foreign) {
            this.family = family;
            this.width = width;
            this.obstacleCount = obstacleCount;
            this.input = input;
            this.buffers = buffers;
            this.points = new Point[width];
            this.boxes = new Box[obstacleCount];
            this.ffmWater = foreign.water();
            switch (family) {
                case APPROACH -> {
                    this.javaSpatial = NativeApproachTargetSampler::javaSampleApproachTarget;
                    this.jniSpatial = NativeApproachTargetSampler::nativeSampleApproachTarget;
                    this.ffmSpatial = foreign.approach();
                }
                case HOME -> {
                    this.javaSpatial = NativeHomeTargetSampler::javaSampleHomeTarget;
                    this.jniSpatial = NativeHomeTargetSampler::nativeSampleHomeTarget;
                    this.ffmSpatial = foreign.home();
                }
                case FLEE -> {
                    this.javaSpatial = (xyz, n, sx, sy, sz, tx, ty, tz, obstacles, m, preferred, clearance) ->
                        NativeFleeTargetSampler.javaSampleFleeTarget(xyz, n, sx, sy, sz, tx, ty, tz, obstacles, m, clearance);
                    this.jniSpatial = (xyz, n, sx, sy, sz, tx, ty, tz, obstacles, m, preferred, clearance) ->
                        NativeFleeTargetSampler.nativeSampleFleeTarget(xyz, n, sx, sy, sz, tx, ty, tz, obstacles, m, clearance);
                    final NativeFleeTargetSampler.FleeSampler flee = foreign.flee();
                    this.ffmSpatial = (xyz, n, sx, sy, sz, tx, ty, tz, obstacles, m, preferred, clearance) ->
                        flee.sample(xyz, n, sx, sy, sz, tx, ty, tz, obstacles, m, clearance);
                }
                case WATER -> {
                    this.javaSpatial = null;
                    this.jniSpatial = null;
                    this.ffmSpatial = null;
                }
                default -> throw new AssertionError(family);
            }
            this.reusedXyz = buffers == Buffers.REUSED ? new double[width * 3] : null;
            this.reusedObstacles = buffers == Buffers.REUSED && obstacleCount > 0 ? new double[obstacleCount * 6] : null;
            this.reusedWater = buffers == Buffers.REUSED && family == Family.WATER ? new boolean[width] : null;
            final Random random = new Random(928173);
            for (int i = 0; i < width; ++i) {
                this.points[i] = new Point(random.nextDouble(-12, 12), random.nextDouble(-1, 2),
                    random.nextDouble(-12, 12), (i & 1) == 0);
            }
            // Keep one candidate outside every obstacle so random workloads cannot degenerate to all -1.
            this.points[width - 1] = new Point(40, 0, -40, true);
            for (int i = 0; i < obstacleCount; ++i) {
                final Point point = this.points[i % (width - 1)];
                final double half = 0.35 + (i % 4) * 0.25;
                this.boxes[i] = new Box(point.x - half, point.y - 0.25, point.z - half,
                    point.x + half, point.y + 1.25, point.z + half);
            }
        }

        String label() {
            return this.family + " width=" + this.width + " obstacles=" + this.obstacleCount
                + " input=" + this.input + " buffers=" + this.buffers;
        }

        long run(Backend backend, int sample) {
            final int phase = this.input == Input.REUSE ? 0 : sample & (PARITY_SAMPLES - 1);
            final double selfX = (phase % 7 - 3) * 0.25;
            final double selfY = (phase & 3) * 0.125;
            final double selfZ = (phase % 5 - 2) * 0.25;
            final double targetX = 3 + (phase % 5) * 0.25;
            final double targetZ = 5 - (phase % 3) * 0.5;
            final double preferred = 1.5 + (phase & 3) * 0.25;
            final boolean preferWater = (phase & 1) == 0;
            final double[] xyz = this.buffers == Buffers.FRESH ? new double[this.width * 3] : this.reusedXyz;
            final double[] obstacles = this.obstacleCount == 0 ? null
                : this.buffers == Buffers.FRESH ? new double[this.obstacleCount * 6] : this.reusedObstacles;
            final boolean[] water = this.family != Family.WATER ? null
                : this.buffers == Buffers.FRESH ? new boolean[this.width] : this.reusedWater;
            // All backends perform the same ordered packing; FFM additionally pays its real native copies.
            for (int i = 0; i < this.width; ++i) {
                final Point point = this.points[(i + phase) % this.width];
                xyz[i * 3] = point.x + selfX + (phase * (i % 5 + 1) % 11) * 0.0625;
                xyz[i * 3 + 1] = point.y + selfY;
                xyz[i * 3 + 2] = point.z + selfZ - (phase * (i % 3 + 1) % 7) * 0.0625;
                if (water != null) water[i] = point.water ^ ((phase + i) % 3 == 1);
            }
            for (int i = 0; i < this.obstacleCount; ++i) {
                final Box box = this.boxes[(i + phase) % this.obstacleCount];
                final int base = i * 6;
                final double dx = selfX + (phase % 3) * 0.125;
                obstacles[base] = box.minX + dx;
                obstacles[base + 1] = box.minY + selfY;
                obstacles[base + 2] = box.minZ + selfZ;
                obstacles[base + 3] = box.maxX + dx;
                obstacles[base + 4] = box.maxY + selfY;
                obstacles[base + 5] = box.maxZ + selfZ;
            }
            if (this.family == Family.WATER) {
                this.index = switch (backend) {
                    case JAVA -> NativeWaterTargetSampler.javaSampleWaterTarget(
                        xyz, water, this.width, selfX, selfY, selfZ, preferWater);
                    case JNI -> NativeWaterTargetSampler.nativeSampleWaterTarget(
                        xyz, water, this.width, selfX, selfY, selfZ, preferWater);
                    case FFM -> this.ffmWater.sample(xyz, water, this.width, selfX, selfY, selfZ, preferWater);
                };
            } else {
                final PreferredDistanceSampler sampler = switch (backend) {
                    case JAVA -> this.javaSpatial;
                    case JNI -> this.jniSpatial;
                    case FFM -> this.ffmSpatial;
                };
                this.index = sampler.sample(xyz, this.width, selfX, selfY, selfZ,
                    targetX, 0, targetZ, obstacles, this.obstacleCount, preferred, 0.25);
            }
            if (this.index < 0 || this.index >= this.width) {
                throw new AssertionError(label() + " " + backend + " invalid/degenerate index=" + this.index);
            }
            final int selected = this.index * 3;
            final double x = xyz[selected];
            final double y = xyz[selected + 1];
            final double z = xyz[selected + 2];
            final double selfSq = squareDistance(x, y, z, selfX, selfY, selfZ);
            // These APIs expose only the index. Consume the selected score using the Java contract.
            final double score = switch (this.family) {
                case APPROACH, HOME -> -Math.abs(squareDistance(x, y, z, targetX, 0, targetZ) - preferred * preferred)
                    - selfSq * 0.10;
                case FLEE -> squareDistance(x, y, z, targetX, 0, targetZ) - selfSq * 0.10;
                case WATER -> (water[this.index] == preferWater ? 10.0 : 0.0) - selfSq * 0.10;
            };
            if (!Double.isFinite(score)) throw new AssertionError(label() + " nonfinite selected score");
            this.scoreBits = Double.doubleToRawLongBits(score);
            long value = this.index * 31L + this.scoreBits;
            value = value * 31 + Double.doubleToRawLongBits(x);
            value = value * 31 + Double.doubleToRawLongBits(y);
            return value * 31 + Double.doubleToRawLongBits(z);
        }
    }

    private static double squareDistance(double x, double y, double z, double tx, double ty, double tz) {
        final double dx = x - tx;
        final double dy = y - ty;
        final double dz = z - tz;
        return dx * dx + dy * dy + dz * dz;
    }
}
