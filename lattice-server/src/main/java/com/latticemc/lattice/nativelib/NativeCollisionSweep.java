package com.latticemc.lattice.nativelib;

import java.util.Arrays;
import java.util.List;
import net.minecraft.world.phys.AABB;
import org.slf4j.LoggerFactory;

public final class NativeCollisionSweep {
    public static final int AABB_STRIDE = 6;
    public static final int MOVEMENT_STRIDE = 3;
    public static final double COLLISION_EPSILON = 1.0E-7;
    private static final int[] AXIS_ORDER_YXZ = {1, 0, 2};
    private static final int[] AXIS_ORDER_YZX = {1, 2, 0};
    private static volatile boolean nativeYzxAvailable = true;

    private NativeCollisionSweep() {}

    public static boolean isAvailable() {
        LatticeNative.ensureLoaded();
        return LatticeNative.isLoaded();
    }

    public static void adjustMovement(double[] moving,
                                      double[] movement,
                                      double[] obstacles,
                                      int obstacleCount) {
        validate(moving, movement, obstacles, obstacleCount);

        if (LatticeNative.isLoaded()) {
            if (LatticeNative.VERIFY) {
                double[] shadow = movement.clone();
                javaAdjustMovementVanilla(moving, shadow, obstacles, obstacleCount);
                adjustMovementNative(SweepKind.AOS, moving, movement, obstacles, obstacleCount,
                        !usesNativeAxisOrder(movement));
                if (!Arrays.equals(shadow, movement)) {
                    throw new AssertionError("lattice.verify: collision sweep mismatch"
                            + " jvm=" + Arrays.toString(shadow)
                            + " native=" + Arrays.toString(movement));
                }
                return;
            }
            adjustMovementNative(SweepKind.AOS, moving, movement, obstacles, obstacleCount,
                    !usesNativeAxisOrder(movement));
            return;
        }

        LatticeNative.logFallbackOnce("collision_sweep", "native collision sweep unavailable");
        javaAdjustMovementVanilla(moving, movement, obstacles, obstacleCount);
    }

    public static double calcMaxOffset(int axis,
                                        double[] moving,
                                        double desired,
                                        double[] obstacles,
                                        int obstacleCount) {
        if (desired == 0.0D) return 0.0D;
        if (obstacleCount == 0) return desired;
        validateOffset(moving, obstacles, obstacleCount);

        if (LatticeNative.isLoaded()) {
            if (LatticeNative.VERIFY) {
                double shadow = javaCalcMaxOffset(axis, moving, desired, obstacles, obstacleCount);
                double nativeResult = calcMaxOffsetNative(axis, moving, desired, obstacles, obstacleCount);
                if (Double.compare(shadow, nativeResult) != 0) {
                    throw new AssertionError(
                            "lattice.verify: calcMaxOffset mismatch axis=" + axis
                                    + " jvm=" + shadow + " native=" + nativeResult);
                }
                return shadow;
            }
            return calcMaxOffsetNative(axis, moving, desired, obstacles, obstacleCount);
        }

        LatticeNative.logFallbackOnce("collision_sweep", "native calcMaxOffset unavailable");
        return javaCalcMaxOffset(axis, moving, desired, obstacles, obstacleCount);
    }

    private static double calcMaxOffsetNative(int axis, double[] moving, double desired,
                                              double[] obstacles, int obstacleCount) {
        ForeignSweep foreign = Foreign.SWEEP;
        if (foreign != null && foreign.isCalcMaxOffsetAvailable()) {
            return foreign.calcMaxOffset(axis, moving, desired, obstacles, obstacleCount);
        }
        return nativeCalcMaxOffset(axis, moving, desired, obstacles, obstacleCount);
    }

    static boolean isFfmCalcMaxOffsetAvailable() {
        if (!isAvailable()) return false;
        ForeignSweep foreign = Foreign.SWEEP;
        return foreign != null && foreign.isCalcMaxOffsetAvailable();
    }

