package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class NativeLineOfSightParityTestSuite {
    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void rejectsInvalidMaskBoundsAndBatchLengthsBeforeDispatch() {
        double[] empty = {};
        var mask = new NativeLineOfSight.SolidMask(new byte[1], 0, 0, 0, 1, 1, 1);
        var oversized = new NativeLineOfSight.SolidMask(new byte[1], 0, 0, 0, 1 << 21, 1 << 21, 1 << 21);
        var overflowedEnd = new NativeLineOfSight.SolidMask(new byte[1], Integer.MAX_VALUE, 0, 0, 1, 1, 1);
        var shortMask = new NativeLineOfSight.SolidMask(new byte[1], 0, 0, 0, 1, 1, 2);
        assertThrows(IllegalArgumentException.class, () -> NativeLineOfSight.hasLineOfSightBatch(
                empty, empty, empty, empty, empty, empty, oversized));
        assertThrows(IllegalArgumentException.class, () -> NativeLineOfSight.checkBatchJniInto(
                empty, empty, empty, empty, empty, empty, overflowedEnd, new boolean[0]));
        assertThrows(IllegalArgumentException.class, () -> NativeLineOfSight.hasLineOfSightBatch(
                empty, empty, empty, empty, empty, empty, shortMask));
        assertThrows(IllegalArgumentException.class, () -> NativeLineOfSight.hasLineOfSightBatch(
                empty, empty, empty, empty, empty, new double[1], mask));
        assertThrows(IllegalArgumentException.class, () -> NativeLineOfSight.checkBatchFfmInto(
                empty, empty, empty, empty, empty, empty, mask, new boolean[1]));
        assertArrayEquals(new boolean[0], NativeLineOfSight.hasLineOfSightBatch(
                empty, empty, empty, empty, empty, empty, mask));
    }

    @Test
    void publicDispatchPreservesVisibilityForEachRuntimeConfiguration() {
        NativeLineOfSight.isAvailable();
        var mask = new NativeLineOfSight.SolidMask(new byte[] {0, 1, 0, 0}, -1, 0, 0, 4, 1, 1);
        double[] from = {-0.5, 1.5};
        double[] to = {2.5, 2.5};
        double[] flat = {0.5, 0.5};
        assertArrayEquals(new boolean[] {false, true}, NativeLineOfSight.hasLineOfSightBatch(
                from, flat, flat, to, flat, flat, mask));
        assertFalse(NativeLineOfSight.hasLineOfSight(from[0], flat[0], flat[0], to[0], flat[0], flat[0], mask));
    }

    @Test
    void integerEdgeMasksStillSupportJavaVisibility() {
        NativeLineOfSight.isAvailable();
        int min = Integer.MIN_VALUE;
        var mask = new NativeLineOfSight.SolidMask(new byte[1], min, 0, 0, 1, 1, 1);
        double[] from = {min + 0.25, min + 0.25};
        double[] to = {min + 0.5, min - 0.5};
        double[] flat = {0.5, 0.5};
        assertTrue(NativeLineOfSight.hasLineOfSight(from[0], flat[0], flat[0], to[0], flat[0], flat[0], mask));
        assertArrayEquals(new boolean[] {true, false}, NativeLineOfSight.hasLineOfSightBatch(
                from, flat, flat, to, flat, flat, mask));

        var overflowedEnd = new NativeLineOfSight.SolidMask(new byte[1], Integer.MAX_VALUE, 0, 0, 1, 1, 1);
        assertTrue(NativeLineOfSight.hasLineOfSight(0.5, 0.5, 0.5, 0.5, 0.5, 0.5, overflowedEnd));
        double edgeFrom = Integer.MAX_VALUE + 0.25;
        double edgeTo = Integer.MAX_VALUE + 0.5;
        assertTrue(NativeLineOfSight.hasLineOfSight(edgeFrom, 0.5, 0.5, edgeTo, 0.5, 0.5, overflowedEnd));
        assertArrayEquals(new boolean[] {true}, NativeLineOfSight.hasLineOfSightBatch(
            new double[] {edgeFrom}, new double[] {0.5}, new double[] {0.5},
            new double[] {edgeTo}, new double[] {0.5}, new double[] {0.5}, overflowedEnd));
        overflowedEnd.data()[0] = 1;
        assertFalse(NativeLineOfSight.hasLineOfSight(edgeFrom, 0.5, 0.5, edgeTo, 0.5, 0.5, overflowedEnd));

        // Mth.floor would wrap a starting cell below MIN_VALUE to MAX_VALUE.
        overflowedEnd.data()[0] = 0;
        assertFalse(NativeLineOfSight.hasLineOfSight(
                min - 0.75, 0.5, 0.5, min - 0.25, 0.5, 0.5, overflowedEnd));
        assertArrayEquals(new boolean[] {false}, NativeLineOfSight.hasLineOfSightBatch(
                new double[] {min - 0.75}, new double[] {0.5}, new double[] {0.5},
                new double[] {min - 0.25}, new double[] {0.5}, new double[] {0.5}, overflowedEnd));
        var crossingMax = new NativeLineOfSight.SolidMask(new byte[3], Integer.MAX_VALUE - 1, 0, 0, 3, 1, 1);
        double left = Integer.MAX_VALUE - 0.5;
        double right = Integer.MAX_VALUE + 1.5;
        assertTrue(NativeLineOfSight.hasLineOfSight(left, 0.5, 0.5, right, 0.5, 0.5, crossingMax));
        assertTrue(NativeLineOfSight.hasLineOfSight(right, 0.5, 0.5, left, 0.5, 0.5, crossingMax));
        crossingMax.data()[1] = 1;
        assertArrayEquals(new boolean[] {false, false}, NativeLineOfSight.hasLineOfSightBatch(
                new double[] {left, right}, flat, flat, new double[] {right, left}, flat, flat, crossingMax));
    }

    @Test
    void productionMaskRejectsUntraversableRaysBeforeWorldAccess() throws Exception {
        Level level = mock(Level.class);
        assertTerminates(() -> {
            assertNull(productionMask(level, new double[] {0.0, 0.5, 0.5},
                    new double[] {1.0E-310, 10.5, 0.5}));
            for (int axis = 0; axis < 3; ++axis) {
                double[] from = {0.5, 0.5, 0.5};
                double[] to = {10.5, 10.5, 10.5};
                from[axis] = 0.0;
                to[axis] = 1.0E-310;
                assertNull(productionMask(level, from, to));
                from[axis] = (double)Integer.MIN_VALUE - 0.5;
                to[axis] = (double)Integer.MIN_VALUE + 10.5;
                assertNull(productionMask(level, from, to));
                from[axis] = (double)Integer.MAX_VALUE - 10.5;
                to[axis] = (double)Integer.MAX_VALUE + 0.5;
                assertNull(productionMask(level, from, to));
            }
        });
        verifyNoInteractions(level);
    }

    @Test
    void productionMaskFillsEveryTieCellAndAllowsInfiniteReciprocals() throws Exception {
        assertTerminates(() -> {
            Level level = airLevel();
            List<BlockPos> visited = new ArrayList<>();
            when(level.getBlockState(any(BlockPos.class))).thenAnswer(call -> {
                visited.add(((BlockPos)call.getArgument(0)).immutable());
                return Blocks.STONE.defaultBlockState();
            });
            var mask = productionMask(level, new double[] {0.5, 0.5, 0.5}, new double[] {2.5, 2.5, 2.5});
            assertNotNull(mask);
            assertEquals(List.of(new BlockPos(0, 0, 0), new BlockPos(0, 0, 1), new BlockPos(0, 1, 1),
                    new BlockPos(1, 1, 1), new BlockPos(1, 1, 2), new BlockPos(1, 2, 2),
                    new BlockPos(2, 2, 2)), visited);
            int solidCells = 0;
            int volume = mask.regionSizeX() * mask.regionSizeY() * mask.regionSizeZ();
            for (int i = 0; i < volume; ++i) {
                if (mask.data()[i] != 0) ++solidCells;
            }
            assertEquals(visited.size(), solidCells);
            for (int axis = 0; axis < 3; ++axis) {
                double[] from = {0.5, 0.5, 0.5};
                double[] to = {10.5, 10.5, 10.5};
                from[axis] = 1.0E-310;
                to[axis] = 0.0;
                assertNotNull(productionMask(airLevel(), from, to));
            }
        });
    }

    @Test
    void publicProductionSingleAndBatchKeepUnprovenEntriesNull() throws Exception {
        requireNative();
        Level level = airLevel();
        Villager mob = mock(Villager.class);
        assertEquals(LivingEntity.class,
                mob.getClass().getMethod("hasLineOfSight", Entity.class).getDeclaringClass());
        when(mob.level()).thenReturn(level);
        when(mob.getX()).thenReturn(0.0);
        when(mob.getEyeY()).thenReturn(0.5);
        when(mob.getZ()).thenReturn(0.5);
        Entity untraversable = target(level, 1.0E-310, 10.5, 0.5);
        Entity visible = target(level, 0.0, 10.5, 0.5);
        assertTerminates(() -> {
            assertNull(NativeLineOfSight.tryHasLineOfSight(mob, untraversable));
            assertArrayEquals(new Boolean[] {null},
                    NativeLineOfSight.tryHasLineOfSightBatch(mob, List.of(untraversable)));
            verifyNoInteractions(level);
            assertEquals(Boolean.TRUE, NativeLineOfSight.tryHasLineOfSight(mob, visible));
            assertArrayEquals(new Boolean[] {null, Boolean.TRUE, null},
                    NativeLineOfSight.tryHasLineOfSightBatch(mob, List.of(untraversable, visible, untraversable)));
        });
    }

    @Test
    void batchPreservesOrderAndUsesCurrentMaskOnEveryCall() {
        requireNative();
        // Negative origins, asymmetric strides, a nonzero signed blocker and unused trailing storage.
        var mask = new NativeLineOfSight.SolidMask(new byte[24 * 7 * 12 + 13], -9, -2, -4, 24, 7, 12);
        int blocker = (3 * 12 + 4) * 24 + 6;
        mask.data()[blocker] = -1;
        for (int count : new int[] {0, 1, 9, 129}) {
            Rays rays = Rays.mixed(count);
            boolean[] expected = new boolean[count];
            boolean[] jni = new boolean[count];
            boolean[] ffm = new boolean[count];
            Arrays.fill(jni, true);
            Arrays.fill(ffm, true);
            NativeLineOfSight.checkBatchJavaInto(rays.fromX, rays.fromY, rays.fromZ,
                    rays.toX, rays.toY, rays.toZ, mask, expected);
            NativeLineOfSight.checkBatchJniInto(rays.fromX, rays.fromY, rays.fromZ,
                    rays.toX, rays.toY, rays.toZ, mask, jni);
            assertArrayEquals(expected, jni);
            if (NativeLineOfSight.isFfmBatchAvailable()) {
                NativeLineOfSight.checkBatchFfmInto(rays.fromX, rays.fromY, rays.fromZ,
                        rays.toX, rays.toY, rays.toZ, mask, ffm);
                assertArrayEquals(expected, ffm);
            }
            assertArrayEquals(expected, NativeLineOfSight.hasLineOfSightBatch(
                    rays.fromX, rays.fromY, rays.fromZ, rays.toX, rays.toY, rays.toZ, mask));
            if (count == 9) {
                assertArrayEquals(new boolean[] {true, false, false, true, true, false, false, false, true}, jni);
                mask.data()[blocker] = 0;
                NativeLineOfSight.checkBatchJniInto(rays.fromX, rays.fromY, rays.fromZ,
                        rays.toX, rays.toY, rays.toZ, mask, jni);
                assertArrayEquals(new boolean[] {true, true, true, true, true, false, false, false, true}, jni);
                if (NativeLineOfSight.isFfmBatchAvailable()) {
                    NativeLineOfSight.checkBatchFfmInto(rays.fromX, rays.fromY, rays.fromZ,
                            rays.toX, rays.toY, rays.toZ, mask, ffm);
                    assertArrayEquals(jni, ffm);
                }
                assertArrayEquals(jni, NativeLineOfSight.hasLineOfSightBatch(
                        rays.fromX, rays.fromY, rays.fromZ, rays.toX, rays.toY, rays.toZ, mask));
                mask.data()[blocker] = -1;
            }
        }
    }

    @Test
    void singleMatchesJniAndJavaOnShortAndLongRegions() {
        requireNative();
        for (int size : new int[] {16, 512}) {
            var mask = new NativeLineOfSight.SolidMask(new byte[size], -3, 0, 0, size, 1, 1);
            double fromX = -2.5;
            double toX = size - 3.5;
            assertSingle(true, fromX, toX, mask);
            mask.data()[size / 2] = 1;
            assertSingle(false, fromX, toX, mask);
            assertSingle(false, toX, fromX, mask);
            assertSingle(true, toX + 1.0, toX + 1.0, mask);
        }
    }

    @Test
    void allBackendsKeepNormalTieOrderAndRejectTheMixedSubnormalRay() throws Exception {
        NativeLineOfSight.isAvailable();
        assertTerminates(() -> {
            var mask = new NativeLineOfSight.SolidMask(new byte[4 * 12 * 4], -1, 0, -1, 4, 12, 4);
            assertBackends(false, new double[] {0.0, 0.5, 0.5}, new double[] {1.0E-310, 10.5, 0.5}, mask);
            for (int flatAxis = -1; flatAxis < 3; ++flatAxis) {
                double[] from = {0.5, 0.5, 0.5};
                double[] to = {2.5, 2.5, 2.5};
                if (flatAxis >= 0) to[flatAxis] = 0.5;
                assertBackends(true, from, to, mask);
                // Ties choose Z before Y before X, so this first off-diagonal cell is visited.
                int y = flatAxis == 2 ? 1 : 0;
                int z = flatAxis == 2 ? 0 : 1;
                int blocker = (y * 4 + z + 1) * 4 + 1;
                mask.data()[blocker] = 1;
                assertBackends(false, from, to, mask);
                mask.data()[blocker] = 0;
            }
        });
    }

    @Test
    void javaRejectsUntraversableRaysWithoutChangingNormalAxisSteps() throws Exception {
        assertTerminates(() -> assertAxisStepCases(false));
    }

    @Test
    void allRuntimeBackendsRejectUntraversableRaysAt32And33Visits() throws Exception {
        NativeLineOfSight.isAvailable();
        assertTerminates(() -> assertAxisStepCases(true));
    }

    @Test
    void publicJavaFallbackTerminatesRegardlessOfNativeAvailability() throws Exception {
        // This valid Java mask is outside the native coordinate contract.
        var mask = new NativeLineOfSight.SolidMask(new byte[30], -1, Integer.MIN_VALUE, 0, 30, 1, 1);
        double y = Integer.MIN_VALUE + 0.5;
        assertTerminates(() -> {
            assertFalse(NativeLineOfSight.hasLineOfSight(0.0, y, 0.5, 1.0E-310, y, 0.5, mask));
            assertTrue(NativeLineOfSight.hasLineOfSight(-0.5, y, 0.5, 20.5, y, 0.5, mask));
            assertTrue(NativeLineOfSight.hasLineOfSight(20.5, y, 0.5, -0.5, y, 0.5, mask));
        });
    }

    private static void assertAxisStepCases(boolean publicDispatch) {
        for (int axis = 0; axis < 3; ++axis) {
            for (int length : new int[] {29, 30}) {
                int[] min = {0, 0, 0};
                int[] size = {1, 1, 1};
                min[axis] = -1;
                size[axis] = length;
                var mask = new NativeLineOfSight.SolidMask(new byte[length],
                        min[0], min[1], min[2], size[0], size[1], size[2]);
                assertEquals(length + 3L, NativeLineOfSight.maxMaskVisits(mask));
                assertEquals(length == 29,
                        NativeLineOfSight.maxMaskVisits(mask) <= NativeLineOfSight.FFM_SINGLE_MAX_VISITS);
                assertAxisRay(false, publicDispatch, axis, 0.0, 1.0E-310, 0.5, mask);
                assertAxisRay(false, publicDispatch, axis, -1.0E-310, 0.0, 0.5, mask);
                // Infinite reciprocals with nonzero plane distance remain traversable.
                assertAxisRay(true, publicDispatch, axis, 1.0E-310, 0.0, 0.5, mask);
                assertAxisRay(true, publicDispatch, axis, 0.0, -1.0E-310, 0.5, mask);
                assertAxisRay(true, publicDispatch, axis, 0.0, 1.0E-308, 0.5, mask);
                // Preserve adjustment underflow and the pre-existing zero-length shortcut.
                assertAxisRay(true, publicDispatch, axis, 0.0, Double.MIN_VALUE, 0.5, mask);
                assertAxisRay(true, publicDispatch, axis, -0.0, 0.0, 0.5, mask);
                assertAxisRay(true, publicDispatch, axis, -0.5, 20.5, 0.0, mask);
                assertAxisRay(true, publicDispatch, axis, 20.5, -0.5, 0.0, mask);
                assertAxisRay(false, publicDispatch, axis, Double.MAX_VALUE, 1.0, 0.5, mask);
                assertAxisRay(false, publicDispatch, axis, 1.0, Double.MAX_VALUE, 0.5, mask);
                assertAxisRay(false, publicDispatch, axis, -Double.MAX_VALUE, Double.MAX_VALUE, 0.5, mask);
                assertAxisRay(false, publicDispatch, axis, Double.NaN, 1.0, 0.5, mask);
                assertAxisRay(false, publicDispatch, axis, 1.0, Double.POSITIVE_INFINITY, 0.5, mask);
                mask.data()[11] = 1;
                assertAxisRay(false, publicDispatch, axis, -0.5, 20.5, 0.5, mask);
                assertAxisRay(false, publicDispatch, axis, 20.5, -0.5, 0.5, mask);
            }
        }
    }

    private static void assertAxisRay(boolean expected, boolean publicDispatch, int axis,
                                      double start, double end, double flat,
                                      NativeLineOfSight.SolidMask mask) {
        double[] from = {flat, flat, flat};
        double[] to = {flat, flat, flat};
        from[axis] = start;
        to[axis] = end;
        if (publicDispatch) {
            assertBackends(expected, from, to, mask);
        } else {
            assertEquals(expected, NativeLineOfSight.hasLineOfSightJava(
                    from[0], from[1], from[2], to[0], to[1], to[2], mask),
                    "axis=" + axis + ", start=" + start + ", end=" + end);
        }
    }

    private static void assertBackends(boolean expected, double[] from, double[] to,
                                        NativeLineOfSight.SolidMask mask) {
        assertEquals(expected, NativeLineOfSight.hasLineOfSightJava(
                from[0], from[1], from[2], to[0], to[1], to[2], mask), "Java single");
        assertEquals(expected, NativeLineOfSight.hasLineOfSight(
                from[0], from[1], from[2], to[0], to[1], to[2], mask), "public single");
        double[] fx = {from[0]}, fy = {from[1]}, fz = {from[2]};
        double[] tx = {to[0]}, ty = {to[1]}, tz = {to[2]};
        boolean[] results = {!expected};
        NativeLineOfSight.checkBatchJavaInto(fx, fy, fz, tx, ty, tz, mask, results);
        assertArrayEquals(new boolean[] {expected}, results, "Java batch");
        assertArrayEquals(new boolean[] {expected},
                NativeLineOfSight.hasLineOfSightBatch(fx, fy, fz, tx, ty, tz, mask), "public batch");
        if (LatticeNative.isLoaded()) {
            assertEquals(expected, NativeLineOfSight.hasLineOfSightJni(
                    from[0], from[1], from[2], to[0], to[1], to[2], mask), "JNI single");
            Arrays.fill(results, !expected);
            NativeLineOfSight.checkBatchJniInto(fx, fy, fz, tx, ty, tz, mask, results);
            assertArrayEquals(new boolean[] {expected}, results, "JNI batch");
        }
        if (NativeLineOfSight.isFfmSingleAvailable()) {
            assertEquals(expected, NativeLineOfSight.hasLineOfSightFfm(
                    from[0], from[1], from[2], to[0], to[1], to[2], mask), "FFM single");
        }
        if (NativeLineOfSight.isFfmBatchAvailable()) {
            Arrays.fill(results, !expected);
            NativeLineOfSight.checkBatchFfmInto(fx, fy, fz, tx, ty, tz, mask, results);
            assertArrayEquals(new boolean[] {expected}, results, "FFM batch");
        }
    }

    private static Level airLevel() {
        Level level = mock(Level.class);
        when(level.getMinY()).thenReturn(-64);
        when(level.getMaxY()).thenReturn(320);
        when(level.getBlockState(any(BlockPos.class))).thenReturn(Blocks.AIR.defaultBlockState());
        return level;
    }

    private static Entity target(Level level, double x, double y, double z) {
        Entity entity = mock(Entity.class);
        when(entity.level()).thenReturn(level);
        when(entity.getX()).thenReturn(x);
        when(entity.getEyeY()).thenReturn(y);
        when(entity.getZ()).thenReturn(z);
        return entity;
    }

    private static NativeLineOfSight.SolidMask productionMask(Level level, double[] from, double[] to) {
        try {
            Method factory = NativeLineOfSight.class.getDeclaredMethod("computeRaySolidMask", Level.class,
                    double.class, double.class, double.class, double.class, double.class, double.class);
            factory.setAccessible(true);
            return (NativeLineOfSight.SolidMask)factory.invoke(null, level,
                    from[0], from[1], from[2], to[0], to[1], to[2]);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static void assertTerminates(Runnable assertions) throws Exception {
        FutureTask<Void> task = new FutureTask<>(assertions, null);
        Thread worker = new Thread(task, "los-termination-regression");
        // A broken DDA ignores interruption; it must not keep the test JVM alive.
        worker.setDaemon(true);
        worker.start();
        try {
            task.get(2, TimeUnit.SECONDS);
        } finally {
            task.cancel(true);
        }
    }

    private static void requireNative() {
        boolean available = NativeLineOfSight.isAvailable();
        assumeTrue(available, () -> "native LOS library unavailable: " + LatticeNative.failureReason());
    }

    private static void assertSingle(boolean expected, double fromX, double toX, NativeLineOfSight.SolidMask mask) {
        assertEquals(expected, NativeLineOfSight.hasLineOfSightJava(fromX, 0.5, 0.5, toX, 0.5, 0.5, mask));
        assertEquals(expected, NativeLineOfSight.hasLineOfSightJni(fromX, 0.5, 0.5, toX, 0.5, 0.5, mask));
        if (NativeLineOfSight.isFfmSingleAvailable()) {
            assertEquals(expected, NativeLineOfSight.hasLineOfSightFfm(fromX, 0.5, 0.5, toX, 0.5, 0.5, mask));
        }
        assertEquals(expected, NativeLineOfSight.hasLineOfSight(fromX, 0.5, 0.5, toX, 0.5, 0.5, mask));
    }

    private record Rays(double[] fromX, double[] fromY, double[] fromZ, double[] toX, double[] toY, double[] toZ) {
        private static Rays mixed(int count) {
            double[][] coordinates = {
                {-8.5, 0.5, 0.5, 8.5, 0.5, 0.5},
                {-8.5, 1.5, 0.5, 8.5, 1.5, 0.5},
                {8.5, 1.5, 0.5, -8.5, 1.5, 0.5},
                {2.5, -1.5, -2.5, 2.5, 4.5, -2.5},
                {16.5, 4.5, 6.5, 16.5, 4.5, 6.5},
                {15.5, 0.5, 0.5, 0.5, 0.5, 0.5},
                {0.5, 0.5, 0.5, 15.5, 0.5, 0.5},
                {-9.0, 0.0, 0.0, -8.0, 0.0, 0.0},
                {-8.0, 0.0, -3.0, 1.0, 0.0, 6.0},
            };
            double[][] columns = new double[6][count];
            for (int ray = 0; ray < count; ++ray) {
                for (int axis = 0; axis < columns.length; ++axis) {
                    columns[axis][ray] = coordinates[ray % coordinates.length][axis];
                }
            }
            return new Rays(columns[0], columns[1], columns[2], columns[3], columns[4], columns[5]);
        }
    }
}
