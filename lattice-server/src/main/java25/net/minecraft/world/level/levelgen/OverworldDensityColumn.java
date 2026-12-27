package net.minecraft.world.level.levelgen;

import java.lang.foreign.MemorySegment;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static net.minecraft.world.level.levelgen.DensityFunctions.TwoArgumentSimpleFunction.Type.*;

/** Matches the wrapped postProcess/noodle expression before borrowing its five pairs of planes. */
public final class OverworldDensityColumn {
    private static final int PLANE = 5 * 49;
    private static final int PLANES = 5 * 2 * PLANE;
    public static final int INPUT_VALUES = PLANES + 2;

    private OverworldDensityColumn() {}

    public static boolean pack(DensityFunction root, MemorySegment target) {
        if (!(root instanceof DensityFunctions.Ap2 min) || min.type() != MIN
                || !(min.argument1() instanceof DensityFunctions.Mapped squeeze)
                || squeeze.type() != DensityFunctions.Mapped.Type.SQUEEZE
                || !(squeeze.input() instanceof DensityFunctions.MulOrAdd scale)
                || scale.type() != MUL || scale.argument() != 0.64
                || !(scale.input() instanceof NoiseChunk.NoiseInterpolator terrain)
                || !(min.argument2() instanceof DensityFunctions.RangeChoice noodle)
                || noodle.minInclusive() != -1_000_000.0 || noodle.maxExclusive() != 0.0
                || !(noodle.input() instanceof NoiseChunk.NoiseInterpolator toggle)
                || !(noodle.whenInRange() instanceof DensityFunctions.Constant inside) || inside.value() != 64.0
                || !(noodle.whenOutOfRange() instanceof DensityFunctions.Ap2 sum) || sum.type() != ADD
                || !(sum.argument1() instanceof NoiseChunk.NoiseInterpolator thickness)
                || !(sum.argument2() instanceof DensityFunctions.MulOrAdd ridgeScale)
                || ridgeScale.type() != MUL || ridgeScale.argument() != 1.5
                || !(ridgeScale.input() instanceof DensityFunctions.Ap2 max) || max.type() != MAX
                || !(max.argument1() instanceof DensityFunctions.Mapped absA) || absA.type() != DensityFunctions.Mapped.Type.ABS
                || !(max.argument2() instanceof DensityFunctions.Mapped absB) || absB.type() != DensityFunctions.Mapped.Type.ABS
                || !(absA.input() instanceof NoiseChunk.NoiseInterpolator ridgeA)
                || !(absB.input() instanceof NoiseChunk.NoiseInterpolator ridgeB)) return false;
        copy(terrain, target, 0);
        copy(toggle, target, 1);
        copy(thickness, target, 2);
        copy(ridgeA, target, 3);
        copy(ridgeB, target, 4);
        // Preserve Ap2's short circuits even if a custom noise has unusual declared bounds.
        target.setAtIndex(JAVA_DOUBLE, PLANES, noodle.minValue());
        target.setAtIndex(JAVA_DOUBLE, PLANES + 1, absB.maxValue());
        return true;
    }

    private static void copy(NoiseChunk.NoiseInterpolator source, MemorySegment target, int slot) {
        long offset = (long) slot * 2 * PLANE * Double.BYTES;
        MemorySegment.copy(source.lattice$flatSlice0(), 0, target, JAVA_DOUBLE, offset, PLANE);
        MemorySegment.copy(source.lattice$flatSlice1(), 0, target, JAVA_DOUBLE, offset + PLANE * Double.BYTES, PLANE);
    }
}
