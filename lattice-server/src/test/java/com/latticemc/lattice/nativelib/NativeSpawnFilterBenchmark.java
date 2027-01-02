package com.latticemc.lattice.nativelib;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/**
 * Full Java/JNI/FFM calls, including flattening section storage, copying inputs and reading the bitmap.
 * Fixtures exclude world snapshot collection. The palette shape uses an explicit Java reference,
 * because the existing Java fallback deliberately omits palette checks. No production integration
 * or backend threshold is inferred from these measurements. FFM uses the public selector after
 * asserting the real handle; JNI invokes the original native entry explicitly.
 * Each backend calibrates independently after an initial warmup capped at 64 iterations;
 * a second full warmup precedes any necessary recalibration and the measured samples.
 */
public final class NativeSpawnFilterBenchmark {
    private static final ThreadMXBean COUNTERS = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final Backend[] BACKENDS = Backend.values();
    private static final int[] WIDTHS = {0, 8, 32, 63, 64, 65, 168, 169, 256, 512};
    private static final int QUERY_COUNT = 64;
    private static final long SENTINEL = 0x5a5a5a5a5a5a5a5aL;
    private static final long TARGET_CPU_NS = 200_000_000L;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final int MAX_INITIAL_ITERATIONS = QUERY_COUNT;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static final int MAX_CALIBRATION_ROUNDS = 12;
    private static NativeSpawnFilter.ForeignFilter ffm;
    private static volatile long blackhole;

    private NativeSpawnFilterBenchmark() {}

    public static void main(String[] args) {
        Config config = Config.parse(args);
        LatticeNative.ensureLoaded();
        if (!LatticeNative.isLoaded()) {
            throw new IllegalStateException("Spawn filter native unavailable: " + LatticeNative.failureReason());
        }
        if (!LatticeNative.isEntityFfmAllowed()) {
            throw new AssertionError("Real SpawnFilter FFM requires Java 25+ and enabled native access");
        }
        ffm = NativeSpawnFilter.foreignFilter();
        if (ffm == null || !ffm.isAvailable()) {
            throw new AssertionError("Missing real lattice_spawn_filter_v1 downcall");
        }
        if (!COUNTERS.isThreadAllocatedMemorySupported() || !COUNTERS.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread CPU/allocation counters unavailable");
        }
        COUNTERS.setThreadAllocatedMemoryEnabled(true);
        COUNTERS.setThreadCpuTimeEnabled(true);
        System.out.printf(Locale.ROOT,
                "Spawn filter full-wrapper java=%s cpu=%s warmup=%d samples=%d reverse=%b iteration-seed=%d%n",
                Runtime.version(), LatticeNative.cpuSummary(), config.warmup, config.samples,
                config.reverse, config.iterations);
        System.out.println("shape,java-baseline,width,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,"
                + "cpu-p50-ns/op,cpu-p90-ns/op,heap-bytes/op,checksum,parity-checksum");
        for (int width : config.widths) {
            measure(new Probe(false, width), config);
            measure(new Probe(true, width), config);
        }
        System.out.println("blackhole=" + blackhole);
    }

