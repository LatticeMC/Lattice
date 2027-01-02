package com.latticemc.lattice.nativelib;

import static com.latticemc.lattice.nativelib.NativeApproachTargetSampler.CANDIDATE_STRIDE;
import static com.latticemc.lattice.nativelib.NativeApproachTargetSampler.OBSTACLE_STRIDE;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import com.latticemc.lattice.nativelib.NativeApproachTargetSampler.ForeignSamplers;
import com.latticemc.lattice.nativelib.NativeApproachTargetSampler.PreferredDistanceSampler;
import com.latticemc.lattice.nativelib.NativeFleeTargetSampler.FleeSampler;
import com.latticemc.lattice.nativelib.NativeWaterTargetSampler.WaterSampler;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class TargetSamplersFfm implements ForeignSamplers {
    private static final long CANDIDATE_BYTES = (long) CANDIDATE_STRIDE * Double.BYTES;
    private static final long OBSTACLE_BYTES = (long) OBSTACLE_STRIDE * Double.BYTES;
    private static final int INVALID_ARGUMENT = -2;

    private static final FunctionDescriptor PREFERRED_DISTANCE = FunctionDescriptor.of(JAVA_INT,
            ADDRESS, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
            ADDRESS, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE);
    private static final PreferredDistanceSampler APPROACH = findPreferredDistance("lattice_approach_target_v1");
    private static final PreferredDistanceSampler HOME = findPreferredDistance("lattice_home_target_v1");
    private static final MethodHandle FLEE = EntityDowncalls.find("lattice_flee_target_v1", FunctionDescriptor.of(JAVA_INT,
            ADDRESS, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
            ADDRESS, JAVA_INT, JAVA_DOUBLE));
    private static final MethodHandle WATER = EntityDowncalls.find("lattice_water_target_v1", FunctionDescriptor.of(JAVA_INT,
            ADDRESS, ADDRESS, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_INT, ADDRESS));

    // The owner thread reuses one small buffer across all four samplers. Its automatic arena follows
    // the thread-local segment's reachability. Larger requests use an arena confined to the call.
    // Every downcall borrows its slices synchronously and the kernels make no callbacks.
    private static final long REUSABLE_BYTES = 4096;
    private static final ThreadLocal<MemorySegment> REUSABLE = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(REUSABLE_BYTES, JAVA_DOUBLE.byteAlignment()));

    @Override
    public PreferredDistanceSampler approach() {
        return APPROACH;
    }

    @Override
    public FleeSampler flee() {
        return FLEE == null ? null : TargetSamplersFfm::sampleFlee;
    }

    @Override
    public PreferredDistanceSampler home() {
        return HOME;
    }

    @Override
    public WaterSampler water() {
        return WATER == null ? null : TargetSamplersFfm::sampleWater;
    }

    private static PreferredDistanceSampler findPreferredDistance(String symbol) {
        MethodHandle handle = EntityDowncalls.find(symbol, PREFERRED_DISTANCE);
        if (handle == null) {
            return null;
        }
        return (candidateXyz, candidateCount, selfX, selfY, selfZ, targetX, targetY, targetZ,
                obstacleAabbs, obstacleCount, preferredDistance, minClearance) ->
                samplePreferredDistance(handle, candidateXyz, candidateCount, selfX, selfY, selfZ, targetX, targetY, targetZ,
                        obstacleAabbs, obstacleCount, preferredDistance, minClearance);
    }

    private static int samplePreferredDistance(MethodHandle handle, double[] candidateXyz, int candidateCount,
                                               double selfX, double selfY, double selfZ,
                                               double targetX, double targetY, double targetZ,
                                               double[] obstacleAabbs, int obstacleCount,
                                               double preferredDistance, double minClearance) {
        long candidateBytes = candidateCount * CANDIDATE_BYTES;
        long obstacleBytes = obstacleCount * OBSTACLE_BYTES;
        long bytes = candidateBytes + obstacleBytes;
        try (Arena arena = overflowArena(bytes)) {
            MemorySegment scratch = scratch(arena, bytes);
            MemorySegment candidates = copyDoubles(candidateXyz, scratch, 0, candidateBytes);
            MemorySegment obstacles = copyDoubles(obstacleAabbs, scratch, candidateBytes, obstacleBytes);
            int index = (int) handle.invokeExact(candidates, candidateCount, selfX, selfY, selfZ, targetX, targetY, targetZ,
                    obstacles, obstacleCount, preferredDistance, minClearance);
            return checkIndex(index, candidateCount);
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice approach/home sampler: FFM call failed", error);
        }
    }

    private static int sampleFlee(double[] candidateXyz, int candidateCount, double selfX, double selfY, double selfZ,
                                  double threatX, double threatY, double threatZ,
                                  double[] obstacleAabbs, int obstacleCount, double minClearance) {
        long candidateBytes = candidateCount * CANDIDATE_BYTES;
        long obstacleBytes = obstacleCount * OBSTACLE_BYTES;
        long bytes = candidateBytes + obstacleBytes;
        try (Arena arena = overflowArena(bytes)) {
            MemorySegment scratch = scratch(arena, bytes);
            MemorySegment candidates = copyDoubles(candidateXyz, scratch, 0, candidateBytes);
            MemorySegment obstacles = copyDoubles(obstacleAabbs, scratch, candidateBytes, obstacleBytes);
            int index = (int) FLEE.invokeExact(candidates, candidateCount, selfX, selfY, selfZ, threatX, threatY, threatZ,
                    obstacles, obstacleCount, minClearance);
            return checkIndex(index, candidateCount);
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice flee sampler: FFM call failed", error);
        }
    }

    private static int sampleWater(double[] candidateXyz, boolean[] candidateIsWater, int candidateCount,
                                   double selfX, double selfY, double selfZ, boolean preferWater) {
        long candidateBytes = candidateCount * CANDIDATE_BYTES;
        long bytes = candidateBytes + 2L * candidateCount;
        try (Arena arena = overflowArena(bytes)) {
            MemorySegment scratch = scratch(arena, bytes);
            MemorySegment candidates = copyDoubles(candidateXyz, scratch, 0, candidateBytes);
            MemorySegment flags = MemorySegment.NULL;
            MemorySegment decodedFlags = MemorySegment.NULL;
            if (candidateCount != 0) {
                flags = scratch.asSlice(candidateBytes, candidateCount);
                decodedFlags = scratch.asSlice(candidateBytes + candidateCount, candidateCount);
                for (int i = 0; i < candidateCount; ++i) {
                    flags.setAtIndex(JAVA_BYTE, i, candidateIsWater[i] ? (byte) 1 : (byte) 0);
                }
            }
            int index = (int) WATER.invokeExact(candidates, flags, candidateCount, selfX, selfY, selfZ,
                    preferWater ? 1 : 0, decodedFlags);
            return checkIndex(index, candidateCount);
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice water sampler: FFM call failed", error);
        }
    }

    private static Arena overflowArena(long bytes) {
        return bytes > REUSABLE_BYTES ? Arena.ofConfined() : null;
    }

    private static MemorySegment scratch(Arena arena, long bytes) {
        if (bytes == 0) {
            return MemorySegment.NULL;
        }
        return arena == null ? REUSABLE.get() : arena.allocate(bytes, JAVA_DOUBLE.byteAlignment());
    }

    private static MemorySegment copyDoubles(double[] input, MemorySegment scratch, long offset, long bytes) {
        if (bytes == 0) {
            return MemorySegment.NULL;
        }
        MemorySegment prefix = scratch.asSlice(offset, bytes);
        MemorySegment.copy(MemorySegment.ofArray(input), 0, prefix, 0, bytes);
        return prefix;
    }

    private static int checkIndex(int index, int candidateCount) {
        if (index == INVALID_ARGUMENT) {
            throw new IllegalArgumentException("lattice target sampler: C ABI rejected arguments");
        }
        if (index < -1 || index >= candidateCount) {
            throw new IllegalStateException("lattice target sampler: invalid C ABI result " + index);
        }
        return index;
    }
}
