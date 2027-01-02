package com.latticemc.lattice.nativelib;

import static com.latticemc.lattice.nativelib.NativeEntityQuery.AABB_STRIDE;
import static com.latticemc.lattice.nativelib.NativeEntityQuery.POSITION_STRIDE;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

final class QueryFfm implements NativeEntityQuery.ForeignQuery {
    private static final int INVALID_ARGUMENT = -2;
    private static final long REUSABLE_BYTES = 64 * 1024;
    // Calls are synchronous and never callback into Java, so the calling thread
    // can lend one buffer until the downcall and output copies have completed.
    private static final ThreadLocal<MemorySegment> REUSABLE = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(REUSABLE_BYTES, JAVA_DOUBLE.byteAlignment()));
    private static final MethodHandle QUERY = EntityDowncalls.find("lattice_entity_query_v1", FunctionDescriptor.of(JAVA_INT,
            JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
            JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
            ADDRESS, ADDRESS, JAVA_INT));

    @Override
    public boolean isAvailable() {
        return QUERY != null;
    }

    @Override
    public int query(double queryMinX, double queryMinY, double queryMinZ,
                     double queryMaxX, double queryMaxY, double queryMaxZ,
                     int[] entityIds, int[] entityTypeIds, double[] positions, double[] aabbs,
                     boolean[] alive, boolean[] spectator, int entityCount,
                     int[] allowedTypeIds, int predicateKind, int excludedEntityId,
                     boolean sortByDistance, int maxResults, double refX, double refY, double refZ,
                     int[] outputIds, double[] outputDistances) {
        final int outputCapacity = outputIds.length;
        if (entityCount == 0 || outputCapacity == 0) return 0;

        final boolean idsAlias = outputIds == entityIds;
        final boolean typesAlias = outputIds == entityTypeIds;
        final boolean allowedAlias = outputIds == allowedTypeIds;
        final boolean positionsAlias = outputDistances == positions;
        final boolean aabbsAlias = outputDistances == aabbs;
        final boolean flagsAlias = alive == spectator;

        final int limitedCapacity = maxResults == 0 ? outputCapacity : Math.min(outputCapacity, maxResults);
        final int maxMatches = Math.min(entityCount, limitedCapacity);
        // Keep aliased input/output layouts intact; otherwise size native results to the populated prefix.
        final int nativeCapacity = sortByDistance && (positionsAlias || aabbsAlias)
                ? outputCapacity : Math.min(entityCount, limitedCapacity);
        final int allowedCount = allowedTypeIds == null ? 0 : allowedTypeIds.length;
        final long positionValues = (long) entityCount * POSITION_STRIDE;
        final long aabbValues = (long) entityCount * AABB_STRIDE;
        final int sharedIdValues = Math.max(idsAlias || typesAlias ? entityCount : 0, allowedAlias ? allowedCount : 0);
        final long sharedDistanceValues = Math.max(positionsAlias ? positionValues : 0, aabbsAlias ? aabbValues : 0);
        final int resultIdValues = Math.max(nativeCapacity, sharedIdValues);
        final long resultDistanceValues = outputDistances == null ? 0
                : Math.max((long) nativeCapacity * (sortByDistance ? 2 : 1), sharedDistanceValues);

        // Lay out doubles, ints, then bytes in one aligned allocation with no padding between columns.
        final long doubleValues = resultDistanceValues + (positionsAlias ? 0 : positionValues) + (aabbsAlias ? 0 : aabbValues);
        final long intValues = (long) resultIdValues + (idsAlias ? 0 : entityCount) + (typesAlias ? 0 : entityCount)
                + (allowedAlias ? 0 : allowedCount);
        final long byteValues = (long) entityCount * (flagsAlias ? 1 : 2);
        final long bytes = doubleValues * Double.BYTES + intValues * Integer.BYTES + byteValues;
        try (Arena overflow = bytes > REUSABLE_BYTES ? Arena.ofConfined() : null) {
            final MemorySegment buffer = overflow == null ? REUSABLE.get()
                    : overflow.allocate(bytes, JAVA_DOUBLE.byteAlignment());
            final SegmentAllocator scratch = SegmentAllocator.slicingAllocator(buffer);
            final MemorySegment heapDistances = outputDistances == null ? MemorySegment.NULL : MemorySegment.ofArray(outputDistances);
            final MemorySegment nativeDistances = resultDistanceValues == 0 ? MemorySegment.NULL
                    : scratch.allocate(JAVA_DOUBLE, resultDistanceValues);
            if (sharedDistanceValues != 0) {
                MemorySegment.copy(heapDistances, 0, nativeDistances, 0, sharedDistanceValues * Double.BYTES);
            }
            final MemorySegment nativePositions = positionsAlias ? nativeDistances
                    : copyColumn(scratch, MemorySegment.ofArray(positions), JAVA_DOUBLE, positionValues);
            final MemorySegment nativeAabbs = aabbsAlias ? nativeDistances
                    : copyColumn(scratch, MemorySegment.ofArray(aabbs), JAVA_DOUBLE, aabbValues);

            final MemorySegment heapIds = MemorySegment.ofArray(outputIds);
            final MemorySegment nativeOutputIds = scratch.allocate(JAVA_INT, resultIdValues);
            if (sharedIdValues != 0) {
                MemorySegment.copy(heapIds, 0, nativeOutputIds, 0, (long) sharedIdValues * Integer.BYTES);
            }
            final MemorySegment nativeIds = idsAlias ? nativeOutputIds
                    : copyColumn(scratch, MemorySegment.ofArray(entityIds), JAVA_INT, entityCount);
            final MemorySegment nativeTypes = typesAlias ? nativeOutputIds
                    : copyColumn(scratch, MemorySegment.ofArray(entityTypeIds), JAVA_INT, entityCount);
            MemorySegment nativeAllowed = MemorySegment.NULL;
            if (allowedCount != 0) {
                nativeAllowed = allowedAlias ? nativeOutputIds
                        : copyColumn(scratch, MemorySegment.ofArray(allowedTypeIds), JAVA_INT, allowedCount);
            }

            final MemorySegment nativeAlive = copyFlags(scratch, alive, entityCount);
            final MemorySegment nativeSpectator = flagsAlias ? nativeAlive : copyFlags(scratch, spectator, entityCount);
            final int matches = (int) QUERY.invokeExact(
                    queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                    nativeIds, nativeTypes, nativePositions, nativeAabbs, nativeAlive, nativeSpectator, entityCount,
                    nativeAllowed, allowedCount, predicateKind, excludedEntityId, sortByDistance ? 1 : 0, maxResults,
                    refX, refY, refZ, nativeOutputIds, nativeDistances, nativeCapacity);
            if (matches == INVALID_ARGUMENT) {
                throw new IllegalArgumentException("lattice entity-query: C ABI rejected query arguments");
            }
            if (matches < 0 || matches > maxMatches) {
                throw new IllegalStateException("lattice entity-query: invalid C ABI result " + matches);
            }
            if (matches != 0) {
                MemorySegment.copy(nativeOutputIds, 0, heapIds, 0, (long) matches * Integer.BYTES);
                if (outputDistances != null) {
                    final long resultBytes = (long) matches * Double.BYTES;
                    MemorySegment.copy(nativeDistances, 0, heapDistances, 0, resultBytes);
                    if (sortByDistance) {
                        MemorySegment.copy(nativeDistances, (long) nativeCapacity * Double.BYTES,
                                heapDistances, (long) outputCapacity * Double.BYTES, resultBytes);
                    }
                }
            }
            return matches;
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice entity-query: FFM query failed", error);
        }
    }

    private static MemorySegment copyColumn(SegmentAllocator scratch, MemorySegment source, ValueLayout layout, long values) {
        final MemorySegment column = scratch.allocate(layout, values);
        MemorySegment.copy(source, 0, column, 0, column.byteSize());
        return column;
    }

    private static MemorySegment copyFlags(SegmentAllocator scratch, boolean[] source, int count) {
        final MemorySegment column = scratch.allocate(JAVA_BYTE, count);
        for (int i = 0; i < count; ++i) {
            column.setAtIndex(JAVA_BYTE, i, source[i] ? (byte) 1 : (byte) 0);
        }
        return column;
    }
}
