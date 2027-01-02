package com.latticemc.lattice.nativelib;

import static com.latticemc.lattice.nativelib.NativeCollisionSweep.AABB_STRIDE;
import static com.latticemc.lattice.nativelib.NativeCollisionSweep.MOVEMENT_STRIDE;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import com.latticemc.lattice.nativelib.NativeCollisionSweep.SweepKind;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class CollisionFfm implements NativeCollisionSweep.ForeignSweep {
    private static final long AABB_BYTES = (long) AABB_STRIDE * Double.BYTES;
    private static final long MOVEMENT_BYTES = (long) MOVEMENT_STRIDE * Double.BYTES;
    // JNI_OnLoad prepares CPU dispatch before these bounded calls expose heap segments.
    private static final long MAX_CRITICAL_COMPARISONS = 1024L;
    private static final FunctionDescriptor SWEEP_DESCRIPTOR = FunctionDescriptor.of(
            JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT);
    private static final Downcalls CALC = Downcalls.find("lattice_collision_calc_max_offset_v1",
            FunctionDescriptor.of(JAVA_DOUBLE, JAVA_INT, ADDRESS, JAVA_DOUBLE, ADDRESS, JAVA_INT));
    private static final Downcalls AOS = Downcalls.find("lattice_collision_adjust_movement_v1", SWEEP_DESCRIPTOR);
    private static final Downcalls SOA = Downcalls.find("lattice_collision_adjust_movement_soa_v1", SWEEP_DESCRIPTOR);
    private static final Downcalls GATHER = Downcalls.find("lattice_collision_adjust_movement_gather_v1", SWEEP_DESCRIPTOR);

    @Override
    public boolean isCalcMaxOffsetAvailable() {
        return CALC.normal() != null;
    }

    @Override
    public double calcMaxOffset(int axis, double[] moving, double desired, double[] obstacles, int obstacleCount) {
        if (axis < 0 || axis >= MOVEMENT_STRIDE) {
            throw new IllegalArgumentException("lattice calcMaxOffset: invalid axis");
        }
        MemorySegment heapMoving = MemorySegment.ofArray(moving);
        MemorySegment heapObstacles = MemorySegment.ofArray(obstacles);
        try {
            if (CALC.critical() != null && obstacleCount <= MAX_CRITICAL_COMPARISONS) {
                return (double) CALC.critical().invokeExact(axis, heapMoving, desired, heapObstacles, obstacleCount);
            }

            long obstacleBytes = obstacleCount * AABB_BYTES;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment scratch = arena.allocate(AABB_BYTES + obstacleBytes, Double.BYTES);
                MemorySegment nativeMoving = copyToScratch(scratch, 0, AABB_BYTES, heapMoving);
                MemorySegment nativeObstacles = copyToScratch(scratch, AABB_BYTES, obstacleBytes, heapObstacles);
                return (double) CALC.normal().invokeExact(axis, nativeMoving, desired, nativeObstacles, obstacleCount);
            }
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice collision: FFM calcMaxOffset failed", error);
        }
    }

    @Override
    public boolean isSweepAvailable(SweepKind kind) {
        return sweepDowncalls(kind).normal() != null;
    }

    @Override
    public boolean adjustMovement(SweepKind kind, double[] moving, double[] movement,
                                  double[] obstacles, int obstacleCount, boolean yzxOrder) {
        if (obstacleCount == 0) return true;

        Downcalls calls = sweepDowncalls(kind);
        MemorySegment heapMoving = MemorySegment.ofArray(moving);
        MemorySegment heapMovement = MemorySegment.ofArray(movement);
        MemorySegment heapObstacles = MemorySegment.ofArray(obstacles);
        int order = yzxOrder ? 1 : 0;
        try {
            // YZX, SoA, and gather take an independent output snapshot in JNI.
            if (calls.critical() != null && (long) obstacleCount * MOVEMENT_STRIDE <= MAX_CRITICAL_COMPARISONS
                    && movement != obstacles) {
                int result = (int) calls.critical().invokeExact(heapMoving, heapMovement, heapObstacles, obstacleCount, order);
                return wasApplied(kind, result);
            }

            long obstacleBytes = obstacleCount * AABB_BYTES;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment scratch = arena.allocate(AABB_BYTES + MOVEMENT_BYTES + obstacleBytes, Double.BYTES);
                MemorySegment nativeMoving = copyToScratch(scratch, 0, AABB_BYTES, heapMoving);
                MemorySegment nativeMovement = copyToScratch(scratch, AABB_BYTES, MOVEMENT_BYTES, heapMovement);
                MemorySegment nativeObstacles = copyToScratch(scratch, AABB_BYTES + MOVEMENT_BYTES, obstacleBytes, heapObstacles);
                int result = (int) calls.normal().invokeExact(nativeMoving, nativeMovement, nativeObstacles, obstacleCount, order);
                if (!wasApplied(kind, result)) return false;
                MemorySegment.copy(nativeMovement, 0, heapMovement, 0, MOVEMENT_BYTES);
                return true;
            }
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice collision: FFM sweep failed", error);
        }
    }

    private static Downcalls sweepDowncalls(SweepKind kind) {
        return switch (kind) {
            case AOS -> AOS;
            case SOA -> SOA;
            case GATHER -> GATHER;
        };
    }

    private static boolean wasApplied(SweepKind kind, int result) {
        if (result == 1) return true;
        if (result == 0 && kind == SweepKind.GATHER) return false;
        throw new IllegalStateException("lattice collision: unexpected sweep status " + result);
    }

    private static MemorySegment copyToScratch(MemorySegment scratch, long offset, long bytes, MemorySegment input) {
        MemorySegment target = scratch.asSlice(offset, bytes);
        MemorySegment.copy(input, 0, target, 0, bytes);
        return target;
    }

    private record Downcalls(MethodHandle normal, MethodHandle critical) {
        private static Downcalls find(String symbol, FunctionDescriptor descriptor) {
            MethodHandle normal = EntityDowncalls.find(symbol, descriptor);
            if (normal == null) return new Downcalls(null, null);
            try {
                return new Downcalls(normal, EntityDowncalls.find(symbol, descriptor, Linker.Option.critical(true)));
            } catch (UnsupportedOperationException unavailableCriticalCall) {
                return new Downcalls(normal, null);
            }
        }
    }
}
