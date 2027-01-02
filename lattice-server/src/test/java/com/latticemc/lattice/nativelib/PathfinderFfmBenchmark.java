package com.latticemc.lattice.nativelib;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Independent-process production-dispatch benchmark. Input snapshots are prepared;
 * FFM packing/copying, search, result decode and checksum are timed. This does not
 * measure Minecraft world snapshot construction, gates or complete pathfinding.
 * The CLI iteration count is a seed, capped at 64 for the initial warmup. Each
 * mode calibrates independently before and, if needed, after the full warmup.
 * A prepared 64-query cycle varies starts and targets on the same immutable map.
 * Each mode first checks every dispatch result against its direct JNI reference.
 */
public final class PathfinderFfmBenchmark {
    private static final long TARGET_CPU_WINDOW_NS = 200_000_000L;
    private static final long MIN_CPU_WINDOW_NS = 100_000_000L;
    private static final long MAX_WALL_WINDOW_NS = 5_000_000_000L;
    private static final int MAX_INITIAL_ITERATIONS = 64;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static final int MAX_CALIBRATION_ROUNDS = 12;
    private static final int QUERY_COUNT = 64;
    private static volatile long sink;

    private PathfinderFfmBenchmark() {}

    // expectedBackend(jni|ffm), expectedRuntimeJar, warmup, samples, iterationSeed, [regionWidth]
    public static void main(String[] args) throws Exception {
        if (args.length < 5 || args.length > 6) {
            throw new IllegalArgumentException("expectedBackend expectedRuntimeJar warmup samples iterations [regionWidth]");
        }
        if (!args[0].equals("jni") && !args[0].equals("ffm")) throw new IllegalArgumentException("backend must be jni or ffm");
        boolean expectedFfm = args[0].equals("ffm");
        Path actualJar = Path.of(NativePathfinder.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (!Files.isSameFile(Path.of(args[1]), actualJar)) throw new IllegalStateException("unexpected runtime: " + actualJar);
        int warmup = positive(args[2]), samples = positive(args[3]), iterationSeed = positive(args[4]);
        if (warmup < 5 || samples < 9) throw new IllegalArgumentException("warmup must be >= 5 and samples must be >= 9");
        int size = args.length == 6 ? positive(args[5]) : 7;
        if (size > 256) throw new IllegalArgumentException("regionWidth must be <= 256");
        if (!NativePathfinder.isAvailable()) throw new IllegalStateException("ABI 12 library required");
        if (NativePathfinder.isFfmAvailable() != expectedFfm) throw new IllegalStateException("unexpected Pathfinder backend");

        var fixture = new NativePathfinderFfmParityTestSuite.Fixture(size, -17, -16, null);
        fixture.range = size * 3;
        Query[] queries = queries(fixture);
        var cpu = ManagementFactory.getThreadMXBean();
        if (!cpu.isCurrentThreadCpuTimeSupported()) throw new IllegalStateException("thread CPU time required");
        if (!cpu.isThreadCpuTimeEnabled()) cpu.setThreadCpuTimeEnabled(true);
        if (!(cpu instanceof com.sun.management.ThreadMXBean allocation) || !allocation.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("thread allocation accounting required");
        }
        if (!allocation.isThreadAllocatedMemoryEnabled()) allocation.setThreadAllocatedMemoryEnabled(true);
        System.out.println("backend,mode,size,sample,iterations,cpu_ns_op,wall_ns_op,B_op,cpu_window_ns,wall_window_ns,qualified,checksum");
        for (int mode = 0; mode < 3; ++mode) {
            long world = mode == 0 ? 0 : NativePathfinder.createMirrorWorld();
            try {
                int[] out = new int[3 + fixture.nodes * 3];
                if (mode != 0 && fixture.publicSearch(1, world, out) == null) {
                    throw new IllegalStateException("snapshot fixture failed");
                }
                long[] expectedQueries = verifyQueries(fixture, queries, mode, world, out);
                int iterations = Math.min(iterationSeed, MAX_INITIAL_ITERATIONS);
                for (int i = 0; i < warmup; ++i) {
                    Sample result = sample(fixture, queries, mode, world, out, iterations, expectedQueries, allocation);
                    printWindow(args[0], mode, size, "initial-warmup", i, iterations, result);
                }
                iterations = calibrate(fixture, queries, mode, world, out, iterations, expectedQueries, allocation,
                        args[0], size, "calibration");
                boolean recalibrate = false;
                for (int i = 0; i < warmup; ++i) {
                    Sample result = sample(fixture, queries, mode, world, out, iterations, expectedQueries, allocation);
                    printWindow(args[0], mode, size, "warmup", i, iterations, result);
                    recalibrate |= result.cpu < TARGET_CPU_WINDOW_NS;
                }
                if (recalibrate) {
                    iterations = calibrate(fixture, queries, mode, world, out, iterations, expectedQueries, allocation,
                            args[0], size, "recalibration");
                }
                for (int sample = 0; sample < samples; ++sample) {
                    Sample result = sample(fixture, queries, mode, world, out, iterations, expectedQueries, allocation);
                    boolean qualified = result.cpu >= MIN_CPU_WINDOW_NS && result.wall <= MAX_WALL_WINDOW_NS;
                    System.out.printf(java.util.Locale.ROOT, "%s,%d,%d,%d,%d,%.3f,%.3f,%.3f,%d,%d,%s,%d%n",
                            args[0], mode, size, sample, iterations, (double) result.cpu / iterations,
                            (double) result.wall / iterations, (double) result.bytes / iterations,
                            result.cpu, result.wall, qualified, result.checksum);
                    if (!qualified) {
                        throw new IllegalStateException("unqualified sample: mode=" + mode + " sample=" + sample
                                + " cpu_window_ns=" + result.cpu + " (required >= " + MIN_CPU_WINDOW_NS + ")"
                                + " wall_window_ns=" + result.wall + " (required <= " + MAX_WALL_WINDOW_NS + ")");
                    }
                }
            } finally {
                if (world != 0) NativePathfinder.retireMirrorWorld(world);
            }
        }
    }

    private static int calibrate(NativePathfinderFfmParityTestSuite.Fixture fixture, Query[] queries,
                                 int mode, long world, int[] out, int iterations, long[] expectedQueries,
                                 com.sun.management.ThreadMXBean counters, String backend, int size, String phase) {
        for (int round = 0; round < MAX_CALIBRATION_ROUNDS; ++round) {
            Sample result = sample(fixture, queries, mode, world, out, iterations, expectedQueries, counters);
            printWindow(backend, mode, size, phase, round, iterations, result);
            if (result.cpu >= TARGET_CPU_WINDOW_NS) return iterations;
            double factor = result.cpu > 0 ? (double) TARGET_CPU_WINDOW_NS / result.cpu
                    : 2.0 * TARGET_CPU_WINDOW_NS / Math.max(1L, result.wall);
            factor = Math.min(16.0, Math.max(1.25, factor * 1.25));
            long wallLimit = (long) Math.floor(iterations * (0.8 * MAX_WALL_WINDOW_NS / Math.max(1L, result.wall)));
            int next = (int) Math.min(MAX_ITERATIONS, Math.min(wallLimit, Math.ceil(iterations * factor)));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException("calibration failed: backend=" + backend + " mode=" + mode
                + " size=" + size + " iterations=" + iterations);
    }

    private static Sample sample(NativePathfinderFfmParityTestSuite.Fixture fixture, Query[] queries,
                                 int mode, long world, int[] out, int iterations, long[] expectedQueries,
                                 com.sun.management.ThreadMXBean counters) {
        long expected = expectedChecksum(expectedQueries, iterations);
        long threadId = Thread.currentThread().threadId();
        long beforeBytes = counters.getThreadAllocatedBytes(threadId);
        long beforeCpu = counters.getCurrentThreadCpuTime();
        if (beforeBytes < 0 || beforeCpu < 0) throw new IllegalStateException("thread counters unavailable");
        long start = System.nanoTime();
        long checksum = 0;
        for (int i = 0; i < iterations; ++i) {
            checksum = checksum * 31 + consume(queries[i & (QUERY_COUNT - 1)].search(fixture, mode, world, out));
            long elapsed = System.nanoTime() - start;
            if (elapsed > MAX_WALL_WINDOW_NS) {
                throw new IllegalStateException("mode=" + mode + " window exceeded 5s: completed=" + (i + 1)
                        + " iterations=" + iterations + " cpu_window_ns="
                        + (counters.getCurrentThreadCpuTime() - beforeCpu) + " wall_window_ns=" + elapsed);
            }
        }
        long wall = System.nanoTime() - start;
        long afterCpu = counters.getCurrentThreadCpuTime();
        long afterBytes = counters.getThreadAllocatedBytes(threadId);
        if (wall > MAX_WALL_WINDOW_NS || afterCpu < beforeCpu || afterBytes < beforeBytes) {
            throw new IllegalStateException("invalid or over-5s window: mode=" + mode + " iterations=" + iterations
                    + " cpu_window_ns=" + (afterCpu - beforeCpu) + " wall_window_ns=" + wall);
        }
        if (checksum != expected) {
            throw new AssertionError("path checksum changed: mode=" + mode + " iterations=" + iterations
                    + " expected=" + expected + " actual=" + checksum);
        }
        sink = checksum;
        return new Sample(wall, afterCpu - beforeCpu, afterBytes - beforeBytes, checksum);
    }

    private static Query[] queries(NativePathfinderFfmParityTestSuite.Fixture fixture) {
        Query[] queries = new Query[QUERY_COUNT];
        for (int lane = 0; lane < QUERY_COUNT; ++lane) {
            int start = (lane * 13 + 11) & (QUERY_COUNT - 1);
            int startX = fixture.minX + (start & 7) * (fixture.size - 1) / 7;
            int startZ = fixture.minZ + (start >>> 3) * (fixture.size - 1) / 7;
            int x = (lane & 7) * (fixture.size - 1) / 7;
            int z = (lane >>> 3) * (fixture.size - 1) / 7;
            int[] targetX = (lane & 1) == 0 ? new int[] {fixture.minX + x}
                    : new int[] {fixture.minX + x, fixture.minX + fixture.size - 1 - x};
            int[] targetZ = (lane & 1) == 0 ? new int[] {fixture.minZ + z}
                    : new int[] {fixture.minZ + z, fixture.minZ + fixture.size - 1 - z};
            if ((lane & 3) == 3) {
                int swap = targetX[0]; targetX[0] = targetX[1]; targetX[1] = swap;
                swap = targetZ[0]; targetZ[0] = targetZ[1]; targetZ[1] = swap;
            }
            queries[lane] = new Query(startX, startZ, targetX, new int[targetX.length], targetZ);
        }
        return queries;
    }

    private static long[] verifyQueries(NativePathfinderFfmParityTestSuite.Fixture fixture, Query[] queries,
                                        int mode, long world, int[] out) {
        int[] referenceOut = new int[out.length];
        long[] expected = new long[QUERY_COUNT];
        for (int i = 0; i < QUERY_COUNT; ++i) {
            Query query = queries[i];
            long header = query.jni(fixture, mode, world, referenceOut);
            int length = (int) header;
            boolean reached = ((header >>> 32) & 1) != 0;
            int target = (int) (header >> 33);
            if (length <= 0 || length > fixture.nodes) {
                throw new AssertionError("JNI fixture must produce a nonempty valid path: mode=" + mode + " query=" + i);
            }
            NativePathfinder.PathResult actual = query.search(fixture, mode, world, out);
            if (actual == null || actual.length() != length || actual.reachedTarget() != reached
                    || actual.targetIndex() != target || actual.encodedPath()[0] != length
                    || actual.encodedPath()[1] != (reached ? 1 : 0) || actual.encodedPath()[2] != target) {
                throw new AssertionError("JNI/dispatch path fields differ: mode=" + mode + " query=" + i);
            }
            for (int node = 0; node < length; ++node) {
                if (actual.x(node) != referenceOut[3 + node * 3]
                        || actual.y(node) != referenceOut[4 + node * 3]
                        || actual.z(node) != referenceOut[5 + node * 3]) {
                    throw new AssertionError("JNI/dispatch path differs: mode=" + mode + " query=" + i + " node=" + node);
                }
            }
            expected[i] = consume(new NativePathfinder.PathResult(referenceOut, length, reached, target));
        }
        return expected;
    }

    private static long expectedChecksum(long[] expectedQueries, int iterations) {
        long multiplier = 1;
        long cycleHash = 0;
        for (long expected : expectedQueries) {
            multiplier *= 31;
            cycleHash = cycleHash * 31 + expected;
        }
        long hash = 0;
        // Compose h -> h * 31^64 + cycleHash, including the timed loop's long overflow.
        for (int cycles = iterations / QUERY_COUNT; cycles != 0; cycles >>>= 1) {
            if ((cycles & 1) != 0) hash = hash * multiplier + cycleHash;
            cycleHash = cycleHash * multiplier + cycleHash;
            multiplier *= multiplier;
        }
        for (int query = 0; query < iterations % QUERY_COUNT; ++query) {
            hash = hash * 31 + expectedQueries[query];
        }
        return hash;
    }

    private record Query(int startX, int startZ, int[] targetX, int[] targetY, int[] targetZ) {
        NativePathfinder.PathResult search(NativePathfinderFfmParityTestSuite.Fixture f,
                                           int mode, long world, int[] out) {
            if (mode == 0) return NativePathfinder.findPath(f.types, f.floors,
                    f.minX, 0, f.minZ, f.size, 1, f.size, startX, 0, startZ,
                    targetX, targetY, targetZ, targetX.length, f.range, f.nodes, 0,
                    1, 1, 1, 3, f.malus, 1.125F, 0.6F, false, false, false, false, -64, out);
            if (mode == 1) return NativePathfinder.findPathFromStateSnapshot(
                    f.cells, f.descriptorTypes, f.descriptorFloors, 3,
                    f.minX - 1, -1, f.minZ - 1, f.size + 2, 3, f.size + 2,
                    f.minX, 0, f.minZ, f.size, 1, f.size, startX, 0, startZ,
                    targetX, targetY, targetZ, targetX.length, f.range, f.nodes, 0,
                    1, 1, 1, 3, f.malus, 1.125F, 0.6F, true, false, startX, 0, startZ,
                    false, false, false, false, -64, world, out);
            return NativePathfinder.findPathFromStateMirror(world,
                    f.minX, 0, f.minZ, f.size, 1, f.size, startX, 0, startZ,
                    targetX, targetY, targetZ, targetX.length, f.range, f.nodes, 0,
                    1, 1, 1, 3, f.malus, 1.125F, 0.6F, true, false, startX, 0, startZ,
                    false, false, false, false, -64, out);
        }

        long jni(NativePathfinderFfmParityTestSuite.Fixture f, int mode, long world, int[] out) {
            if (mode == 0) return (long) NativePathfinderFfmParityTestSuite.jni("nativeFindPath",
                    f.types, f.floors, f.minX, 0, f.minZ, f.size, 1, f.size, startX, 0, startZ,
                    targetX, targetY, targetZ, targetX.length, f.range, f.nodes, 0,
                    1, 1, 1F, 3, f.malus, 1.125F, 0.6F, false, false, false, false, -64, out);
            if (mode == 1) return (long) NativePathfinderFfmParityTestSuite.jni("nativeFindPathFromStateSnapshot",
                    f.cells, f.descriptorTypes, f.descriptorFloors, 3,
                    f.minX - 1, -1, f.minZ - 1, f.size + 2, 3, f.size + 2,
                    f.minX, 0, f.minZ, f.size, 1, f.size, startX, 0, startZ,
                    targetX, targetY, targetZ, targetX.length, f.range, f.nodes, 0,
                    1, 1, 1F, 3, f.malus, 1.125F, 0.6F, true, false, startX, 0, startZ,
                    false, false, false, false, -64, world, false, out);
            return (long) NativePathfinderFfmParityTestSuite.jni("nativeFindPathFromStateMirror",
                    world, f.minX, 0, f.minZ, f.size, 1, f.size, startX, 0, startZ,
                    targetX, targetY, targetZ, targetX.length, f.range, f.nodes, 0,
                    1, 1, 1F, 3, f.malus, 1.125F, 0.6F, true, false, startX, 0, startZ,
                    false, false, false, false, -64, out);
        }
    }

    private static void printWindow(String backend, int mode, int size, String phase, int round,
                                    int iterations, Sample result) {
        System.out.printf(java.util.Locale.ROOT,
                "window backend=%s mode=%d size=%d phase=%s round=%d iterations=%d"
                        + " cpu_window_ns=%d wall_window_ns=%d heap_bytes=%d checksum=%d%n",
                backend, mode, size, phase, round, iterations, result.cpu, result.wall, result.bytes, result.checksum);
    }

    private record Sample(long wall, long cpu, long bytes, long checksum) {}

    private static long consume(NativePathfinder.PathResult result) {
        if (result == null || result.length() == 0) return 0;
        long checksum = result.length() * 31L + result.targetIndex() * 7L + (result.reachedTarget() ? 1 : 0);
        for (int i = 0; i < result.length(); ++i) {
            checksum = checksum * 31 + result.x(i);
            checksum = checksum * 31 + result.y(i);
            checksum = checksum * 31 + result.z(i);
        }
        return checksum;
    }

    private static int positive(String value) {
        int result = Integer.parseInt(value);
        if (result <= 0) throw new IllegalArgumentException("arguments must be positive");
        return result;
    }
}
