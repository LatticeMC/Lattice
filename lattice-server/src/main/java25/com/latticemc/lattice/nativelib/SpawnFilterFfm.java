package com.latticemc.lattice.nativelib;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.invoke.MethodHandle;

final class SpawnFilterFfm implements NativeSpawnFilter.ForeignFilter {
    private static final long REUSABLE_BYTES = 4096;
    private static final ThreadLocal<MemorySegment> REUSABLE = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(REUSABLE_BYTES, 8));
    private static final MethodHandle FILTER = EntityDowncalls.find("lattice_spawn_filter_v1",
            FunctionDescriptor.of(JAVA_INT,
                    ADDRESS, JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG,
                    ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG,
                    JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT,
                    JAVA_DOUBLE, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS));

    @Override
    public boolean isAvailable() {
        return FILTER != null;
    }

    @Override
    public int filter(double[] candidateXyz, int candidateCount, double[] candidateDims,
                      long[][] sectionStorages, int[] sectionElementBits, long[] sectionPassMasks,
                      int sectionCount, int sectionBaseY, double[] entityAabbs, int entityCount,
                      double[] playerXyz, int playerCount, double maxSpawnDistanceSq, long[] acceptable) {
        if (candidateCount < 0 || sectionCount < 0 || entityCount < 0 || playerCount < 0) {
            throw new IllegalArgumentException("negative count");
        }
        require(candidateXyz == null ? 0 : candidateXyz.length, 3L * candidateCount, "candidates");
        require(candidateDims == null ? 2L * candidateCount : candidateDims.length, 2L * candidateCount, "dimensions");
        require(entityAabbs == null ? 0 : entityAabbs.length, 6L * entityCount, "entities");
        require(playerXyz == null ? 0 : playerXyz.length, 3L * playerCount, "players");
        long bitmapWords = (candidateCount + 63L) >>> 6;
        if (acceptable == null) throw new IllegalArgumentException("null acceptable");
        require(acceptable.length, bitmapWords, "acceptable");
        if (sectionCount > 0) {
            require(sectionElementBits == null ? 0 : sectionElementBits.length, sectionCount, "section bits");
            require(sectionPassMasks == null ? 0 : sectionPassMasks.length, 4L * sectionCount, "section masks");
            if (sectionStorages != null) require(sectionStorages.length, sectionCount, "section storages");
        }
        long storageWords = 0;
        for (int s = 0; s < sectionCount; ++s) {
            if (sectionStorages != null && sectionStorages[s] != null) storageWords += sectionStorages[s].length;
        }
        long candidateValues = 3L * candidateCount;
        long dimensionValues = candidateDims == null ? 0 : 2L * candidateCount;
        long entityValues = 6L * entityCount;
        long playerValues = 3L * playerCount;
        long offsetCount = sectionCount == 0 ? 0 : sectionCount + 1L;
        long maskWords = 4L * sectionCount;
        long scratchBytes = 16L * sectionCount;
        long bytes = Math.addExact(Math.multiplyExact(8L, candidateValues + dimensionValues + storageWords
                + offsetCount + maskWords + entityValues + playerValues + bitmapWords),
                scratchBytes + 4L * sectionCount + 4);
        try (Arena overflow = bytes > REUSABLE_BYTES ? Arena.ofConfined() : null) {
            MemorySegment buffer = overflow == null ? REUSABLE.get() : overflow.allocate(bytes, 8);
            SegmentAllocator allocator = SegmentAllocator.slicingAllocator(buffer);
            MemorySegment candidates = copy(allocator, candidateXyz, candidateValues);
            MemorySegment dimensions = copy(allocator, candidateDims, dimensionValues);
            MemorySegment words = allocate(allocator, storageWords);
            MemorySegment offsets = allocate(allocator, offsetCount);
            long offset = 0;
            for (int s = 0; s < sectionCount; ++s) {
                offsets.setAtIndex(JAVA_LONG, s, offset);
                long[] section = sectionStorages == null ? null : sectionStorages[s];
                if (section != null && section.length != 0) {
                    MemorySegment.copy(MemorySegment.ofArray(section), 0, words, offset * 8, section.length * 8L);
                    offset += section.length;
                }
            }
            if (sectionCount > 0) offsets.setAtIndex(JAVA_LONG, sectionCount, offset);
            MemorySegment masks = allocate(allocator, maskWords);
            if (maskWords != 0) MemorySegment.copy(MemorySegment.ofArray(sectionPassMasks), 0, masks, 0, maskWords * 8);
            MemorySegment entities = copy(allocator, entityAabbs, entityValues);
            MemorySegment players = copy(allocator, playerXyz, playerValues);
            MemorySegment bitmap = allocate(allocator, bitmapWords);
            MemorySegment scratch = scratchBytes == 0 ? MemorySegment.NULL : allocator.allocate(scratchBytes, 8);
            MemorySegment bits = sectionCount == 0 ? MemorySegment.NULL : allocator.allocate(JAVA_INT, sectionCount);
            if (sectionCount > 0) {
                MemorySegment.copy(MemorySegment.ofArray(sectionElementBits), 0, bits, 0, 4L * sectionCount);
            }
            MemorySegment accepted = allocator.allocate(JAVA_INT);
            int status = (int) FILTER.invokeExact(
                    candidates, candidateValues, candidateCount, dimensions, dimensionValues,
                    words, storageWords, offsets, offsetCount, bits, (long) sectionCount, masks, maskWords,
                    sectionCount, sectionBaseY, entities, entityValues, entityCount, players, playerValues, playerCount,
                    maxSpawnDistanceSq, bitmap, bitmapWords, scratch, scratchBytes, accepted);
            if (status == -1 || status == -2) {
                throw new IllegalArgumentException("lattice spawn filter: C ABI rejected arguments, status=" + status);
            }
            if (status != 0) throw new IllegalStateException("lattice spawn filter: unknown C ABI status " + status);
            int result = accepted.get(JAVA_INT, 0);
            if (result < 0 || result > candidateCount) {
                throw new IllegalStateException("lattice spawn filter: invalid accepted count " + result);
            }
            if (bitmapWords != 0) {
                MemorySegment.copy(bitmap, 0, MemorySegment.ofArray(acceptable), 0, bitmapWords * 8);
            }
            return result;
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice spawn filter: FFM call failed", error);
        }
    }

    private static void require(long actual, long needed, String name) {
        if (actual < needed) throw new IllegalArgumentException(name + " array too short");
    }

    private static MemorySegment allocate(SegmentAllocator allocator, long words) {
        return words == 0 ? MemorySegment.NULL : allocator.allocate(JAVA_LONG, words);
    }

    private static MemorySegment copy(SegmentAllocator allocator, double[] source, long values) {
        if (values == 0) return MemorySegment.NULL;
        MemorySegment destination = allocator.allocate(JAVA_DOUBLE, values);
        MemorySegment.copy(MemorySegment.ofArray(source), 0, destination, 0, values * 8);
        return destination;
    }
}
