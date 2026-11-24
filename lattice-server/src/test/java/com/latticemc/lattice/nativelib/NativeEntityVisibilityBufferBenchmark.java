package com.latticemc.lattice.nativelib;

import com.sun.management.ThreadMXBean;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.LongBuffer;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/**
 * Compares reusable primitive arrays with reusable direct buffers for the same native visibility scan.
 * Preparation and bitmap replay are included in the end-to-end numbers.
 */
public final class NativeEntityVisibilityBufferBenchmark {
    private static final int[] ENTITY_COUNTS = {1, 512, 2048, 8192};
    private static final int[] PLAYER_COUNTS = {16, 30, 64, 65, 128};
    private static volatile long blackhole;

    private NativeEntityVisibilityBufferBenchmark() {}

    public static void main(final String[] args) {
        final Config config = Config.parse(args);
        Locale.setDefault(Locale.ROOT);
        if (!NativeEntityVisibility.isAvailable()) {
            throw new IllegalStateException("Entity visibility native unavailable: " + LatticeNative.failureReason());
        }

        System.out.printf("Entity visibility heap/direct buffer benchmark cpu=%s warmup=%d samples=%d iterations=%s%n",
            LatticeNative.cpuSummary(), config.warmup, config.samples,
            config.iterations == 0 ? "adaptive" : config.iterations);
        System.out.printf("entities=%s players=%s%n", Arrays.toString(config.entities), Arrays.toString(config.players));
        final ThreadMXBean allocationBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!allocationBean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread allocation counter unavailable");
        }
        allocationBean.setThreadAllocatedMemoryEnabled(true);
        final long threadId = Thread.currentThread().threadId();
        System.out.println("N,P,distribution,iterations,heap-total-p50-us,heap-total-p95-us,direct-total-p50-us,"
            + "direct-total-p95-us,total-speedup-p50,heap-scan-p50-us,direct-scan-p50-us,scan-speedup-p50,"
            + "heap-array-bytes,direct-buffer-bytes,fresh-heap-total-p50-us,fresh-heap-total-p95-us,"
            + "reuse-speedup-p50,fresh-heap-bytes-per-op,parity");

