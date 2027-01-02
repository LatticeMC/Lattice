package com.latticemc.lattice.nativelib;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class VisibilityFfm implements NativeEntityVisibility.ForeignScan {
    private static final String SYMBOL = "lattice_visibility_scan_v1";
    private static final FunctionDescriptor DESCRIPTOR = FunctionDescriptor.ofVoid(
            ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS);
    private static final long MAX_CRITICAL_COMPARISONS = 256;
    private final MethodHandle scan;
    private final MethodHandle criticalScan;

    VisibilityFfm() {
        this(EntityDowncalls::find);
    }

    VisibilityFfm(Resolver resolver) {
        this.scan = resolver.find(SYMBOL, DESCRIPTOR);
        this.criticalScan = findCritical(resolver, this.scan);
    }

    @Override
    public boolean isAvailable() {
        return this.scan != null;
    }

    @Override
    public boolean scan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                        double[] playerXyz, int playerCount, long[] visibility, int needed) {
        if (this.scan == null) return false;
        if (needed == 0) return true;

        try {
            if (this.criticalScan != null && (long) entityCount * playerCount <= MAX_CRITICAL_COMPARISONS) {
                this.criticalScan.invokeExact(MemorySegment.ofArray(entityXyz), MemorySegment.ofArray(entityRangeSq),
                        entityCount, MemorySegment.ofArray(playerXyz), playerCount, MemorySegment.ofArray(visibility));
            } else {
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment entities = copyDoubles(arena, entityXyz, 3L * entityCount);
                    MemorySegment ranges = copyDoubles(arena, entityRangeSq, entityCount);
                    MemorySegment players = copyDoubles(arena, playerXyz, 3L * playerCount);
                    MemorySegment output = arena.allocate(JAVA_LONG, needed);
                    this.scan.invokeExact(entities, ranges, entityCount, players, playerCount, output);
                    MemorySegment.copy(output, JAVA_LONG, 0, visibility, 0, needed);
                }
            }
            return true;
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new AssertionError(SYMBOL + " downcall failed", failure);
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

    private static MemorySegment copyDoubles(Arena arena, double[] values, long count) {
        return arena.allocateFrom(JAVA_DOUBLE, MemorySegment.ofArray(values), JAVA_DOUBLE, 0, count);
    }
}