    static double calcMaxOffsetJni(int axis, double[] moving, double desired,
                                   double[] obstacles, int obstacleCount) {
        if (desired == 0.0D) return 0.0D;
        if (obstacleCount == 0) return desired;
        validateOffset(moving, obstacles, obstacleCount);
        return nativeCalcMaxOffset(axis, moving, desired, obstacles, obstacleCount);
    }

    static double calcMaxOffsetFfm(int axis, double[] moving, double desired,
                                   double[] obstacles, int obstacleCount) {
        if (desired == 0.0D) return 0.0D;
        if (obstacleCount == 0) return desired;
        validateOffset(moving, obstacles, obstacleCount);
        ForeignSweep foreign = LatticeNative.isLoaded() ? Foreign.SWEEP : null;
        if (foreign == null || !foreign.isCalcMaxOffsetAvailable()) {
            throw new IllegalStateException("FFM calcMaxOffset is unavailable");
        }
        return foreign.calcMaxOffset(axis, moving, desired, obstacles, obstacleCount);
    }

    public static double javaCalcMaxOffset(int axis,
                                           double[] moving,
                                           double desired,
                                           double[] obstacles,
                                           int obstacleCount) {
        if (desired == 0.0D) return 0.0D;
        if (obstacleCount == 0) return desired;

        for (int i = 0; i < obstacleCount; ++i) {
            desired = clampAxisEpsilon(axis, moving, desired, obstacles, i * AABB_STRIDE);
            if (desired == 0.0D) break;
        }
        return desired;
    }

    public static double[] flattenAabbs(List<AABB> aabbs) {
        double[] result = new double[aabbs.size() * AABB_STRIDE];
        for (int i = 0; i < aabbs.size(); ++i) {
            AABB box = aabbs.get(i);
            int base = i * AABB_STRIDE;
            result[base] = box.minX;
            result[base + 1] = box.minY;
            result[base + 2] = box.minZ;
            result[base + 3] = box.maxX;
            result[base + 4] = box.maxY;
            result[base + 5] = box.maxZ;
        }
        return result;
    }

    public static double[] flattenAabbsSoa(List<AABB> aabbs) {
        int count = aabbs.size();
        double[] result = new double[count * AABB_STRIDE];
        for (int i = 0; i < count; ++i) {
            AABB box = aabbs.get(i);
            result[i] = box.minX;
            result[count + i] = box.minY;
            result[count * 2 + i] = box.minZ;
            result[count * 3 + i] = box.maxX;
            result[count * 4 + i] = box.maxY;
            result[count * 5 + i] = box.maxZ;
        }
        return result;
    }

    public static void adjustMovementExperimentalSoa(double[] moving, double[] movement,
                                                      double[] obstacles, int obstacleCount,
                                                      boolean yzxOrder) {
        validate(moving, movement, obstacles, obstacleCount);
        if (obstacleCount > 0 && LatticeNative.isLoaded()) {
            adjustMovementNative(SweepKind.SOA, moving, movement, obstacles, obstacleCount, yzxOrder);
            return;
        }
        if (obstacleCount > 0) throw new IllegalStateException("Native collision sweep is unavailable");
    }

    public static boolean adjustMovementExperimentalGather(double[] moving, double[] movement,
                                                            double[] obstacles, int obstacleCount,
                                                            boolean yzxOrder) {
        validate(moving, movement, obstacles, obstacleCount);
        if (!LatticeNative.isLoaded()) {
            throw new IllegalStateException("Native collision sweep is unavailable");
        }
        return adjustMovementNative(SweepKind.GATHER, moving, movement, obstacles, obstacleCount, yzxOrder);
    }

    static boolean isFfmSweepAvailable(SweepKind kind) {
        return isAvailable() && foreignSweep(kind) != null;
    }

