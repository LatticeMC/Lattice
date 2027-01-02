package com.latticemc.lattice.nativelib;

import com.latticemc.lattice.nativelib.NativeBiologicalAi.Decision;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Species;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Stimulus;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.StimulusKind;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/** Full wrappers, including input packing and Decision construction, with identical query sequences. */
public final class NativeBiologicalAiBenchmark {
    private static final ThreadMXBean COUNTERS = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final Backend[] BACKENDS = Backend.values();
    private static final int[] STIMULUS_COUNTS = {0, 8, 32, 125, 126, 256, 512};
    private static final int QUERY_COUNT = 64;
    private static final long TARGET_CPU_NS = 200_000_000L;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final int MAX_ITERATIONS = 200_000_000;
    private static volatile long blackhole;

    private NativeBiologicalAiBenchmark() {}

    public static void main(String[] args) {
        Config config = Config.parse(args);
        LatticeNative.ensureLoaded();
        if (!LatticeNative.isLoaded() || !NativeBiologicalAi.isAvailable()) {
            throw new IllegalStateException("Biological AI native unavailable: " + LatticeNative.failureReason());
        }
        if (!LatticeNative.isEntityFfmAllowed()) {
            throw new AssertionError("Real Biological AI FFM requires Java 25+ and enabled native access");
        }
        if (!COUNTERS.isThreadAllocatedMemorySupported() || !COUNTERS.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread CPU/allocation counters unavailable");
        }
        COUNTERS.setThreadAllocatedMemoryEnabled(true);
        COUNTERS.setThreadCpuTimeEnabled(true);
        // This wrapper has no JNI fallback: a missing downcall handle must fail the benchmark.
        new Probe(false, 0).run(Backend.FFM, 0);
        System.out.printf(Locale.ROOT,
                "Biological AI full-wrapper java=%s cpu=%s warmup=%d samples=%d reverse=%b iteration-seed=%d%n",
                Runtime.version(), LatticeNative.cpuSummary(), config.warmupRounds,
                config.sampleCount, config.reverse, config.iterations);
        System.out.println("shape,width,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,"
                + "cpu-p50-ns/op,cpu-p90-ns/op,heap-bytes/op,checksum,parity-checksum");
        for (int width : config.widths) {
            measure(new Probe(false, width), config);
            measure(new Probe(true, width), config);
        }
        System.out.println("blackhole=" + blackhole);
    }

