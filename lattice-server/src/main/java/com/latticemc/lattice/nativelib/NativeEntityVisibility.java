package com.latticemc.lattice.nativelib;

import java.util.Arrays;

public final class NativeEntityVisibility {
    private NativeEntityVisibility() {}

    public static int rowLongs(int playerCount) {
        return (playerCount + 63) >>> 6;
    }

    public static boolean isAvailable() {
        LatticeNative.ensureLoaded();
        return LatticeNative.isLoaded();
    }

    public static boolean hasFfmBackend() {
        return isAvailable() && Foreign.SCANNER != null && Foreign.SCANNER.isAvailable();
    }

    public static void scan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                            double[] playerXyz, int playerCount,
                            long[] visibility) {
        int needed = validateOutput(entityCount, playerCount, visibility);
        if (!LatticeNative.isLoaded()) {
            LatticeNative.logFallbackOnce("entity_visibility", "native tracked-player visibility scan unavailable");
            javaScan(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility);
            return;
        }
        validateInputs(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount);

        long[] shadow = null;
        if (LatticeNative.VERIFY) {
            shadow = new long[needed];
            javaScan(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, shadow);
        }
        if (!tryFfmScan(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility, needed)) {
            nativeScanVisibility(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility);
        }
        if (shadow != null) {
            int firstDiff = Arrays.mismatch(shadow, 0, needed, visibility, 0, needed);
            if (firstDiff >= 0) {
                throw new AssertionError(
                        "lattice.verify: entity-visibility mismatch at long " + firstDiff
                                + " jvm=0x" + Long.toHexString(shadow[firstDiff])
                                + " native=0x" + Long.toHexString(visibility[firstDiff]));
            }
        }
    }

    static boolean tryFfmScan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                              double[] playerXyz, int playerCount, long[] visibility) {
        if (!LatticeNative.isLoaded()) return false;
        int needed = validateOutput(entityCount, playerCount, visibility);
        validateInputs(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount);
        return tryFfmScan(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility, needed);
    }

    private static boolean tryFfmScan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                                      double[] playerXyz, int playerCount, long[] visibility, int needed) {
        ForeignScan scanner = Foreign.SCANNER;
        return scanner != null && scanner.scan(entityXyz, entityRangeSq, entityCount,
                playerXyz, playerCount, visibility, needed);
    }

    private static int validateOutput(int entityCount, int playerCount, long[] visibility) {
        if (visibility == null) throw new IllegalArgumentException("null visibility");
        if (entityCount < 0 || playerCount < 0) {
            throw new IllegalArgumentException("negative count");
        }
        long needed = (long) entityCount * rowLongs(playerCount);
        if (visibility.length < needed) {
            throw new IllegalArgumentException("visibility array too short");
        }
        return (int) needed;
    }

    private static void validateInputs(double[] entityXyz, double[] entityRangeSq, int entityCount,
                                       double[] playerXyz, int playerCount) {
        if (entityCount > 0) {
            if (entityXyz == null || entityRangeSq == null) {
                throw new IllegalArgumentException("lattice entity-vis: null entity arrays");
            }
            if (entityXyz.length < 3L * entityCount || entityRangeSq.length < entityCount) {
                throw new IllegalArgumentException("lattice entity-vis: entity arrays too short");
            }
        }
        if (playerCount > 0) {
            if (playerXyz == null) {
                throw new IllegalArgumentException("lattice entity-vis: null player array");
            }
            if (playerXyz.length < 3L * playerCount) {
                throw new IllegalArgumentException("lattice entity-vis: player array too short");
            }
        }
    }

    public static void javaScan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                         double[] playerXyz, int playerCount, long[] visibility) {
        int row = rowLongs(playerCount);
        Arrays.fill(visibility, 0, entityCount * row, 0L);
        if (entityCount == 0 || playerCount == 0) return;

        for (int i = 0; i < entityCount; ++i) {
            double ex = entityXyz[i * 3];
            double ey = entityXyz[i * 3 + 1];
            double ez = entityXyz[i * 3 + 2];
            double r2 = entityRangeSq[i];
            int rowBase = i * row;
            for (int j = 0; j < playerCount; ++j) {
                double dx = playerXyz[j * 3] - ex;
                double dy = playerXyz[j * 3 + 1] - ey;
                double dz = playerXyz[j * 3 + 2] - ez;
                double d2 = dx * dx + dy * dy + dz * dz;
                if (d2 <= r2) {
                    visibility[rowBase + (j >>> 6)] |= 1L << (j & 63);
                }
            }
        }
    }

    // Direct JNI entry for same-package benchmarks with prevalidated inputs.
    static native void nativeScanVisibility(
            double[] entityXyz, double[] entityRangeSq, int entityCount,
            double[] playerXyz, int playerCount,
            long[] visibility);

    interface ForeignScan {
        boolean isAvailable();

        boolean scan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                     double[] playerXyz, int playerCount, long[] visibility, int needed);
    }

    private static final class Foreign {
        private static final ForeignScan SCANNER = EntityForeign.load(ForeignScan.class, "VisibilityFfm");
    }
}