        for (final int entityCount : config.entities) {
            for (final int playerCount : config.players) {
                for (final Distribution distribution : Distribution.values()) {
                    final Fixture fixture = Fixture.create(entityCount, playerCount, distribution);
                    final Scratch heap = new Scratch(fixture, false);
                    final Scratch direct = new Scratch(fixture, true);
                    verifyParity(fixture, heap, direct);
                    final int iterations = config.iterations == 0
                        ? Math.max(1, Math.min(128, 500_000 / (entityCount * playerCount)))
                        : config.iterations;
                    final Result result = measure(fixture, heap, direct, config.warmup, config.samples, iterations);
                    final FreshHeapResult freshHeap = measureFreshHeap(
                        fixture, heap, config.warmup, config.samples, iterations, allocationBean, threadId);
                    System.out.printf(Locale.ROOT,
                        "%d,%d,%s,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%d,"
                            + "%.3f,%.3f,%.3f,%.1f,ok%n",
                        entityCount, playerCount, distribution.label, iterations,
                        result.heap.p50 / 1_000.0D, result.heap.p95 / 1_000.0D,
                        result.direct.p50 / 1_000.0D, result.direct.p95 / 1_000.0D,
                        result.heap.p50 / result.direct.p50,
                        result.heapScanP50 / 1_000.0D, result.directScanP50 / 1_000.0D,
                        result.heapScanP50 / result.directScanP50,
                        fixture.heapPayloadBytes(), fixture.directPayloadBytes(),
                        freshHeap.freshStats.p50 / 1_000.0D, freshHeap.freshStats.p95 / 1_000.0D,
                        freshHeap.freshStats.p50 / freshHeap.reusedStats.p50, freshHeap.bytesPerOperation);
                }
            }
        }
        System.out.println("result=complete blackhole=" + blackhole);
    }

    private static void verifyParity(final Fixture fixture, final Scratch heap, final Scratch direct) {
        heap.prepare(fixture);
        direct.prepare(fixture);
        NativeEntityVisibility.scan(heap.entityXyz, heap.entityRangeSq, fixture.entities,
            heap.playerXyz, fixture.players, heap.visibility);
        nativeScanDirect(direct.entityXyzBuffer, direct.entityRangeSqBuffer, fixture.entities,
            direct.playerXyzBuffer, fixture.players, direct.visibilityBuffer);
        for (int i = 0; i < heap.visibility.length; ++i) {
            if (heap.visibility[i] != direct.visibilityBuffer.getLong(i * Long.BYTES)) {
                throw new AssertionError("heap/direct bitmap mismatch at " + i + " N=" + fixture.entities
                    + " P=" + fixture.players + " distribution=" + fixture.distribution.label);
            }
        }
        final long[] javaOracle = new long[heap.visibility.length];
        NativeEntityVisibility.javaScan(heap.entityXyz, heap.entityRangeSq, fixture.entities,
            heap.playerXyz, fixture.players, javaOracle);
        if (!Arrays.equals(javaOracle, heap.visibility)) {
            throw new AssertionError("heap JNI disagrees with Java oracle N=" + fixture.entities
                + " P=" + fixture.players + " distribution=" + fixture.distribution.label);
        }
    }

    private static Result measure(final Fixture fixture, final Scratch heap, final Scratch direct,
                                  final int warmup, final int samples, final int iterations) {
        for (int i = 0; i < warmup; ++i) {
            run(fixture, heap, iterations);
            run(fixture, direct, iterations);
        }
        final long[] heapSamples = new long[samples];
        final long[] directSamples = new long[samples];
        final long[] heapScanSamples = new long[samples];
        final long[] directScanSamples = new long[samples];
        for (int sample = 0; sample < samples; ++sample) {
            if ((sample & 1) == 0) {
                heapSamples[sample] = timed(fixture, heap, iterations);
                directSamples[sample] = timed(fixture, direct, iterations);
            } else {
                directSamples[sample] = timed(fixture, direct, iterations);
                heapSamples[sample] = timed(fixture, heap, iterations);
            }
            heapScanSamples[sample] = timedScan(fixture, heap, iterations);
            directScanSamples[sample] = timedScan(fixture, direct, iterations);
        }
        return new Result(stats(heapSamples, iterations), stats(directSamples, iterations),
            percentile(heapScanSamples, 0.50D) / iterations, percentile(directScanSamples, 0.50D) / iterations);
    }

    private static long timed(final Fixture fixture, final Scratch scratch, final int iterations) {
        final long start = System.nanoTime();
        run(fixture, scratch, iterations);
        return System.nanoTime() - start;
    }

    private static long timedScan(final Fixture fixture, final Scratch scratch, final int iterations) {
        scratch.prepare(fixture);
        final long start = System.nanoTime();
        for (int i = 0; i < iterations; ++i) scratch.scan(fixture);
        return System.nanoTime() - start;
    }

    private static FreshHeapResult measureFreshHeap(final Fixture fixture, final Scratch reused,
                                                    final int warmup, final int samples, final int iterations,
                                                    final ThreadMXBean bean, final long threadId) {
        for (int i = 0; i < warmup; ++i) {
            if ((i & 1) == 0) {
                timed(fixture, reused, iterations);
                timedFreshHeap(fixture, iterations);
            } else {
                timedFreshHeap(fixture, iterations);
                timed(fixture, reused, iterations);
            }
        }
        final long[] freshTimes = new long[samples];
        final long[] reusedTimes = new long[samples];
        long allocatedBytes = 0L;
        for (int sample = 0; sample < samples; ++sample) {
            if ((sample & 1) == 0) {
                reusedTimes[sample] = timed(fixture, reused, iterations);
                final long allocationStart = bean.getThreadAllocatedBytes(threadId);
                freshTimes[sample] = timedFreshHeap(fixture, iterations);
                allocatedBytes += bean.getThreadAllocatedBytes(threadId) - allocationStart;
            } else {
                final long allocationStart = bean.getThreadAllocatedBytes(threadId);
                freshTimes[sample] = timedFreshHeap(fixture, iterations);
                allocatedBytes += bean.getThreadAllocatedBytes(threadId) - allocationStart;
                reusedTimes[sample] = timed(fixture, reused, iterations);
            }
        }
        return new FreshHeapResult(stats(freshTimes, iterations), stats(reusedTimes, iterations),
            (double) allocatedBytes / ((long) samples * iterations));
    }

    private static long timedFreshHeap(final Fixture fixture, final int iterations) {
        long checksum = blackhole;
        final long start = System.nanoTime();
        for (int iteration = 0; iteration < iterations; ++iteration) {
            final Scratch scratch = new Scratch(fixture, false);
            scratch.prepare(fixture);
            scratch.scan(fixture);
            checksum = 31L * checksum + scratch.replay(fixture);
        }
        blackhole = checksum;
        return System.nanoTime() - start;
    }

    private static void run(final Fixture fixture, final Scratch scratch, final int iterations) {
        long checksum = blackhole;
        for (int iteration = 0; iteration < iterations; ++iteration) {
            scratch.prepare(fixture);
            scratch.scan(fixture);
            checksum = 31L * checksum + scratch.replay(fixture);
        }
        blackhole = checksum;
    }

    private static Stats stats(final long[] samples, final int iterations) {
        Arrays.sort(samples);
        return new Stats(percentile(samples, 0.50D) / iterations, percentile(samples, 0.95D) / iterations);
    }

    private static long percentile(final long[] sorted, final double percentile) {
        final long[] copy = sorted.clone();
        Arrays.sort(copy);
        final int index = (int)Math.ceil(copy.length * percentile) - 1;
        return copy[Math.max(0, Math.min(copy.length - 1, index))];
    }

    private static native void nativeScanDirect(
        ByteBuffer entityXyz, ByteBuffer entityRangeSq, int entityCount,
        ByteBuffer playerXyz, int playerCount, ByteBuffer visibility
    );

    private enum Distribution {
        NEAR("near"), FAR("far"), MIXED("mixed");

        private final String label;

        Distribution(final String label) {
            this.label = label;
        }
    }

    private static final class Fixture {
        private final int entities;
        private final int players;
        private final int rowLongs;
        private final Distribution distribution;
        private final double[] entityX;
        private final double[] entityZ;
        private final double[] rangeSq;
        private final double[] playerX;
        private final double[] playerZ;

        private Fixture(final int entities, final int players, final Distribution distribution,
                        final double[] entityX, final double[] entityZ, final double[] rangeSq,
                        final double[] playerX, final double[] playerZ) {
            this.entities = entities;
            this.players = players;
            this.rowLongs = NativeEntityVisibility.rowLongs(players);
            this.distribution = distribution;
            this.entityX = entityX;
            this.entityZ = entityZ;
            this.rangeSq = rangeSq;
            this.playerX = playerX;
            this.playerZ = playerZ;
        }

        private static Fixture create(final int entities, final int players, final Distribution distribution) {
            final double[] entityX = new double[entities];
            final double[] entityZ = new double[entities];
            final double[] rangeSq = new double[entities];
            final double[] playerX = new double[players];
            final double[] playerZ = new double[players];
            for (int entity = 0; entity < entities; ++entity) {
                entityX[entity] = (entity % 7) * 0.125D;
                entityZ[entity] = (entity % 11) * -0.125D;
                final double range = 16.0D * (1 + (entity & 3));
                rangeSq[entity] = range * range;
            }
            for (int player = 0; player < players; ++player) {
                switch (distribution) {
                    case NEAR -> {
                        playerX[player] = (player % 9 - 4) * 0.75D;
                        playerZ[player] = (player % 5 - 2) * 0.75D;
                    }
                    case FAR -> {
                        playerX[player] = 1024.0D + player * 8.0D;
                        playerZ[player] = -1024.0D - player * 8.0D;
                    }
                    case MIXED -> {
                        playerX[player] = (player & 1) == 0 ? 8.0D : 128.0D;
                        playerZ[player] = player % 5 * 0.25D;
                    }
                }
            }
            return new Fixture(entities, players, distribution, entityX, entityZ, rangeSq, playerX, playerZ);
        }

        private long heapPayloadBytes() {
            return ((long)entities * 4L + (long)players * 3L) * Double.BYTES
                + (long)entities * rowLongs * Long.BYTES;
        }

        private long directPayloadBytes() {
            return heapPayloadBytes();
        }
    }

    private static final class Scratch {
        private final boolean direct;
        private final double[] entityXyz;
        private final double[] entityRangeSq;
        private final double[] playerXyz;
        private final long[] visibility;
        private final ByteBuffer entityXyzBuffer;
        private final ByteBuffer entityRangeSqBuffer;
        private final ByteBuffer playerXyzBuffer;
        private final ByteBuffer visibilityBuffer;
        private final DoubleBuffer entityXyzDirect;
        private final DoubleBuffer entityRangeSqDirect;
        private final DoubleBuffer playerXyzDirect;
        private final LongBuffer visibilityDirect;

        private Scratch(final Fixture fixture, final boolean direct) {
            this.direct = direct;
            this.entityXyz = direct ? null : new double[fixture.entities * 3];
            this.entityRangeSq = direct ? null : new double[fixture.entities];
            this.playerXyz = direct ? null : new double[fixture.players * 3];
            this.visibility = direct ? null : new long[fixture.entities * fixture.rowLongs];
            this.entityXyzBuffer = allocate(direct, fixture.entities * 3 * Double.BYTES);
            this.entityRangeSqBuffer = allocate(direct, fixture.entities * Double.BYTES);
            this.playerXyzBuffer = allocate(direct, fixture.players * 3 * Double.BYTES);
            this.visibilityBuffer = allocate(direct, fixture.entities * fixture.rowLongs * Long.BYTES);
            this.entityXyzDirect = direct ? this.entityXyzBuffer.asDoubleBuffer() : null;
            this.entityRangeSqDirect = direct ? this.entityRangeSqBuffer.asDoubleBuffer() : null;
            this.playerXyzDirect = direct ? this.playerXyzBuffer.asDoubleBuffer() : null;
            this.visibilityDirect = direct ? this.visibilityBuffer.asLongBuffer() : null;
        }

        private void prepare(final Fixture fixture) {
            for (int entity = 0; entity < fixture.entities; ++entity) {
                final int base = entity * 3;
                putDouble(this.entityXyz, this.entityXyzDirect, base, fixture.entityX[entity]);
                putDouble(this.entityXyz, this.entityXyzDirect, base + 1, 0.0D);
                putDouble(this.entityXyz, this.entityXyzDirect, base + 2, fixture.entityZ[entity]);
                putDouble(this.entityRangeSq, this.entityRangeSqDirect, entity, fixture.rangeSq[entity]);
            }
            for (int player = 0; player < fixture.players; ++player) {
                final int base = player * 3;
                putDouble(this.playerXyz, this.playerXyzDirect, base, fixture.playerX[player]);
                putDouble(this.playerXyz, this.playerXyzDirect, base + 1, 0.0D);
                putDouble(this.playerXyz, this.playerXyzDirect, base + 2, fixture.playerZ[player]);
            }
        }

        private void scan(final Fixture fixture) {
            if (this.direct) {
                nativeScanDirect(this.entityXyzBuffer, this.entityRangeSqBuffer, fixture.entities,
                    this.playerXyzBuffer, fixture.players, this.visibilityBuffer);
            } else {
                NativeEntityVisibility.scan(this.entityXyz, this.entityRangeSq, fixture.entities,
                    this.playerXyz, fixture.players, this.visibility);
            }
        }

        private int replay(final Fixture fixture) {
            int checksum = 1;
            for (int entity = 0; entity < fixture.entities; ++entity) {
                final int rowBase = entity * fixture.rowLongs;
                for (int player = 0; player < fixture.players; ++player) {
                    final long bits = this.direct
                        ? this.visibilityDirect.get(rowBase + (player >>> 6))
                        : this.visibility[rowBase + (player >>> 6)];
                    checksum = 31 * checksum + ((bits & (1L << (player & 63))) == 0L ? 0 : 1);
                }
            }
            return checksum;
        }

        private static ByteBuffer allocate(final boolean direct, final int bytes) {
            if (!direct) return null;
            return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }

        private static void putDouble(final double[] heap, final DoubleBuffer direct, final int index, final double value) {
            if (direct == null) heap[index] = value;
            else direct.put(index, value);
        }
    }

    private record Stats(double p50, double p95) {}
    private record Result(Stats heap, Stats direct, double heapScanP50, double directScanP50) {}
    private record FreshHeapResult(Stats freshStats, Stats reusedStats, double bytesPerOperation) {}

    private record Config(int warmup, int samples, int iterations, int[] entities, int[] players) {
        private static Config parse(final String[] args) {
            int warmup = 5;
            int samples = 11;
            int iterations = 0;
            int[] entities = ENTITY_COUNTS;
            int[] players = PLAYER_COUNTS;
            for (final String argument : args) {
                if (argument.startsWith("--warmup=")) warmup = Integer.parseInt(argument.substring(9));
                else if (argument.startsWith("--samples=")) samples = Integer.parseInt(argument.substring(10));
                else if (argument.startsWith("--iterations=")) iterations = Integer.parseInt(argument.substring(13));
                else if (argument.startsWith("--entities=")) entities = selection(argument.substring(11), ENTITY_COUNTS);
                else if (argument.startsWith("--players=")) players = selection(argument.substring(10), PLAYER_COUNTS);
                else throw new IllegalArgumentException("unknown benchmark argument: " + argument);
            }
            if (warmup < 0 || samples < 3 || iterations < 0) throw new IllegalArgumentException("invalid benchmark options");
            return new Config(warmup, samples, iterations, entities, players);
        }

        private static int[] selection(final String value, final int[] supported) {
            final int[] selected = Arrays.stream(value.split(",")).mapToInt(Integer::parseInt).toArray();
            for (final int size : selected) {
                if (Arrays.stream(supported).noneMatch(candidate -> candidate == size)) {
                    throw new IllegalArgumentException("unsupported benchmark size: " + size);
                }
            }
            return selected;
        }
    }
}