    private static void measure(Probe probe, Config config) {
        long parityChecksum = 0;
        long[] queryHashes = new long[QUERY_COUNT];
        for (int query = 0; query < QUERY_COUNT; ++query) {
            Decision expected = probe.run(Backend.JAVA, query);
            queryHashes[query] = hash(expected);
            parityChecksum = parityChecksum * 31 + queryHashes[query];
            for (Backend backend : BACKENDS) {
                Decision actual = probe.run(backend, query);
                if (!same(expected, actual)) {
                    throw new AssertionError(probe.shape() + " width=" + probe.width + " query=" + query
                            + " " + backend + ": " + expected + " != " + actual);
                }
            }
        }
        int seed = roundQueries(config.iterations > 0 ? config.iterations
                : Math.max(1_000, 50_000 / Math.max(1, probe.width)));
        for (int round = 0; round < config.warmupRounds; ++round) {
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                Backend backend = ordered(round, slot, config.reverse);
                Sample sample = sample(probe, backend, seed);
                requireChecksum(probe, backend, expectedChecksum(queryHashes, seed), sample.consumed);
                blackhole += sample.consumed;
            }
        }
        int[] iterations = new int[BACKENDS.length];
        long[] expectedChecksums = new long[BACKENDS.length];
        for (int slot = 0; slot < BACKENDS.length; ++slot) {
            Backend backend = ordered(0, slot, config.reverse);
            int index = backend.ordinal();
            iterations[index] = calibrate(probe, backend, seed, queryHashes);
            expectedChecksums[index] = expectedChecksum(queryHashes, iterations[index]);
        }
        double[][] wall = new double[BACKENDS.length][config.sampleCount];
        double[][] cpu = new double[BACKENDS.length][config.sampleCount];
        double[][] bytes = new double[BACKENDS.length][config.sampleCount];
        long[] checksums = new long[BACKENDS.length];
        for (int round = -config.warmupRounds; round < config.sampleCount; ++round) {
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                Backend backend = ordered(round + config.warmupRounds, slot, config.reverse);
                int index = backend.ordinal();
                int count = iterations[index];
                Sample sample = sample(probe, backend, count);
                requireChecksum(probe, backend, expectedChecksums[index], sample.consumed);
                blackhole += sample.consumed;
                checksums[index] = sample.consumed;
                if (round >= 0) {
                    if (sample.cpuNanos < MIN_CPU_NS) {
                        throw new IllegalStateException(probe.shape() + " width=" + probe.width + " " + backend
                                + " CPU sample too short: " + sample.cpuNanos + "ns; iterations=" + count);
                    }
                    System.out.printf(Locale.ROOT,
                            "sample shape=%s width=%d backend=%s round=%d iterations=%d cpu-ns=%d wall-ns=%d%n",
                            probe.shape(), probe.width, backend, round, count, sample.cpuNanos, sample.wallNanos);
                    wall[index][round] = (double) sample.wallNanos / count;
                    cpu[index][round] = (double) sample.cpuNanos / count;
                    bytes[index][round] = (double) sample.bytes / count;
                }
            }
        }
        for (Backend backend : BACKENDS) {
            int index = backend.ordinal();
            System.out.printf(Locale.ROOT, "%s,%d,%s,%d,%.2f,%.2f,%.2f,%.2f,%.1f,%d,%d%n",
                    probe.shape(), probe.width, backend, iterations[index],
                    percentile(wall[index], 0.5), percentile(wall[index], 0.9),
                    percentile(cpu[index], 0.5), percentile(cpu[index], 0.9),
                    percentile(bytes[index], 0.5), checksums[index], parityChecksum);
        }
    }

    private static int calibrate(Probe probe, Backend backend, int seed, long[] queryHashes) {
        int iterations = seed;
        for (int round = 0; round < 10; ++round) {
            Sample sample = sample(probe, backend, iterations);
            requireChecksum(probe, backend, expectedChecksum(queryHashes, iterations), sample.consumed);
            blackhole += sample.consumed;
            if (sample.cpuNanos >= TARGET_CPU_NS) {
                System.out.printf(Locale.ROOT,
                        "calibration shape=%s width=%d backend=%s iterations=%d cpu-ms=%.2f%n",
                        probe.shape(), probe.width, backend, iterations, sample.cpuNanos / 1_000_000.0);
                return iterations;
            }
            double estimate = sample.cpuNanos > 0 ? (double) TARGET_CPU_NS / sample.cpuNanos
                    : 2.0 * TARGET_CPU_NS / Math.max(1L, sample.wallNanos);
            double factor = Math.max(2, estimate * 1.25);
            int next = roundQueries((int) Math.min(MAX_ITERATIONS, Math.ceil(iterations * Math.min(16, factor))));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException(probe.shape() + " width=" + probe.width + " " + backend
                + " calibration failed within 10 rounds / " + MAX_ITERATIONS + " iterations");
    }

    private static int roundQueries(int iterations) {
        return Math.min(MAX_ITERATIONS, Math.addExact(iterations, QUERY_COUNT - 1) / QUERY_COUNT * QUERY_COUNT);
    }

    private static long expectedChecksum(long[] queryHashes, int iterations) {
        // Compose repeated 64-query blocks outside measurement, with normal long overflow.
        long blockMultiplier = 1;
        long blockHash = 0;
        for (long queryHash : queryHashes) {
            blockMultiplier *= 31;
            blockHash = blockHash * 31 + queryHash;
        }
        long value = 0;
        for (int blocks = iterations / QUERY_COUNT; blocks != 0; blocks >>>= 1) {
            if ((blocks & 1) != 0) value = value * blockMultiplier + blockHash;
            blockHash = blockHash * blockMultiplier + blockHash;
            blockMultiplier *= blockMultiplier;
        }
        return value;
    }

    private static Backend ordered(int round, int slot, boolean reverse) {
        int index = Math.floorMod(round + slot, BACKENDS.length);
        // Alternate direction while rotating the first backend; --reverse mirrors the entire schedule.
        return BACKENDS[((round & 1) != 0 ^ reverse) ? BACKENDS.length - 1 - index : index];
    }

    private static Sample sample(Probe probe, Backend backend, int iterations) {
        long thread = Thread.currentThread().threadId();
        long beforeBytes = COUNTERS.getThreadAllocatedBytes(thread);
        long beforeCpu = COUNTERS.getCurrentThreadCpuTime();
        if (beforeBytes < 0 || beforeCpu < 0) throw new IllegalStateException("Thread counters unavailable");
        long start = System.nanoTime();
        long consumed = 0;
        for (int base = 0; base < iterations; base += 1_024) {
            int end = Math.min(iterations, base + 1_024);
            for (int query = base; query < end; ++query) {
                consumed = consumed * 31 + hash(probe.run(backend, query));
            }
            if (System.nanoTime() - start > MAX_WALL_NS) {
                throw new IllegalStateException(probe.shape() + " width=" + probe.width
                        + " sample exceeded 5s for " + backend);
            }
        }
        long wallNanos = System.nanoTime() - start;
        long afterCpu = COUNTERS.getCurrentThreadCpuTime();
        long afterBytes = COUNTERS.getThreadAllocatedBytes(thread);
        if (wallNanos > MAX_WALL_NS || afterCpu < beforeCpu || afterBytes < beforeBytes) {
            throw new IllegalStateException("Invalid or over-5s sample for " + backend);
        }
        return new Sample(wallNanos, afterCpu - beforeCpu, afterBytes - beforeBytes, consumed);
    }

    private static void requireChecksum(Probe probe, Backend backend, long expected, long actual) {
        if (expected != actual) {
            throw new AssertionError(probe.shape() + " width=" + probe.width + " checksum mismatch: " + backend);
        }
    }

    private static boolean same(Decision a, Decision b) {
        return a.action() == b.action() && a.stimulusIndex() == b.stimulusIndex()
                && Float.floatToRawIntBits(a.urgency()) == Float.floatToRawIntBits(b.urgency())
                && Float.floatToRawIntBits(a.moveSpeed()) == Float.floatToRawIntBits(b.moveSpeed())
                && Float.floatToRawIntBits(a.desiredRange()) == Float.floatToRawIntBits(b.desiredRange());
    }

    private static long hash(Decision decision) {
        long value = 31L * decision.action().ordinal() + decision.stimulusIndex();
        value = 31 * value + Float.floatToRawIntBits(decision.urgency());
        value = 31 * value + Float.floatToRawIntBits(decision.moveSpeed());
        return 31 * value + Float.floatToRawIntBits(decision.desiredRange());
    }

    private static double percentile(double[] values, double percentile) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[(int) Math.ceil(sorted.length * percentile) - 1];
    }

    private enum Backend { JAVA, JNI, FFM }

    private record Sample(long wallNanos, long cpuNanos, long bytes, long consumed) {}

    private static final class Probe {
        private final boolean species;
        private final int width;
        private final Stimulus[][] queries = new Stimulus[QUERY_COUNT][];

        Probe(boolean species, int width) {
            this.species = species;
            this.width = width;
            StimulusKind[] kinds = StimulusKind.values();
            // Fixtures are outside measurement; every timed query still runs the complete wrapper.
            for (int query = 0; query < QUERY_COUNT; ++query) {
                Stimulus[] stimuli = new Stimulus[width];
                int mode = query & 7;
                for (int i = 0; i < width; ++i) {
                    stimuli[i] = new Stimulus(kinds[(i + query) & 3], 8 + ((i * 7 + query) & 31),
                            ((i + query) & 3) * 0.125F, mode < 4 && (i & 3) != 0, (i & 1) == 0);
                }
                if (width != 0 && mode < 4) {
                    stimuli[(query * 17 + width / 2) % width] =
                            new Stimulus(kinds[mode], 1 + (query & 1) * 0.25F, 0.875F, true, true);
                }
                this.queries[query] = stimuli;
            }
        }

        String shape() { return this.species ? "species-WOLF" : "custom-WOLF"; }

        Decision run(Backend backend, int query) {
            int lane = query & (QUERY_COUNT - 1);
            int mode = lane & 7;
            float health = mode == 0 ? 0.25F : 0.875F;
            float energy = mode == 2 ? 0.125F : mode == 4 ? 0.0625F : 0.875F;
            float aggression = 0.5F + (lane & 3) * 0.125F;
            float range = 1.5F + (lane & 3) * 0.25F;
            boolean fire = mode == 0;
            boolean attack = mode == 1;
            boolean consume = mode == 2;
            float danger = (lane & 3) * 0.125F;
            boolean shelter = (lane & 8) != 0;
            boolean idle = mode != 5;
            boolean path = (lane & 16) == 0 || mode == 2;
            Stimulus[] stimuli = this.queries[lane];
            Decision decision = switch (backend) {
                case JAVA -> NativeBiologicalAi.javaDecide(health, energy, aggression, range,
                        fire, attack, consume, danger, shelter, idle, path, stimuli, BiologicalAiProfiles.WOLF);
                case JNI -> this.species
                        ? NativeBiologicalAi.nativeDecideForSpeciesWrapper(Species.WOLF, health, energy, aggression,
                                range, fire, attack, consume, danger, shelter, idle, path, stimuli)
                        : NativeBiologicalAi.nativeDecideWrapper(health, energy, aggression, range,
                                fire, attack, consume, danger, shelter, idle, path, stimuli, BiologicalAiProfiles.WOLF);
                case FFM -> this.species
                        ? NativeBiologicalAi.ffmDecideForSpeciesWrapper(Species.WOLF, health, energy, aggression,
                                range, fire, attack, consume, danger, shelter, idle, path, stimuli)
                        : NativeBiologicalAi.ffmDecideWrapper(health, energy, aggression, range,
                                fire, attack, consume, danger, shelter, idle, path, stimuli, BiologicalAiProfiles.WOLF);
            };
            if (decision == null) {
                throw new AssertionError("Real Biological AI " + backend + " handle unavailable: " + shape());
            }
            return decision;
        }
    }

    private record Config(int warmupRounds, int sampleCount, int iterations, int[] widths, boolean reverse) {
        private static Config parse(String[] args) {
            int warmup = 5;
            int samples = 9;
            int iterations = 0;
            int[] widths = STIMULUS_COUNTS;
            boolean reverse = Boolean.getBoolean("lattice.biologicalAiBenchmark.reverse");
            for (String argument : args) {
                if (argument.startsWith("--warmup=")) warmup = positive(argument, "--warmup=");
                else if (argument.startsWith("--samples=")) samples = positive(argument, "--samples=");
                // An explicit iteration count is a calibration seed, never a bypass of the CPU floor.
                else if (argument.startsWith("--iterations=")) iterations = positive(argument, "--iterations=");
                else if (argument.startsWith("--widths=")) {
                    widths = Arrays.stream(argument.substring("--widths=".length()).split(",", -1))
                            .mapToInt(Integer::parseInt).toArray();
                } else if (argument.equals("--reverse")) reverse = true;
                else if (argument.equals("--forward")) reverse = false;
                else throw new IllegalArgumentException("unknown benchmark argument: " + argument);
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
