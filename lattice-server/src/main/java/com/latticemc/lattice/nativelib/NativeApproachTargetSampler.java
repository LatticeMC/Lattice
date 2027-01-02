package com.latticemc.lattice.nativelib;

public final class NativeApproachTargetSampler {
    static final int CANDIDATE_STRIDE = 3;
    static final int OBSTACLE_STRIDE = 6;

    private NativeApproachTargetSampler() {}

    public static boolean isAvailable() {
        LatticeNative.ensureLoaded();
        return LatticeNative.isLoaded();
    }

    public static int sampleApproachTarget(double[] candidateXyz,
                                           int candidateCount,
                                           double selfX,
                                           double selfY,
                                           double selfZ,
                                           double targetX,
                                           double targetY,
                                           double targetZ,
                                           double[] obstacleAabbs,
                                           int obstacleCount,
                                           double preferredDistance,
                                           double minClearance) {
        if (candidateCount < 0 || obstacleCount < 0) {
            throw new IllegalArgumentException("negative count");
        }
        if (candidateCount > 0 && (candidateXyz == null || candidateCount > candidateXyz.length / CANDIDATE_STRIDE)) {
            throw new IllegalArgumentException("candidate array too short");
        }
        if (obstacleCount > 0 && (obstacleAabbs == null || obstacleCount > obstacleAabbs.length / OBSTACLE_STRIDE)) {
            throw new IllegalArgumentException("obstacle array too short");
        }

        if (NativeTargetSamplerGate.shouldUseNative(candidateCount, obstacleCount)) {
            LatticeNative.ensureLoaded();
            if (LatticeNative.isLoaded()) {
                ForeignSamplers foreign = foreignSamplers();
                PreferredDistanceSampler sampler = foreign == null ? null : foreign.approach();
                if (sampler != null) {
                    return sampler.sample(candidateXyz, candidateCount,
                            selfX, selfY, selfZ, targetX, targetY, targetZ,
                            obstacleAabbs, obstacleCount, preferredDistance, minClearance);
                }
                return nativeSampleApproachTarget(candidateXyz, candidateCount,
                        selfX, selfY, selfZ,
                        targetX, targetY, targetZ,
                        obstacleAabbs, obstacleCount,
                        preferredDistance,
                        minClearance);
            }
            LatticeNative.logFallbackOnce("approach_target_sampler", "native approach target sampler unavailable");
        }
        return javaSampleApproachTarget(candidateXyz, candidateCount,
                selfX, selfY, selfZ,
                targetX, targetY, targetZ,
                obstacleAabbs, obstacleCount,
                preferredDistance,
                minClearance);
    }

    public static int javaSampleApproachTarget(double[] candidateXyz,
                                               int candidateCount,
                                               double selfX,
                                               double selfY,
                                               double selfZ,
                                               double targetX,
                                               double targetY,
                                               double targetZ,
                                               double[] obstacleAabbs,
                                               int obstacleCount,
                                               double preferredDistance,
                                               double minClearance) {
        double preferredSq = preferredDistance * preferredDistance;
        double bestScore = Double.NEGATIVE_INFINITY;
        int bestIndex = -1;

        for (int i = 0; i < candidateCount; ++i) {
            double x = candidateXyz[i * 3];
            double y = candidateXyz[i * 3 + 1];
            double z = candidateXyz[i * 3 + 2];
            if (collides(obstacleAabbs, obstacleCount, x, y, z, minClearance)) continue;

            double candidateTargetSq = sqDistance(x, y, z, targetX, targetY, targetZ);
            double candidateSelfSq = sqDistance(x, y, z, selfX, selfY, selfZ);
            double distanceError = Math.abs(candidateTargetSq - preferredSq);
            double score = -distanceError - candidateSelfSq * 0.10;
            if (score > bestScore) {
                bestScore = score;
                bestIndex = i;
            }
        }

        return bestIndex;
    }

    private static boolean collides(double[] obstacleAabbs,
                                    int obstacleCount,
                                    double x,
                                    double y,
                                    double z,
                                    double minClearance) {
        if (obstacleAabbs == null || obstacleCount == 0) return false;
        double minX = x - minClearance;
        double minY = y;
        double minZ = z - minClearance;
        double maxX = x + minClearance;
        double maxY = y + 1.0;
        double maxZ = z + minClearance;
        for (int i = 0; i < obstacleCount; ++i) {
            int base = i * 6;
            if (minX <= obstacleAabbs[base + 3] && maxX >= obstacleAabbs[base]
                    && minY <= obstacleAabbs[base + 4] && maxY >= obstacleAabbs[base + 1]
                    && minZ <= obstacleAabbs[base + 5] && maxZ >= obstacleAabbs[base + 2]) {
                return true;
            }
        }
        return false;
    }

    private static double sqDistance(double ax, double ay, double az,
                                     double bx, double by, double bz) {
        double dx = ax - bx;
        double dy = ay - by;
        double dz = az - bz;
        return dx * dx + dy * dy + dz * dz;
    }

    // Called after the native library has loaded, so symbol misses can be cached.
    static ForeignSamplers foreignSamplers() {
        return ForeignHolder.SAMPLERS;
    }

    private static final class ForeignHolder {
        private static final ForeignSamplers SAMPLERS = EntityForeign.load(ForeignSamplers.class, "TargetSamplersFfm");
    }

    // A missing symbol leaves just that sampler on JNI. Samplers accept prevalidated array prefixes.
    interface ForeignSamplers {
        PreferredDistanceSampler approach();
        NativeFleeTargetSampler.FleeSampler flee();
        PreferredDistanceSampler home();
        NativeWaterTargetSampler.WaterSampler water();
    }

    @FunctionalInterface
    interface PreferredDistanceSampler {
        int sample(double[] candidateXyz, int candidateCount,
                   double selfX, double selfY, double selfZ,
                   double targetX, double targetY, double targetZ,
                   double[] obstacleAabbs, int obstacleCount, double preferredDistance, double minClearance);
    }

    static native int nativeSampleApproachTarget(
            double[] candidateXyz,
            int candidateCount,
            double selfX,
            double selfY,
            double selfZ,
            double targetX,
            double targetY,
            double targetZ,
            double[] obstacleAabbs,
            int obstacleCount,
            double preferredDistance,
            double minClearance);
}
