package com.latticemc.lattice.nativelib;

import java.util.Arrays;
import java.util.Locale;

/**
 * Evaluator-only comparison using prevalidated, reused inputs. Packed routes
 * consume the output bitmap and CSR routes consume the decoded boolean array.
 * Plan materialization and per-tick present-bit refresh are outside timing.
 */
public final class NativeBrainEligibilityBenchmark {
    private static final int[] REQUIREMENT_COUNTS = {8, 16, 32, 64, 128, 256, 512, 4096};
    private static final int[] REQUIREMENTS_PER_BEHAVIOR = {1, 2, 4};
    private static final String[] BACKENDS = {"java", "jni", "ffm"};
    private static volatile int blackhole;

    private NativeBrainEligibilityBenchmark() {}

    public static void main(String[] args) {
        Config config = Config.parse(args);
        Locale.setDefault(Locale.ROOT);

        if (!NativeBrainEligibility.isJniAvailable()) {
            throw new IllegalStateException("Brain eligibility JNI unavailable: " + LatticeNative.failureReason());
        }

        System.out.printf("Brain eligibility evaluator-only benchmark%n");
        System.out.printf("cpu=%s warmup=%d samples=%d iterations=%s%n",
                LatticeNative.cpuSummary(), config.warmupRounds, config.sampleCount,
                config.iterations > 0 ? Integer.toString(config.iterations) : "adaptive");
        System.out.println("mode,requirements,requirements_per_behavior,behaviors,iterations,gate,backend,p50_ns,p95_ns");

        for (int requirementCount : REQUIREMENT_COUNTS) {
            for (int requirementsPerBehavior : REQUIREMENTS_PER_BEHAVIOR) {
                if (requirementCount % requirementsPerBehavior != 0) continue;
                NativeBrainEligibility.Batch batch = createBatch(requirementCount, requirementsPerBehavior);
                NativeBrainEligibility.PackedBatch packed = NativeBrainEligibility.pack(batch);
                measureCsr(config, batch, requirementsPerBehavior);
                measurePacked(config, packed, requirementsPerBehavior);
            }
        }
        System.out.printf("blackhole=%d%n", blackhole);
    }

    private static void measureCsr(Config config, NativeBrainEligibility.Batch batch, int requirementsPerBehavior) {
        int behaviorCount = batch.behaviorCount();
        int outputWords = NativeBrainEligibility.wordsForBehaviors(behaviorCount);
        long[] jniOutput = new long[outputWords];
        long[] ffmOutput = new long[outputWords];
        boolean[] expected = NativeBrainEligibility.javaEvaluateValidatedCsr(batch);
        NativeBrainEligibility.jniEvaluateValidatedCsrInto(batch, jniOutput);
        boolean ffmAvailable = NativeBrainEligibility.tryFfmEvaluateValidatedCsrInto(batch, ffmOutput);
        if (!Arrays.equals(expected, NativeBrainEligibility.decodeBits(jniOutput, behaviorCount))
                || (ffmAvailable && !Arrays.equals(jniOutput, ffmOutput))) {
            throw new AssertionError("CSR evaluator mismatch");
        }
        Evaluator javaEvaluator = () -> Arrays.hashCode(NativeBrainEligibility.javaEvaluateValidatedCsr(batch));
        Evaluator jniEvaluator = () -> {
            NativeBrainEligibility.jniEvaluateValidatedCsrInto(batch, jniOutput);
            return Arrays.hashCode(NativeBrainEligibility.decodeBits(jniOutput, behaviorCount));
        };
        Evaluator ffmEvaluator = ffmAvailable ? () -> {
            if (!NativeBrainEligibility.tryFfmEvaluateValidatedCsrInto(batch, ffmOutput)) {
                throw new IllegalStateException("CSR FFM evaluator unavailable during measurement");
            }
            return Arrays.hashCode(NativeBrainEligibility.decodeBits(ffmOutput, behaviorCount));
        } : null;
        measure(config, "csr", batch.requirementCount(), requirementsPerBehavior, behaviorCount, batch.memoryWordCount(),
                javaEvaluator, jniEvaluator, ffmEvaluator);
    }

    private static void measurePacked(Config config, NativeBrainEligibility.PackedBatch batch, int requirementsPerBehavior) {
        int outputWords = NativeBrainEligibility.wordsForBehaviors(batch.behaviorCount());
        long[] javaOutput = new long[outputWords];
        long[] jniOutput = new long[outputWords];
        long[] ffmOutput = new long[outputWords];
        NativeBrainEligibility.javaEvaluatePreparedPackedInto(batch, javaOutput);
        NativeBrainEligibility.jniEvaluatePreparedPackedInto(batch, jniOutput);
        boolean ffmAvailable = NativeBrainEligibility.tryFfmEvaluatePreparedPackedInto(batch, ffmOutput);
        if (!Arrays.equals(javaOutput, jniOutput) || (ffmAvailable && !Arrays.equals(javaOutput, ffmOutput))) {
            throw new AssertionError("packed evaluator mismatch");
        }
        Evaluator javaEvaluator = () -> {
            NativeBrainEligibility.javaEvaluatePreparedPackedInto(batch, javaOutput);
            return Arrays.hashCode(javaOutput);
        };
        Evaluator jniEvaluator = () -> {
            NativeBrainEligibility.jniEvaluatePreparedPackedInto(batch, jniOutput);
            return Arrays.hashCode(jniOutput);
        };
        Evaluator ffmEvaluator = ffmAvailable ? () -> {
            if (!NativeBrainEligibility.tryFfmEvaluatePreparedPackedInto(batch, ffmOutput)) {
                throw new IllegalStateException("packed FFM evaluator unavailable during measurement");
            }
            return Arrays.hashCode(ffmOutput);
        } : null;
        measure(config, "packed", batch.requirementCount(), requirementsPerBehavior, batch.behaviorCount(),
                batch.memoryWordCount(), javaEvaluator, jniEvaluator, ffmEvaluator);
    }