    static boolean adjustMovementJni(SweepKind kind, double[] moving, double[] movement,
                                     double[] obstacles, int obstacleCount, boolean yzxOrder) {
        validate(moving, movement, obstacles, obstacleCount);
        return adjustMovementJniValidated(kind, moving, movement, obstacles, obstacleCount, yzxOrder);
    }

    static boolean adjustMovementFfm(SweepKind kind, double[] moving, double[] movement,
                                     double[] obstacles, int obstacleCount, boolean yzxOrder) {
        validate(moving, movement, obstacles, obstacleCount);
        if (usesJniAliasing(kind, movement, obstacles, obstacleCount, yzxOrder)) {
            throw new IllegalArgumentException("Aliased YXZ AoS movement and obstacles require JNI");
        }
        ForeignSweep foreign = LatticeNative.isLoaded() ? foreignSweep(kind) : null;
        if (foreign == null) {
            throw new IllegalStateException("FFM collision sweep is unavailable for " + kind);
        }
        return foreign.adjustMovement(kind, moving, movement, obstacles, obstacleCount, yzxOrder);
    }

    private static boolean adjustMovementNative(SweepKind kind, double[] moving, double[] movement,
                                                double[] obstacles, int obstacleCount, boolean yzxOrder) {
        if (!usesJniAliasing(kind, movement, obstacles, obstacleCount, yzxOrder)) {
            ForeignSweep foreign = foreignSweep(kind);
            if (foreign != null) {
                return foreign.adjustMovement(kind, moving, movement, obstacles, obstacleCount, yzxOrder);
            }
        }
        return adjustMovementJniValidated(kind, moving, movement, obstacles, obstacleCount, yzxOrder);
    }

    private static boolean usesJniAliasing(SweepKind kind, double[] movement, double[] obstacles,
                                           int obstacleCount, boolean yzxOrder) {
        // YXZ AoS JNI may expose writes to movement as later obstacle reads when the arrays are shared.
        return kind == SweepKind.AOS && !yzxOrder && obstacleCount > 0 && movement == obstacles;
    }

    private static ForeignSweep foreignSweep(SweepKind kind) {
        ForeignSweep foreign = Foreign.SWEEP;
        return foreign != null && foreign.isSweepAvailable(kind) ? foreign : null;
    }

    private static boolean adjustMovementJniValidated(SweepKind kind, double[] moving, double[] movement,
                                                       double[] obstacles, int obstacleCount, boolean yzxOrder) {
        switch (kind) {
            case AOS -> nativeAdjustMovementOrdered(moving, movement, obstacles, obstacleCount, yzxOrder);
            case SOA -> nativeAdjustMovementSoa(moving, movement, obstacles, obstacleCount, yzxOrder);
            case GATHER -> {
                return nativeAdjustMovementGather(moving, movement, obstacles, obstacleCount, yzxOrder);
            }
        }
        return true;
    }

    private static double clampAxisEpsilon(int axis,
                                           double[] moving,
                                           double desired,
                                           double[] obstacles,
                                           int obstacleBase) {
        if (desired == 0.0D) return 0.0D;

        int axis1 = (axis + 1) % 3;
        int axis2 = (axis + 2) % 3;
        if (moving[axis1] - obstacles[obstacleBase + axis1 + 3] >= -COLLISION_EPSILON
                || moving[axis1 + 3] - obstacles[obstacleBase + axis1] <= COLLISION_EPSILON) {
            return desired;
        }
        if (moving[axis2] - obstacles[obstacleBase + axis2 + 3] >= -COLLISION_EPSILON
                || moving[axis2 + 3] - obstacles[obstacleBase + axis2] <= COLLISION_EPSILON) {
            return desired;
        }

        if (desired > 0.0D) {
            double maxMove = obstacles[obstacleBase + axis] - moving[axis + 3];
            if (maxMove < -COLLISION_EPSILON) return desired;
            if (maxMove < desired) return maxMove;
        } else {
            double maxMove = obstacles[obstacleBase + axis + 3] - moving[axis];
            if (maxMove > COLLISION_EPSILON) return desired;
            if (maxMove > desired) return maxMove;
        }
        return desired;
    }

