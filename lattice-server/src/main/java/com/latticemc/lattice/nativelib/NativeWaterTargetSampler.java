package com.latticemc.lattice.nativelib;

import static com.latticemc.lattice.nativelib.NativeApproachTargetSampler.CANDIDATE_STRIDE;

import com.latticemc.lattice.nativelib.NativeApproachTargetSampler.ForeignSamplers;

public final class NativeWaterTargetSampler {
    private NativeWaterTargetSampler() {}

    public static boolean isAvailable() {
        LatticeNative.ensureLoaded();
        return LatticeNative.isLoaded();
    }

    public static int sampleWaterTarget(double[] candidateXyz,
                                        boolean[] candidateIsWater,
                                        int candidateCount,
                                        double selfX,
                                        double selfY,
                                        double selfZ,
                                        boolean preferWater) {
        if (candidateCount < 0) {
            throw new IllegalArgumentException("negative count");
        }
        if (candidateCount > 0 && (candidateXyz == null || candidateCount > candidateXyz.length / CANDIDATE_STRIDE)) {
            throw new IllegalArgumentException("candidate array too short");
        }
        if (candidateCount > 0 && (candidateIsWater == null || candidateIsWater.length < candidateCount)) {
            throw new IllegalArgumentException("water flag array too short");
        }

        if (NativeTargetSamplerGate.shouldUseNative(candidateCount)) {
            LatticeNative.ensureLoaded();
        }
        if (NativeTargetSamplerGate.shouldUseNative(candidateCount) && LatticeNative.isLoaded()) {
            ForeignSamplers foreign = NativeApproachTargetSampler.foreignSamplers();
            WaterSampler sampler = foreign == null ? null : foreign.water();
            if (sampler != null) {
                return sampler.sample(candidateXyz, candidateIsWater, candidateCount, selfX, selfY, selfZ, preferWater);
            }
            return nativeSampleWaterTarget(candidateXyz, candidateIsWater, candidateCount,
                    selfX, selfY, selfZ, preferWater);
        }
        LatticeNative.logFallbackOnce("water_target_sampler", "native water target sampler unavailable");
        return javaSampleWaterTarget(candidateXyz, candidateIsWater, candidateCount,
                selfX, selfY, selfZ, preferWater);
    }

    public static int javaSampleWaterTarget(double[] candidateXyz,
                                            boolean[] candidateIsWater,
                                            int candidateCount,
                                            double selfX,
                                            double selfY,
                                            double selfZ,
                                            boolean preferWater) {
        double bestScore = Double.NEGATIVE_INFINITY;
        int bestIndex = -1;
        for (int i = 0; i < candidateCount; ++i) {
            double x = candidateXyz[i * 3];
            double y = candidateXyz[i * 3 + 1];
            double z = candidateXyz[i * 3 + 2];
            double dx = x - selfX;
            double dy = y - selfY;
            double dz = z - selfZ;
            double distancePenalty = (dx * dx + dy * dy + dz * dz) * 0.10;
            double terrainBonus = candidateIsWater[i] == preferWater ? 10.0 : 0.0;
            double score = terrainBonus - distancePenalty;
            if (score > bestScore) {
                bestScore = score;
                bestIndex = i;
            }
        }
        return bestIndex;
    }

    @FunctionalInterface
    interface WaterSampler {
        int sample(double[] candidateXyz, boolean[] candidateIsWater, int candidateCount,
                   double selfX, double selfY, double selfZ, boolean preferWater);
    }

    static native int nativeSampleWaterTarget(
            double[] candidateXyz,
            boolean[] candidateIsWater,
            int candidateCount,
            double selfX,
            double selfY,
            double selfZ,
            boolean preferWater);
}
