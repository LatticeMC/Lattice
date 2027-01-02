package com.latticemc.lattice.nativelib;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class LineOfSightFfm implements NativeLineOfSight.ForeignLos {
    private static final String SINGLE_SYMBOL = "lattice_los_check_single_v1";
    private static final FunctionDescriptor SINGLE_DESCRIPTOR = FunctionDescriptor.of(JAVA_BYTE,
            JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
    private static final String BATCH_SYMBOL = "lattice_los_check_batch_v1";
    private static final FunctionDescriptor BATCH_DESCRIPTOR = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, ADDRESS,
            JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS);
    private final MethodHandle single;
    private final MethodHandle criticalSingle;
    private final MethodHandle batch;

    LineOfSightFfm() {
        this(EntityDowncalls::find);
    }

    LineOfSightFfm(Resolver resolver) {
        this.single = resolver.find(SINGLE_SYMBOL, SINGLE_DESCRIPTOR);
        this.criticalSingle = findCritical(resolver, this.single);
        this.batch = resolver.find(BATCH_SYMBOL, BATCH_DESCRIPTOR);
    }

    @Override
    public boolean hasSingle() {
        return this.single != null;
    }

    @Override
    public boolean hasBatch() {
        return this.batch != null;
    }

    @Override
    public boolean checkSingle(double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                               NativeLineOfSight.SolidMask mask, int maskBytes) {
        final MemorySegment heapMask = MemorySegment.ofArray(mask.data());
        try {
            if (this.criticalSingle != null
                    && NativeLineOfSight.maxMaskVisits(mask) <= NativeLineOfSight.FFM_SINGLE_MAX_VISITS) {
                // The downcall borrows the Java array only until the ray returns.
                return callSingle(this.criticalSingle, fromX, fromY, fromZ, toX, toY, toZ, mask, heapMask);
            }
            try (Arena arena = Arena.ofConfined()) {
                final MemorySegment nativeMask = arena.allocate(maskBytes);
                MemorySegment.copy(heapMask, 0, nativeMask, 0, maskBytes);
                return callSingle(this.single, fromX, fromY, fromZ, toX, toY, toZ, mask, nativeMask);
            }
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice los: FFM single call failed", error);
        }
    }

    private static MethodHandle findCritical(Resolver resolver, MethodHandle normal) {
        if (normal == null) return null;
        try {
            return resolver.find(SINGLE_SYMBOL, SINGLE_DESCRIPTOR, Linker.Option.critical(true));
        } catch (UnsupportedOperationException unavailableCriticalCall) {
            return null;
        }
    }

    @FunctionalInterface
    interface Resolver {
        MethodHandle find(String symbol, FunctionDescriptor descriptor, Linker.Option... options);
    }

    private static boolean callSingle(MethodHandle target, double fromX, double fromY, double fromZ,
                                      double toX, double toY, double toZ,
                                      NativeLineOfSight.SolidMask mask, MemorySegment maskData) throws Throwable {
        final byte visible = (byte) target.invokeExact(fromX, fromY, fromZ, toX, toY, toZ, maskData,
                mask.regionMinX(), mask.regionMinY(), mask.regionMinZ(),
                mask.regionSizeX(), mask.regionSizeY(), mask.regionSizeZ());
        return visible != 0;
    }

    @Override
    public void checkBatch(double[] fromX, double[] fromY, double[] fromZ, double[] toX, double[] toY, double[] toZ,
                           NativeLineOfSight.SolidMask mask, int maskBytes, boolean[] results) {
        final int count = results.length;
        if (count == 0) {
            return;
        }

        final long columnBytes = (long) count * Double.BYTES;
        final long maskOffset = 6L * columnBytes;
        final long resultOffset = maskOffset + maskBytes;
        // All segments are confined to this call, including output consumed
        // into the caller's boolean array before the arena closes.
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment storage = arena.allocate(resultOffset + count, JAVA_DOUBLE.byteAlignment());
            final MemorySegment nativeMask = storage.asSlice(maskOffset, maskBytes);
            final MemorySegment nativeResults = storage.asSlice(resultOffset, count);
            MemorySegment.copy(MemorySegment.ofArray(fromX), 0, storage, 0, columnBytes);
            MemorySegment.copy(MemorySegment.ofArray(fromY), 0, storage, columnBytes, columnBytes);
            MemorySegment.copy(MemorySegment.ofArray(fromZ), 0, storage, 2L * columnBytes, columnBytes);
            MemorySegment.copy(MemorySegment.ofArray(toX), 0, storage, 3L * columnBytes, columnBytes);
            MemorySegment.copy(MemorySegment.ofArray(toY), 0, storage, 4L * columnBytes, columnBytes);
            MemorySegment.copy(MemorySegment.ofArray(toZ), 0, storage, 5L * columnBytes, columnBytes);
            MemorySegment.copy(MemorySegment.ofArray(mask.data()), 0, nativeMask, 0, maskBytes);

            this.batch.invokeExact(storage, count, nativeMask,
                    mask.regionMinX(), mask.regionMinY(), mask.regionMinZ(),
                    mask.regionSizeX(), mask.regionSizeY(), mask.regionSizeZ(), nativeResults);
            for (int i = 0; i < count; ++i) {
                results[i] = nativeResults.get(JAVA_BYTE, i) != 0;
            }
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("lattice los: FFM batch call failed", error);
        }
    }
}