    private static void nativeAdjustMovementOrdered(double[] moving,
                                                    double[] movement,
                                                    double[] obstacles,
                                                    int obstacleCount,
                                                    boolean yzxOrder) {
        if (!yzxOrder) {
            nativeAdjustMovement(moving, movement, obstacles, obstacleCount);
            return;
        }

        if (nativeYzxAvailable) {
            try {
                nativeAdjustMovementYzx(moving, movement, obstacles, obstacleCount);
                return;
            } catch (UnsatisfiedLinkError error) {
                synchronized (NativeCollisionSweep.class) {
                    if (nativeYzxAvailable) {
                        nativeYzxAvailable = false;
                        LoggerFactory.getLogger("LatticeNative").warn(
                                "Native YZX collision sweep unavailable; retaining legacy native sweep: {}",
                                error.getMessage());
                    }
                }
            }
        }

        double[] remappedMoving = remapAabbXzy(moving);
        double[] remappedMovement = {movement[2], movement[1], movement[0]};
        double[] remappedObstacles = remapAabbsXzy(obstacles, obstacleCount);
        nativeAdjustMovement(remappedMoving, remappedMovement, remappedObstacles, obstacleCount);
        movement[0] = remappedMovement[2];
        movement[1] = remappedMovement[1];
        movement[2] = remappedMovement[0];
    }

    private static boolean usesNativeAxisOrder(double[] movement) {
        return Math.abs(movement[0]) >= Math.abs(movement[2]);
    }

    public static void javaAdjustMovementVanilla(double[] moving,
                                                 double[] movement,
                                                 double[] obstacles,
                                                 int obstacleCount) {
        javaAdjustMovement(moving, movement, obstacles, obstacleCount, !usesNativeAxisOrder(movement));
    }

    static void javaAdjustMovement(double[] moving, double[] movement, double[] obstacles,
                                   int obstacleCount, boolean yzxOrder) {
        javaAdjustMovement(moving, movement, obstacles, obstacleCount, yzxOrder ? AXIS_ORDER_YZX : AXIS_ORDER_YXZ);
    }

    public static void javaAdjustMovement(double[] moving,
                                          double[] movement,
                                          double[] obstacles,
                                          int obstacleCount) {
        javaAdjustMovement(moving, movement, obstacles, obstacleCount, AXIS_ORDER_YXZ);
    }

    private static void javaAdjustMovement(double[] moving,
                                           double[] movement,
                                           double[] obstacles,
                                           int obstacleCount,
                                           int[] axisOrder) {
        if (obstacleCount == 0) return;

        double[] current = moving.clone();
        for (int axis : axisOrder) {
            double adjusted = movement[axis];
            for (int i = 0; i < obstacleCount; ++i) {
                adjusted = clampAxis(axis, current, adjusted, obstacles, i * AABB_STRIDE);
                if (adjusted == 0.0D) break;
            }
            movement[axis] = adjusted;
            if (adjusted != 0.0D) {
                current[axis] += adjusted;
                current[axis + 3] += adjusted;
            }
        }
    }

    private static double clampAxis(int axis,
                                    double[] moving,
                                    double desired,
                                    double[] obstacles,
                                    int obstacleBase) {
        if (desired == 0.0D) return 0.0D;

        int axis1 = (axis + 1) % 3;
        int axis2 = (axis + 2) % 3;
        if (moving[axis1] - obstacles[obstacleBase + axis1 + 3] >= -COLLISION_EPSILON
                || moving[axis1 + 3] - obstacles[obstacleBase + axis1] <= COLLISION_EPSILON) {
            return desired;
        }
        if (moving[axis2] - obstacles[obstacleBase + axis2 + 3] >= -COLLISION_EPSILON
                || moving[axis2 + 3] - obstacles[obstacleBase + axis2] <= COLLISION_EPSILON) {
            return desired;
        }

        if (desired > 0.0D) {
            double maxMove = obstacles[obstacleBase + axis] - moving[axis + 3];
            if (maxMove < -COLLISION_EPSILON) return desired;
            if (maxMove < desired) return maxMove;
        } else {
            double maxMove = obstacles[obstacleBase + axis + 3] - moving[axis];
            if (maxMove > COLLISION_EPSILON) return desired;
            if (maxMove > desired) return maxMove;
        }
        return desired;
    }

