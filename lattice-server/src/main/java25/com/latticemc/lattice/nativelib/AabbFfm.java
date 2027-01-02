package com.latticemc.lattice.nativelib;

import static com.latticemc.lattice.nativelib.NativeAabbQuery.AABB_STRIDE;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class AabbFfm implements NativeAabbQuery.ForeignScan {
    private static final int MAX_CRITICAL_ENTITIES = 256;
    private static final String SYMBOL = "lattice_aabb_scan_v1";
    private static final FunctionDescriptor DESCRIPTOR = FunctionDescriptor.ofVoid(
            ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT);
    private final MethodHandle scan;
    private final MethodHandle criticalScan;
    private static final long REUSABLE_BYTES = 64 * 1024;
    // Calls are synchronous and never callback into Java, so each calling
    // thread can lend one buffer until the ordinary downcall returns.
    private static final ThreadLocal<MemorySegment> REUSABLE = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(REUSABLE_BYTES, JAVA_DOUBLE.byteAlignment()));

    AabbFfm() {
        this(EntityDowncalls::find);
    }

    AabbFfm(Resolver resolver) {
        this.scan = resolver.find(SYMBOL, DESCRIPTOR);
        this.criticalScan = findCritical(resolver, this.scan);
    }

    @Override
    public boolean isAvailable() {
        return this.scan != null;
    }

    @Override
    public boolean tryScan(double[] queryAabbs, int queryCount,
                           double[] entityAabbs, int entityCount, int entityStride,
                           long[] visibility, boolean entitiesSoa, int visibilityLongs) {
        if (this.scan == null) return false;
        if (visibilityLongs == 0) return true;

        int layout = entitiesSoa ? 1 : 0;
        try {
            if (this.criticalScan != null && queryCount == 1 && entityCount <= MAX_CRITICAL_ENTITIES) {
                this.criticalScan.invokeExact(MemorySegment.ofArray(queryAabbs), queryCount,
                        MemorySegment.ofArray(entityAabbs), entityCount, entityStride,
                        MemorySegment.ofArray(visibility), layout);
            } else {
                scanOrdinary(queryAabbs, queryCount, entityAabbs, entityCount, entityStride,
                        visibility, layout, visibilityLongs);
            }
            return true;
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice aabb: FFM scan failed", error);
        }
    }

    private static MethodHandle findCritical(Resolver resolver, MethodHandle normal) {
        if (normal == null) return null;
        try {
            return resolver.find(SYMBOL, DESCRIPTOR, Linker.Option.critical(true));
        } catch (UnsupportedOperationException unavailableCriticalCall) {
            return null;
        }
    }

    @FunctionalInterface
    interface Resolver {
        MethodHandle find(String symbol, FunctionDescriptor descriptor, Linker.Option... options);
    }

    private void scanOrdinary(double[] queryAabbs, int queryCount,
                              double[] entityAabbs, int entityCount, int entityStride,
                              long[] visibility, int layout, int visibilityLongs) throws Throwable {
        long queryBytes = (long) queryCount * AABB_STRIDE * Double.BYTES;
        long entityBytes = (long) entityCount * AABB_STRIDE * Double.BYTES;
        long resultBytes = (long) visibilityLongs * Long.BYTES;
        long bytes = queryBytes + entityBytes + resultBytes;
        try (Arena overflow = bytes > REUSABLE_BYTES ? Arena.ofConfined() : null) {
            MemorySegment buffer = overflow == null ? REUSABLE.get()
                    : overflow.allocate(bytes, JAVA_DOUBLE.byteAlignment());
            MemorySegment queries = buffer.asSlice(0, queryBytes);
            MemorySegment entities = buffer.asSlice(queryBytes, entityBytes);
            MemorySegment result = buffer.asSlice(queryBytes + entityBytes, resultBytes);
            MemorySegment.copy(MemorySegment.ofArray(queryAabbs), 0, queries, 0, queries.byteSize());
            MemorySegment entitySource = MemorySegment.ofArray(entityAabbs);
            if (layout != 0 && entityStride != entityCount) {
                long sourcePlaneBytes = (long) entityStride * Double.BYTES;
                long livePlaneBytes = (long) entityCount * Double.BYTES;
                for (int plane = 0; plane < AABB_STRIDE; ++plane) {
                    MemorySegment.copy(entitySource, plane * sourcePlaneBytes,
                            entities, plane * livePlaneBytes, livePlaneBytes);
                }
            } else {
                MemorySegment.copy(entitySource, 0, entities, 0, entities.byteSize());
            }
            this.scan.invokeExact(queries, queryCount, entities, entityCount, entityCount, result, layout);
            MemorySegment.copy(result, 0, MemorySegment.ofArray(visibility), 0, result.byteSize());
        }
    }
}
