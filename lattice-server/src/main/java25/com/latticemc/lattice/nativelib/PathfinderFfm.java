package com.latticemc.lattice.nativelib;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class PathfinderFfm implements NativePathfinder.ForeignPathfinder {
    private static final MethodHandle ABI = EntityDowncalls.find("lattice_pathfinder_abi_v1",
            FunctionDescriptor.of(JAVA_INT));
    private static final MethodHandle CREATE = EntityDowncalls.find("lattice_pathfinder_create_world_v1",
            FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle RETIRE = EntityDowncalls.find("lattice_pathfinder_retire_world_v1",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
    private static final MethodHandle INVALIDATE = EntityDowncalls.find("lattice_pathfinder_invalidate_v1",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT));
    private static final MethodHandle COVERS = EntityDowncalls.find("lattice_pathfinder_covers_v1",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG,
                    JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
    private static final MethodHandle DIAGNOSTICS = EntityDowncalls.find("lattice_pathfinder_diagnostics_v1",
            FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle SEARCH = EntityDowncalls.find("lattice_pathfinder_search_v1",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG,
                    ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS,
                    ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    private static final int CONFIG_INTS = 29;
    private static final long FLOAT_OFFSET = CONFIG_INTS * 4L;
    private static final long RESULT_OFFSET = 136;
    private static final long DATA_OFFSET = 144;
    private static final long REUSABLE_BYTES = 64 * 1024;
    private static final boolean AVAILABLE = resolve();
    // Ordinary downcalls borrow native memory synchronously; no Java heap address
    // or arena escapes. Each invoking thread holds its segment until decode ends.
    private static final ThreadLocal<MemorySegment> REUSABLE = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(REUSABLE_BYTES, 8));

    private static boolean resolve() {
        if (ABI == null || CREATE == null || RETIRE == null || INVALIDATE == null
                || COVERS == null || DIAGNOSTICS == null || SEARCH == null) return false;
        try {
            return (int) ABI.invokeExact() == NativePathfinder.EXPECTED_NATIVE_ABI;
        } catch (Throwable failure) {
            throw failed(failure);
        }
    }

    @Override
    public boolean available() { return AVAILABLE; }

    @Override
    public long createWorld() {
        try {
            MemorySegment result = REUSABLE.get().asSlice(RESULT_OFFSET, 8);
            check((int) CREATE.invokeExact(result));
            return result.get(JAVA_LONG, 0);
        } catch (Throwable failure) { throw failed(failure); }
    }

    @Override
    public void retireWorld(long generation) {
        try { check((int) RETIRE.invokeExact(generation)); }
        catch (Throwable failure) { throw failed(failure); }
    }

    @Override
    public void invalidate(long generation, int x, int y, int z) {
        try { check((int) INVALIDATE.invokeExact(generation, x, y, z)); }
        catch (Throwable failure) { throw failed(failure); }
    }

    @Override
    public boolean covers(long generation, int x, int y, int z, int sx, int sy, int sz) {
        try {
            int result = (int) COVERS.invokeExact(generation, x, y, z, sx, sy, sz);
            if (result < 0) check(result);
            return result != 0;
        } catch (Throwable failure) { throw failed(failure); }
    }

    @Override
    public long[] diagnostics() {
        try {
            MemorySegment result = REUSABLE.get().asSlice(DATA_OFFSET, 7 * 8);
            check((int) DIAGNOSTICS.invokeExact(result));
            return result.toArray(JAVA_LONG);
        } catch (Throwable failure) { throw failed(failure); }
    }

    @Override
    public long search(int mode, long generation,
                       int[] cells, byte[] types, float[] floors, int descriptorCount,
                       int stateMinX, int stateMinY, int stateMinZ,
                       int stateSizeX, int stateSizeY, int stateSizeZ,
                       int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ,
                       int startX, int startY, int startZ,
                       int[] tx, int[] ty, int[] tz, int targetCount,
                       float maxRange, int maxNodes, int reachRange,
                       int width, int height, float maxStep, int maxFall, float[] malus,
                       float jumpHeight, float bbWidth, boolean passDoors, boolean openDoors,
                       int mobX, int mobY, int mobZ, boolean fences, boolean ignoreRails,
                       boolean canFloat, boolean amphibious, int levelMinY, boolean legacyOrder, int[] output) {
        // Public Java validation runs first. Repeat native-only validation before
        // allocating/copying, preserving flat's historically permissive entity size.
        if (mode < 0 || mode > 2 || tx == null || ty == null || tz == null || malus == null || output == null
                || targetCount <= 0 || tx.length < targetCount || ty.length < targetCount || tz.length < targetCount
                || malus.length == 0 || maxRange <= 0 || maxNodes <= 0
                || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || (mode != 0 && (width <= 0 || height <= 0))) {
            throw new IllegalArgumentException("lattice pathfinder: invalid dimensions/config");
        }
        endpoint(minX, sizeX); endpoint(minY, sizeY); endpoint(minZ, sizeZ);
        int volume = Math.multiplyExact(Math.multiplyExact(sizeX, sizeY), sizeZ);
        int outputInts = Math.addExact(3, Math.multiplyExact(maxNodes, 3));
        if (output.length < outputInts) throw new IllegalArgumentException("output path array too short");
        int typeCount = 0, floorCount = 0, cellCount = 0;
        if (mode == 0) {
            if (types == null || types.length < volume || (floors != null && floors.length < volume)) {
                throw new IllegalArgumentException("lattice pathfinder: path/floor array too short");
            }
            typeCount = volume;
            floorCount = floors == null ? 0 : volume;
        } else if (mode == 1) {
            endpoint(stateMinX, stateSizeX); endpoint(stateMinY, stateSizeY); endpoint(stateMinZ, stateSizeZ);
            cellCount = Math.multiplyExact(Math.multiplyExact(stateSizeX, stateSizeY), stateSizeZ);
            if (cells == null || types == null || floors == null || descriptorCount <= 0
                    || cells.length < cellCount || types.length < descriptorCount || floors.length < descriptorCount) {
                throw new IllegalArgumentException("lattice pathfinder: state snapshot array too short");
            }
            typeCount = floorCount = descriptorCount;
        } else {
            expanded(minX, sizeX, width); expanded(minY, sizeY, height); expanded(minZ, sizeZ, width);
        }
        long typeBytes = aligned(typeCount);
        long floorBytes = floorCount * 4L, cellBytes = cellCount * 4L;
        long targetBytes = targetCount * 4L, malusBytes = malus.length * 4L, outputBytes = outputInts * 4L;
        long bytes = DATA_OFFSET + typeBytes + floorBytes + cellBytes + targetBytes * 3 + malusBytes + outputBytes;
        try (Arena overflow = bytes > REUSABLE_BYTES ? Arena.ofConfined() : null) {
            MemorySegment buffer = overflow == null ? REUSABLE.get() : overflow.allocate(bytes, 8);
            MemorySegment config = buffer.asSlice(0, CONFIG_INTS * 4L);
            config.setAtIndex(JAVA_INT, 0, minX); config.setAtIndex(JAVA_INT, 1, minY);
            config.setAtIndex(JAVA_INT, 2, minZ); config.setAtIndex(JAVA_INT, 3, sizeX);
            config.setAtIndex(JAVA_INT, 4, sizeY); config.setAtIndex(JAVA_INT, 5, sizeZ);
            config.setAtIndex(JAVA_INT, 6, startX); config.setAtIndex(JAVA_INT, 7, startY);
            config.setAtIndex(JAVA_INT, 8, startZ); config.setAtIndex(JAVA_INT, 9, targetCount);
            config.setAtIndex(JAVA_INT, 10, maxNodes); config.setAtIndex(JAVA_INT, 11, reachRange);
            config.setAtIndex(JAVA_INT, 12, width); config.setAtIndex(JAVA_INT, 13, height);
            config.setAtIndex(JAVA_INT, 14, maxFall); config.setAtIndex(JAVA_INT, 15, malus.length);
            config.setAtIndex(JAVA_INT, 16, levelMinY);
            config.setAtIndex(JAVA_INT, 17, (fences ? 1 : 0) | (ignoreRails ? 2 : 0)
                    | (canFloat ? 4 : 0) | (amphibious ? 8 : 0) | (passDoors ? 16 : 0) | (openDoors ? 32 : 0));
            config.setAtIndex(JAVA_INT, 18, mobX); config.setAtIndex(JAVA_INT, 19, mobY);
            config.setAtIndex(JAVA_INT, 20, mobZ); config.setAtIndex(JAVA_INT, 21, stateMinX);
            config.setAtIndex(JAVA_INT, 22, stateMinY); config.setAtIndex(JAVA_INT, 23, stateMinZ);
            config.setAtIndex(JAVA_INT, 24, stateSizeX); config.setAtIndex(JAVA_INT, 25, stateSizeY);
            config.setAtIndex(JAVA_INT, 26, stateSizeZ); config.setAtIndex(JAVA_INT, 27, descriptorCount);
            config.setAtIndex(JAVA_INT, 28, legacyOrder ? 1 : 0);
            MemorySegment floats = buffer.asSlice(FLOAT_OFFSET, 16);
            floats.setAtIndex(JAVA_FLOAT, 0, maxRange); floats.setAtIndex(JAVA_FLOAT, 1, maxStep);
            floats.setAtIndex(JAVA_FLOAT, 2, jumpHeight); floats.setAtIndex(JAVA_FLOAT, 3, bbWidth);
            long cursor = DATA_OFFSET;
            MemorySegment typeData = typeCount == 0 ? MemorySegment.NULL : buffer.asSlice(cursor, typeCount);
            if (typeCount != 0) MemorySegment.copy(MemorySegment.ofArray(types), 0, typeData, 0, typeCount);
            cursor += typeBytes;
            MemorySegment floorData = floorCount == 0 ? MemorySegment.NULL : buffer.asSlice(cursor, floorBytes);
            if (floorCount != 0) MemorySegment.copy(MemorySegment.ofArray(floors), 0, floorData, 0, floorBytes);
            cursor += floorBytes;
            MemorySegment cellData = cellCount == 0 ? MemorySegment.NULL : buffer.asSlice(cursor, cellBytes);
            if (cellCount != 0) MemorySegment.copy(MemorySegment.ofArray(cells), 0, cellData, 0, cellBytes);
            cursor += cellBytes;
            MemorySegment targetX = buffer.asSlice(cursor, targetBytes); cursor += targetBytes;
            MemorySegment targetY = buffer.asSlice(cursor, targetBytes); cursor += targetBytes;
            MemorySegment targetZ = buffer.asSlice(cursor, targetBytes); cursor += targetBytes;
            MemorySegment.copy(MemorySegment.ofArray(tx), 0, targetX, 0, targetBytes);
            MemorySegment.copy(MemorySegment.ofArray(ty), 0, targetY, 0, targetBytes);
            MemorySegment.copy(MemorySegment.ofArray(tz), 0, targetZ, 0, targetBytes);
            MemorySegment malusData = buffer.asSlice(cursor, malusBytes); cursor += malusBytes;
            MemorySegment.copy(MemorySegment.ofArray(malus), 0, malusData, 0, malusBytes);
            MemorySegment out = buffer.asSlice(cursor, outputBytes);
            out.set(JAVA_INT, 0, output[0]);
            MemorySegment result = buffer.asSlice(RESULT_OFFSET, 8);
            check((int) SEARCH.invokeExact(mode, generation, config, floats, typeData, floorData, cellData,
                    targetX, targetY, targetZ, malusData, out, result));
            long header = result.get(JAVA_LONG, 0);
            if (mode == 2) output[0] = out.get(JAVA_INT, 0);
            int length = (int) header;
            if (length < 0 || length > maxNodes) throw new IllegalStateException("invalid pathfinder result length");
            if (length != 0) MemorySegment.copy(out, 12, MemorySegment.ofArray(output), 12, length * 12L);
            return header;
        } catch (Throwable failure) { throw failed(failure); }
    }

    private static long aligned(long bytes) { return (bytes + 3) & ~3L; }

    private static void endpoint(int min, int size) {
        long end = (long) min + size - 1;
        if (size <= 0 || end < Integer.MIN_VALUE || end > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("lattice pathfinder: region endpoint overflow");
        }
    }

    private static void expanded(int min, int size, int entitySize) {
        if ((long) min - 1 < Integer.MIN_VALUE || (long) min + size + entitySize - 1 > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("lattice pathfinder: region endpoint overflow");
        }
    }

    private static void check(int status) {
        if (status == 0) return;
        if (status == -3) throw new OutOfMemoryError("lattice pathfinder: native allocation failed");
        if (status == -4) throw new IllegalArgumentException("lattice pathfinder: world generation exhausted");
        throw new IllegalArgumentException("lattice pathfinder: C ABI rejected arguments: " + status);
    }

    private static RuntimeException failed(Throwable failure) {
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException("pathfinder downcall failed", failure);
    }
}