    private static double[] remapAabbXzy(double[] aabb) {
        return new double[] {
                aabb[2], aabb[1], aabb[0],
                aabb[5], aabb[4], aabb[3],
        };
    }

    private static double[] remapAabbsXzy(double[] aabbs, int obstacleCount) {
        double[] remapped = new double[obstacleCount * AABB_STRIDE];
        for (int i = 0; i < obstacleCount; ++i) {
            int base = i * AABB_STRIDE;
            remapped[base] = aabbs[base + 2];
            remapped[base + 1] = aabbs[base + 1];
            remapped[base + 2] = aabbs[base];
            remapped[base + 3] = aabbs[base + 5];
            remapped[base + 4] = aabbs[base + 4];
            remapped[base + 5] = aabbs[base + 3];
        }
        return remapped;
    }

    private static void validateOffset(double[] moving, double[] obstacles, int obstacleCount) {
        if (moving == null || moving.length < AABB_STRIDE) {
            throw new IllegalArgumentException("moving array too short");
        }
        if (obstacleCount < 0) {
            throw new IllegalArgumentException("negative count");
        }
        validateObstacleStorage(obstacles, obstacleCount);
    }

    private static void validate(double[] moving,
                                 double[] movement,
                                 double[] obstacles,
                                 int obstacleCount) {
        if (moving == null || movement == null) {
            throw new IllegalArgumentException("null moving/movement array");
        }
        if (moving.length < AABB_STRIDE || movement.length < MOVEMENT_STRIDE) {
            throw new IllegalArgumentException("moving/movement array too short");
        }
        if (obstacleCount < 0) {
            throw new IllegalArgumentException("negative obstacle count");
        }
        validateObstacleStorage(obstacles, obstacleCount);
    }

    private static void validateObstacleStorage(double[] obstacles, int obstacleCount) {
        long values = (long) obstacleCount * AABB_STRIDE;
        if (values > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("obstacle count too large");
        }
        if (values > 0 && (obstacles == null || obstacles.length < values)) {
            throw new IllegalArgumentException("obstacles array too short");
        }
    }

    enum SweepKind { AOS, SOA, GATHER }

    interface ForeignSweep {
        boolean isCalcMaxOffsetAvailable();

        double calcMaxOffset(int axis, double[] moving, double desired, double[] obstacles, int obstacleCount);

        boolean isSweepAvailable(SweepKind kind);

        boolean adjustMovement(SweepKind kind, double[] moving, double[] movement,
                               double[] obstacles, int obstacleCount, boolean yzxOrder);
    }

    private static final class Foreign {
        private static final ForeignSweep SWEEP = EntityForeign.load(ForeignSweep.class, "CollisionFfm");
    }

    private static native void nativeAdjustMovement(
            double[] moving,
            double[] movement,
            double[] obstacles,
            int obstacleCount);

    private static native void nativeAdjustMovementYzx(
            double[] moving,
            double[] movement,
            double[] obstacles,
            int obstacleCount);

    private static native void nativeAdjustMovementSoa(
            double[] moving,
            double[] movement,
            double[] obstacles,
            int obstacleCount,
            boolean yzxOrder);

    private static native boolean nativeAdjustMovementGather(
            double[] moving,
            double[] movement,
            double[] obstacles,
            int obstacleCount,
            boolean yzxOrder);

    private static native double nativeCalcMaxOffset(
            int axis,
            double[] moving,
            double desired,
            double[] obstacles,
            int obstacleCount);
}