    private static void measure(Config config, String mode, int requirementCount, int requirementsPerBehavior,
                                int behaviorCount, int memoryWordCount,
                                Evaluator javaEvaluator, Evaluator jniEvaluator, Evaluator ffmEvaluator) {
        if (ffmEvaluator == null && LatticeNative.isEntityFfmAllowed()) {
            throw new IllegalStateException(mode + " FFM evaluator unavailable");
        }
        Evaluator[] evaluators = ffmEvaluator == null
                ? new Evaluator[] {javaEvaluator, jniEvaluator}
                : new Evaluator[] {javaEvaluator, jniEvaluator, ffmEvaluator};
        int iterations = config.iterations > 0
                ? config.iterations
                : Math.max(4_000, Math.min(100_000, 4_000_000 / requirementCount));
        int warmupIterations = Math.max(1_000, iterations / 4);
        for (int round = 0; round < config.warmupRounds; ++round) {
            for (int offset = 0; offset < evaluators.length; ++offset) {
                measureOne(evaluators[(round + offset) % evaluators.length], warmupIterations);
            }
        }
        double[][] samples = new double[evaluators.length][config.sampleCount];
        for (int sample = 0; sample < config.sampleCount; ++sample) {
            for (int offset = 0; offset < evaluators.length; ++offset) {
                int backend = (sample + offset) % evaluators.length;
                samples[backend][sample] = measureOne(evaluators[backend], iterations);
            }
        }
        boolean nativeGate = NativeBrainEligibility.shouldUseNative(behaviorCount, requirementCount, memoryWordCount);
        for (int backend = 0; backend < evaluators.length; ++backend) {
            System.out.printf("%s,%d,%d,%d,%d,%s,%s,%.1f,%.1f%n", mode, requirementCount, requirementsPerBehavior,
                    behaviorCount, iterations, nativeGate ? "on" : "off", BACKENDS[backend],
                    percentile(samples[backend], 0.50), percentile(samples[backend], 0.95));
        }
    }

    private static double measureOne(Evaluator evaluator, int iterations) {
        int checksum = blackhole;
        long start = System.nanoTime();
        for (int iteration = 0; iteration < iterations; ++iteration) {
            checksum = 31 * checksum + evaluator.evaluate();
        }
        long elapsed = System.nanoTime() - start;
        blackhole = checksum;
        return (double)elapsed / iterations;
    }

    private static NativeBrainEligibility.Batch createBatch(int requirementCount, int requirementsPerBehavior) {
        int behaviorCount = requirementCount / requirementsPerBehavior;
        int entityCount = Math.min(32, behaviorCount);
        int memoryTypeCount = 128;
        int wordsPerEntity = 2;
        long[] registered = new long[entityCount * wordsPerEntity];
        long[] present = new long[registered.length];
        Arrays.fill(registered, -1L);
        for (int entity = 0; entity < entityCount; ++entity) {
            present[entity * wordsPerEntity] = 0x5555555555555555L ^ ((long)entity * 0x0101010101010101L);
            present[entity * wordsPerEntity + 1] = 0xAAAAAAAAAAAAAAAAL ^ ((long)entity * 0x1010101010101010L);
        }

        int[] behaviorEntities = new int[behaviorCount];
        int[] offsets = new int[behaviorCount + 1];
        int[] memoryIds = new int[requirementCount];
        byte[] statuses = new byte[requirementCount];
        int requirement = 0;
        for (int behavior = 0; behavior < behaviorCount; ++behavior) {
            behaviorEntities[behavior] = behavior % entityCount;
            offsets[behavior] = requirement;
            for (int local = 0; local < requirementsPerBehavior; ++local) {
                memoryIds[requirement] = Math.floorMod(behavior * 17 + local * 29, memoryTypeCount);
                statuses[requirement] = (byte)Math.floorMod(behavior + local, 3);
                ++requirement;
            }
        }
        offsets[behaviorCount] = requirementCount;
        return new NativeBrainEligibility.Batch(entityCount, memoryTypeCount, registered, present,
                behaviorEntities, offsets, memoryIds, statuses);
    }

    private static double percentile(double[] values, double percentile) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int index = (int)Math.ceil(sorted.length * percentile) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }

    @FunctionalInterface
    private interface Evaluator {
        int evaluate();
    }

    private record Config(int warmupRounds, int sampleCount, int iterations) {
        private static Config parse(String[] args) {
            int warmup = 4;
            int samples = 12;
            int iterations = 0;
            for (String argument : args) {
                if (argument.startsWith("--warmup=")) warmup = positive(argument, "--warmup=");
                else if (argument.startsWith("--samples=")) samples = positive(argument, "--samples=");
                else if (argument.startsWith("--iterations=")) iterations = positive(argument, "--iterations=");
                else throw new IllegalArgumentException("unknown benchmark argument: " + argument);
            }
            return new Config(warmup, samples, iterations);
        }

        private static int positive(String argument, String prefix) {
            int value = Integer.parseInt(argument.substring(prefix.length()));
            if (value <= 0) throw new IllegalArgumentException(prefix + " must be positive");
            return value;
        }
    }
}