    private static void measure(Probe probe, Config config) {
        long parity = probe.verify();
        int seed = config.iterations > 0 ? config.iterations
                : Math.max(1_000, 50_000 / Math.max(1, probe.width));
        int[] iterations = new int[BACKENDS.length];
        Arrays.fill(iterations, Math.min(seed, MAX_INITIAL_ITERATIONS));
        warmup(probe, config, iterations, "initial-warmup");
        for (int slot = 0; slot < BACKENDS.length; ++slot) {
            Backend backend = ordered(0, slot, config.reverse);
            int index = backend.ordinal();
            iterations[index] = calibrate(probe, backend, iterations[index], "calibration");
        }
        boolean[] recalibrate = warmup(probe, config, iterations, "warmup");
        for (int slot = 0; slot < BACKENDS.length; ++slot) {
            Backend backend = ordered(config.warmup, slot, config.reverse);
            int index = backend.ordinal();
            if (recalibrate[index]) {
                iterations[index] = calibrate(probe, backend, iterations[index], "recalibration");
            }
        }
        double[][] wall = new double[BACKENDS.length][config.samples];
        double[][] cpu = new double[BACKENDS.length][config.samples];
        double[][] bytes = new double[BACKENDS.length][config.samples];
        long[] checksums = new long[BACKENDS.length];
        for (int round = 0; round < config.samples; ++round) {
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                Backend backend = ordered(round + config.warmup, slot, config.reverse);
                int index = backend.ordinal();
                int count = iterations[index];
                Sample sample = sample(probe, backend, count);
                printWindow(probe, backend, "sample", round, count, sample);
                checksums[index] = sample.checksum;
                if (sample.cpu < MIN_CPU_NS) {
                    throw new IllegalStateException(probe.shape() + " width=" + probe.width + " " + backend
                            + " CPU sample below 100ms: " + sample.cpu + "ns; iterations=" + count);
                }
                wall[index][round] = (double) sample.wall / count;
                cpu[index][round] = (double) sample.cpu / count;
                bytes[index][round] = (double) sample.bytes / count;
            }
        }
        for (Backend backend : BACKENDS) {
            int index = backend.ordinal();
            System.out.printf(Locale.ROOT, "%s,%s,%d,%s,%d,%.2f,%.2f,%.2f,%.2f,%.1f,%d,%d%n",
                    probe.shape(), probe.palette ? "explicit-palette-reference" : "existing-java-fallback",
                    probe.width, backend, iterations[index], percentile(wall[index], 0.5),
                    percentile(wall[index], 0.9), percentile(cpu[index], 0.5),
                    percentile(cpu[index], 0.9), percentile(bytes[index], 0.5), checksums[index], parity);
        }
    }

    private static boolean[] warmup(Probe probe, Config config, int[] iterations, String phase) {
        boolean[] recalibrate = new boolean[BACKENDS.length];
        for (int round = 0; round < config.warmup; ++round) {
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                Backend backend = ordered(round, slot, config.reverse);
                int index = backend.ordinal();
                Sample sample = sample(probe, backend, iterations[index]);
                printWindow(probe, backend, phase, round, iterations[index], sample);
                recalibrate[index] |= sample.cpu < TARGET_CPU_NS;
            }
        }
        return recalibrate;
    }

    private static int calibrate(Probe probe, Backend backend, int iterations, String phase) {
        for (int round = 0; round < MAX_CALIBRATION_ROUNDS; ++round) {
            Sample sample = sample(probe, backend, iterations);
            printWindow(probe, backend, phase, round, iterations, sample);
            if (sample.cpu >= TARGET_CPU_NS) return iterations;
            double factor = sample.cpu > 0 ? (double) TARGET_CPU_NS / sample.cpu
                    : 2.0 * TARGET_CPU_NS / Math.max(1L, sample.wall);
            factor = Math.min(16.0, Math.max(1.25, factor * 1.25));
            long wallLimit = (long) Math.floor(iterations * (0.8 * MAX_WALL_NS / Math.max(1L, sample.wall)));
            int next = (int) Math.min(MAX_ITERATIONS, Math.min(wallLimit, Math.ceil(iterations * factor)));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException(probe.shape() + " width=" + probe.width
                + " calibration failed for " + backend + ": iterations=" + iterations);
    }

    private static Backend ordered(int round, int slot, boolean reverse) {
        int index = Math.floorMod(round + slot, BACKENDS.length);
        return BACKENDS[((round & 1) != 0 ^ reverse) ? BACKENDS.length - 1 - index : index];
    }

    private static Sample sample(Probe probe, Backend backend, int iterations) {
        long thread = Thread.currentThread().threadId();
        long beforeBytes = COUNTERS.getThreadAllocatedBytes(thread);
        long beforeCpu = COUNTERS.getCurrentThreadCpuTime();
        if (beforeBytes < 0 || beforeCpu < 0) throw new IllegalStateException("Thread counters unavailable");
        long start = System.nanoTime();
        long consumed = 0;
        for (int base = 0; base < iterations; base += QUERY_COUNT) {
            int end = Math.min(iterations, base + QUERY_COUNT);
            for (int query = base; query < end; ++query) {
                consumed = consumed * 31 + probe.consume(probe.run(backend, query));
            }
            long elapsed = System.nanoTime() - start;
            if (elapsed > MAX_WALL_NS) {
                throw new IllegalStateException(probe.shape() + " width=" + probe.width
                        + " window exceeded 5s for " + backend + ": completed=" + end
                        + " iterations=" + iterations + " cpu_window_ns="
                        + (COUNTERS.getCurrentThreadCpuTime() - beforeCpu) + " wall_window_ns=" + elapsed);
            }
        }
        long wall = System.nanoTime() - start;
        long afterCpu = COUNTERS.getCurrentThreadCpuTime();
        long afterBytes = COUNTERS.getThreadAllocatedBytes(thread);
        if (wall > MAX_WALL_NS || afterCpu < beforeCpu || afterBytes < beforeBytes) {
            throw new IllegalStateException("Invalid or over-5s window for " + backend + ": iterations=" + iterations
                    + " cpu_window_ns=" + (afterCpu - beforeCpu) + " wall_window_ns=" + wall);
        }
        requireChecksum(probe, backend, probe.expectedChecksum(iterations), consumed);
        blackhole += consumed;
        return new Sample(wall, afterCpu - beforeCpu, afterBytes - beforeBytes, consumed);
    }

    private static void printWindow(Probe probe, Backend backend, String phase, int round,
                                    int iterations, Sample sample) {
        System.out.printf(Locale.ROOT,
                "window shape=%s width=%d backend=%s phase=%s round=%d iterations=%d"
                        + " cpu_window_ns=%d wall_window_ns=%d heap_bytes=%d qualified=%b checksum=%d%n",
                probe.shape(), probe.width, backend, phase, round, iterations,
                sample.cpu, sample.wall, sample.bytes, sample.cpu >= MIN_CPU_NS && sample.wall <= MAX_WALL_NS,
                sample.checksum);
    }

    private static void requireChecksum(Probe probe, Backend backend, long expected, long actual) {
        if (expected != actual) {
            throw new AssertionError(probe.shape() + " width=" + probe.width + " checksum mismatch: " + backend);
        }
    }

    private static double percentile(double[] values, double percentile) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[(int) Math.ceil(sorted.length * percentile) - 1];
    }

    private enum Backend { JAVA, JNI, FFM }

    private record Sample(long wall, long cpu, long bytes, long checksum) {}

    private static final class Probe {
        private final boolean palette;
        private final int width;
        private final Input[] queries = new Input[QUERY_COUNT];
        private final long[] expectedQueries = new long[QUERY_COUNT];
        private final long[] output;

        Probe(boolean palette, int width) {
            this.palette = palette;
            this.width = width;
            this.output = new long[((width + 63) >>> 6) + 2];
            Arrays.fill(this.output, SENTINEL);
            for (int lane = 0; lane < QUERY_COUNT; ++lane) this.queries[lane] = new Input(palette, width, lane);
        }

        String shape() { return this.palette ? "packed-null-sections" : "distance-clearance"; }

        int run(Backend backend, int query) {
            Input in = this.queries[query & (QUERY_COUNT - 1)];
            return switch (backend) {
                case JAVA -> this.palette ? paletteReference(in, this.output)
                        : NativeSpawnFilter.javaFilter(in.xyz, this.width, in.dims, in.storages, in.bits,
                                in.masks, in.sections, -16, in.entities, in.entityCount,
                                in.players, in.playerCount, in.distanceSq, this.output);
                case JNI -> NativeSpawnFilter.nativeFilterCandidates(in.xyz, this.width, in.dims, in.storages,
                        in.bits, in.masks, in.sections, -16, in.entities, in.entityCount,
                        in.players, in.playerCount, in.distanceSq, this.output);
                case FFM -> NativeSpawnFilter.filterCandidates(in.xyz, this.width, in.dims, in.storages, in.bits,
                        in.masks, in.sections, -16, in.entities, in.entityCount,
                        in.players, in.playerCount, in.distanceSq, this.output);
            };
        }

        long consume(int count) {
            long hash = count;
            for (long word : this.output) hash = hash * 31 + word;
            return hash;
        }

        long verify() {
            long hash = 0;
            int words = (this.width + 63) >>> 6;
            for (int query = 0; query < QUERY_COUNT; ++query) {
                int expected = run(Backend.JAVA, query);
                long[] expectedBitmap = this.output.clone();
                this.expectedQueries[query] = consume(expected);
                for (Backend backend : BACKENDS) {
                    int actual = run(backend, query);
                    if (expected != actual || !Arrays.equals(expectedBitmap, this.output)) {
                        throw new AssertionError(shape() + " width=" + this.width + " query=" + query
                                + " count/ordered bitmap mismatch: " + backend);
                    }
                    int bitCount = 0;
                    for (int word = 0; word < words; ++word) bitCount += Long.bitCount(this.output[word]);
                    if (bitCount != actual || this.output[words] != SENTINEL
                            || this.output[words + 1] != SENTINEL
                            || (words > 0 && (this.width & 63) != 0
                                    && (this.output[words - 1] >>> (this.width & 63)) != 0)) {
                        throw new AssertionError("Invalid count/bitmap/tail from " + backend);
                    }
                }
                hash = hash * 31 + this.expectedQueries[query];
            }
            return hash;
        }

        long expectedChecksum(int iterations) {
            long multiplier = 1;
            long cycleHash = 0;
            for (long expected : this.expectedQueries) {
                multiplier *= 31;
                cycleHash = cycleHash * 31 + expected;
            }
            long hash = 0;
            // Compose h -> h * 31^64 + cycleHash with long overflow, as in the timed loop.
            for (int cycles = iterations / QUERY_COUNT; cycles != 0; cycles >>>= 1) {
                if ((cycles & 1) != 0) hash = hash * multiplier + cycleHash;
                cycleHash = cycleHash * multiplier + cycleHash;
                multiplier *= multiplier;
            }
            for (int query = 0; query < iterations % QUERY_COUNT; ++query) {
                hash = hash * 31 + this.expectedQueries[query];
            }
            return hash;
        }
    }

    private static final class Input {
        final double[] xyz;
        final double[] dims;
        final long[][] storages;
        final int[] bits;
        final long[] masks;
        final int sections;
        final double[] entities;
        final int entityCount;
        final double[] players;
        final int playerCount;
        final double distanceSq;

        Input(boolean palette, int width, int lane) {
            this.xyz = new double[3 * width];
            this.dims = palette ? new double[2 * width] : null;
            for (int i = 0; i < width; ++i) {
                this.xyz[3 * i] = ((i * 7 + lane * 3) & 31) - 16 + 0.25;
                this.xyz[3 * i + 1] = ((i + lane) % 3) * 16 - 15.5;
                this.xyz[3 * i + 2] = ((i * 11 + lane * 5) & 31) - 16 + 0.25;
                if (palette) {
                    this.dims[2 * i] = 0.25 + ((i + lane) & 3) * 0.125;
                    this.dims[2 * i + 1] = 0.5 + ((i + lane) & 1) * 0.5;
                }
            }
            this.sections = palette ? 3 : 0;
            this.bits = palette ? new int[] {4, 5, 0} : null;
            this.masks = palette ? new long[12] : null;
            this.storages = palette ? new long[][] {packed(4, lane), packed(5, lane + 1), null} : null;
            if (palette) {
                this.masks[0] = (lane & 7) == 0 ? 0 : 0xa55a;
                this.masks[4] = (lane & 7) == 1 ? 0 : 0x5aa5a55aL;
                this.masks[8] = lane & 1;
            }
            this.players = new double[] {lane % 5 - 2, 0, 0, 8, 16, (lane & 3) - 2};
            this.playerCount = lane % 3;
            this.distanceSq = new double[] {256, 576, 2304, 1024}[lane & 3];
            this.entities = new double[24];
            this.entityCount = (lane & 7) == 0 ? 0 : 4;
            for (int e = 0; e < 4; ++e) {
                int source = width == 0 ? 0 : ((lane + e * 17) % width) * 3;
                double x = width == 0 ? 0 : this.xyz[source];
                double y = width == 0 ? 0 : this.xyz[source + 1];
                double z = width == 0 ? 0 : this.xyz[source + 2];
                this.entities[6 * e] = x - 0.25;
                this.entities[6 * e + 1] = y;
                this.entities[6 * e + 2] = z - 0.25;
                this.entities[6 * e + 3] = x + 0.25;
                this.entities[6 * e + 4] = y + 1;
                this.entities[6 * e + 5] = z + 0.25;
            }
        }
    }

    private static long[] packed(int bits, int seed) {
        int perWord = 64 / bits;
        long[] storage = new long[(4096 + perWord - 1) / perWord];
        for (int cell = 0; cell < 4096; ++cell) {
            long value = (cell * 13 + seed * 7) & ((1 << bits) - 1);
            storage[cell / perWord] |= value << ((cell % perWord) * bits);
        }
        return storage;
    }

    private static int paletteReference(Input in, long[] output) {
        int count = in.xyz.length / 3;
        Arrays.fill(output, 0, (count + 63) >>> 6, 0);
        int accepted = 0;
        for (int i = 0; i < count; ++i) {
            double x = in.xyz[3 * i], y = in.xyz[3 * i + 1], z = in.xyz[3 * i + 2];
            boolean near = false;
            for (int p = 0; p < in.playerCount; ++p) {
                double dx = in.players[3 * p] - x, dy = in.players[3 * p + 1] - y;
                double dz = in.players[3 * p + 2] - z;
                if (dx * dx + dy * dy + dz * dz <= in.distanceSq) {
                    near = true;
                    break;
                }
            }
            if (!near) continue;
            int section = ((int) Math.floor(y) + 16) >> 4;
            if (section < 0 || section >= in.sections) continue;
            int paletteIndex = 0;
            long[] storage = in.storages[section];
            int bits = in.bits[section];
            if (storage != null && bits != 0) {
                int cell = ((((int) Math.floor(y) & 15) * 16) + ((int) Math.floor(z) & 15)) * 16
                        + ((int) Math.floor(x) & 15);
                int perWord = 64 / bits;
                int word = cell / perWord;
                if (word < storage.length) {
                    paletteIndex = (int) ((storage[word] >>> ((cell % perWord) * bits)) & ((1L << bits) - 1));
                }
            }
            if (paletteIndex >= 256
                    || ((in.masks[section * 4 + paletteIndex / 64] >>> (paletteIndex & 63)) & 1) == 0) continue;
            double half = in.dims[2 * i], height = in.dims[2 * i + 1];
            boolean blocked = false;
            for (int e = 0; e < in.entityCount; ++e) {
                if (x - half <= in.entities[6 * e + 3] && x + half >= in.entities[6 * e]
                        && y <= in.entities[6 * e + 4] && y + height >= in.entities[6 * e + 1]
                        && z - half <= in.entities[6 * e + 5] && z + half >= in.entities[6 * e + 2]) {
                    blocked = true;
                    break;
                }
            }
            if (!blocked) {
                output[i >>> 6] |= 1L << (i & 63);
                ++accepted;
            }
        }
        return accepted;
    }

    private record Config(int warmup, int samples, int iterations, int[] widths, boolean reverse) {
        static Config parse(String[] args) {
            int warmup = 5, samples = 9, iterations = 0;
            int[] widths = WIDTHS;
            boolean reverse = false;
            for (String argument : args) {
                if (argument.startsWith("--warmup=")) warmup = positive(argument, "--warmup=");
                else if (argument.startsWith("--samples=")) samples = positive(argument, "--samples=");
                else if (argument.startsWith("--iterations=")) iterations = positive(argument, "--iterations=");
                else if (argument.startsWith("--widths=")) {
                    widths = Arrays.stream(argument.substring("--widths=".length()).split(",", -1))
                            .mapToInt(Integer::parseInt).toArray();
                } else if (argument.equals("--reverse")) reverse = true;
                else if (argument.equals("--forward")) reverse = false;
                else throw new IllegalArgumentException("Unknown benchmark argument: " + argument);
            }
            if (warmup < 5 || samples < 9 || iterations > MAX_ITERATIONS) {
                throw new IllegalArgumentException("Require warmup>=5, samples>=9 and iterations<=" + MAX_ITERATIONS);
            }
            for (int width : widths) {
                if (width < 0 || width > 512) throw new IllegalArgumentException("Width must be in 0..512");
            }
            return new Config(warmup, samples, iterations, widths, reverse);
        }

        private static int positive(String argument, String prefix) {
            int value = Integer.parseInt(argument.substring(prefix.length()));
            if (value <= 0) throw new IllegalArgumentException(prefix + " must be positive");
            return value;
        }
    }
}
