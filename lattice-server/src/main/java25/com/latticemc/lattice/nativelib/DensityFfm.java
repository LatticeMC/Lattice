package com.latticemc.lattice.nativelib;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.OverworldDensityColumn;
import static java.lang.foreign.ValueLayout.*;

final class DensityFfm implements NativeDensityFunction.Foreign {
    private static final MethodHandle GRID = EntityDowncalls.find("lattice_density_grid_v1",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT,
                    JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
                    JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
    private static final MethodHandle SLICE = EntityDowncalls.find("lattice_density_slice_v1",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT,
                    JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
                    JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));

    private static final MethodHandle COLUMN = EntityDowncalls.find("lattice_density_overworld_column_v1",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));
    private static final int COLUMN_VALUES = 4 * 48 * 128;
    private static final int INPUT_BYTES = OverworldDensityColumn.INPUT_VALUES * Double.BYTES;
    // One fixed-size staging area per participating worker. No graph or chunk is retained.
    private record ColumnScratch(MemorySegment input, MemorySegment output) {}
    private static final ThreadLocal<ColumnScratch> COLUMN_SCRATCH = ThreadLocal.withInitial(() -> {
        MemorySegment buffer = Arena.ofAuto().allocate(INPUT_BYTES + COLUMN_VALUES * Double.BYTES, Double.BYTES);
        return new ColumnScratch(buffer.asSlice(0, INPUT_BYTES), buffer.asSlice(INPUT_BYTES));
    });

    @Override
    public boolean column(DensityFunction root, NativeCacheAllInCellAccess cache) {
        if (COLUMN == null) return false;
        ColumnScratch scratch = COLUMN_SCRATCH.get();
        MemorySegment input = scratch.input();
        if (!OverworldDensityColumn.pack(root, input)) return false;
        MemorySegment output = scratch.output();
        try {
            check((int) COLUMN.invokeExact(input, OverworldDensityColumn.INPUT_VALUES, output, COLUMN_VALUES));
        } catch (Throwable error) {
            throw failure(error);
        }
        double[] column = cache.lattice$columnValues();
        if (column == null || column.length < COLUMN_VALUES) {
            double[] replacement = NativeDensityFunction.acquireDirectCellColumnBuffer(COLUMN_VALUES);
            cache.lattice$setColumnValues(replacement);
            NativeDensityFunction.releaseDirectCellColumnBuffer(column);
            column = replacement;
        }
        MemorySegment.copy(output, JAVA_DOUBLE, 0, column, 0, COLUMN_VALUES);
        return true;
    }

    private static final long RETAINED_BYTES = 64 * 1024;
    private static final ThreadLocal<MemorySegment> SCRATCH = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(RETAINED_BYTES, Double.BYTES));

    @Override
    public boolean grid(long handle, long cache, int roots, double x, double y, double z, double dx, double dy,
                        double dz, int cellX, int cellZ, int nx, int ny, int nz, double[] out) {
        if (GRID == null) return false;
        int count = nx * ny * nz * Math.max(1, roots);
        long bytes = (long) count * Double.BYTES;
        try (Arena large = bytes > RETAINED_BYTES ? Arena.ofConfined() : null) {
            MemorySegment buffer = large == null ? SCRATCH.get() : large.allocate(bytes, Double.BYTES);
            check((int) GRID.invokeExact(handle, cache, roots, x, y, z, dx, dy, dz,
                    cellX, cellZ, nx, ny, nz, buffer, count));
            MemorySegment.copy(buffer, JAVA_DOUBLE, 0, out, 0, count);
            return true;
        } catch (Throwable error) {
            throw failure(error);
        }
    }

    @Override
    public boolean slice(long handle, long cache, int roots, double x, double y, double z, double dy,
                         int cellX, int firstZ, int width, int rowsY, int rowsZ, double[][] out) {
        if (SLICE == null) return false;
        int stride = rowsY * rowsZ;
        int count = stride * roots;
        long bytes = (long) count * Double.BYTES;
        try (Arena large = bytes > RETAINED_BYTES ? Arena.ofConfined() : null) {
            MemorySegment buffer = large == null ? SCRATCH.get() : large.allocate(bytes, Double.BYTES);
            check((int) SLICE.invokeExact(handle, cache, roots, x, y, z, dy,
                    cellX, firstZ, width, rowsY, rowsZ, buffer, count));
            for (int i = 0; i < roots; i++) {
                MemorySegment.copy(buffer, JAVA_DOUBLE, (long) i * stride * Double.BYTES, out[i], 0, stride);
            }
            return true;
        } catch (Throwable error) {
            throw failure(error);
        }
    }

    private static void check(int status) {
        if (status != 0) throw new IllegalStateException("Density downcall failed: " + status);
    }

    private static RuntimeException failure(Throwable error) {
        if (error instanceof Error fatal) throw fatal;
        if (error instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException(error);
    }
}
