package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.invocation.InvocationOnMock;

class CollisionMovementParityTestSuite {
    private static final AABB BOX = new AABB(0, 0, 0, 1, 1, 1);
    private static final double EPSILON = NativeCollisionSweep.COLLISION_EPSILON;

    @Test
    void movementMatchesPerShapeReferenceAndFlattensOnceOnSuccessfulNativeRoute() {
        List<Vec3> movements = List.of(
                new Vec3(0.75, 0.5, 0.25), new Vec3(0.25, 0.5, 0.75),
                new Vec3(-0.75, -0.5, -0.25), new Vec3(-0.25, -0.5, -0.75),
                new Vec3(0, 0, 0), new Vec3(-0.0, -0.0, -0.0),
                new Vec3(EPSILON, EPSILON / 2, -EPSILON),
                new Vec3(Math.nextDown(EPSILON), 0, 0),
                new Vec3(EPSILON, 0, 0), new Vec3(0, -EPSILON, 0),
                new Vec3(Double.NaN, 0, 0),
                new Vec3(0.25, 0.5, Double.POSITIVE_INFINITY));
        List<List<VoxelShape>> shapeSets = List.of(List.of(), mixedVoxels());
        try (var sweep = mockSweep(true)) {
            for (int count : new int[] {0, 1, 7, 8, 32}) {
                List<AABB> boxes = obstacles(count);
                for (List<VoxelShape> voxels : shapeSets) {
                    for (Vec3 movement : movements) {
                        Vec3 expected = referenceMovement(movement, BOX, boxes, voxels);
                        sweep.clearInvocations();
                        Vec3 actual = voxels.isEmpty()
                                ? CollisionUtil.performAABBCollisions(movement, BOX, boxes)
                                : CollisionUtil.performCollisions(movement, BOX, voxels, boxes);
                        assertVectorBits(expected, actual);
                        int encodings = count >= 8 && hasEligibleAxis(movement) ? 1 : 0;
                        sweep.verify(() -> NativeCollisionSweep.flattenAabbs(same(boxes)), times(encodings));
                    }
                }
            }
        }
    }

    @Test
    void zeroMovementDoesNotReadCollisionListsOrLoadNative() {
        List<AABB> unreadable = new AbstractList<>() {
            @Override
            public AABB get(int index) {
                throw new AssertionError("zero movement must not read obstacles");
            }

            @Override
            public int size() {
                throw new AssertionError("zero movement must not inspect obstacle count");
            }
        };
        Vec3 movement = new Vec3(-0.0, 0.0, -0.0);
        try (var sweep = mockSweep(true)) {
            sweep.clearInvocations();
            assertVectorBits(movement, CollisionUtil.performAABBCollisions(movement, BOX, unreadable));
            assertVectorBits(movement, CollisionUtil.performAABBCollisions(movement, BOX, null));
            assertVectorBits(movement, CollisionUtil.performCollisions(movement, BOX, List.of(), unreadable));
            assertVectorBits(movement, CollisionUtil.performCollisions(movement, BOX, mixedVoxels(), unreadable));
            sweep.verifyNoInteractions();
        }
    }

    @Test
    void unavailableNativeAndSubThresholdMovementNeverEncodeObstacles() {
        try (var sweep = mockSweep(false)) {
            for (List<VoxelShape> voxels : List.of(List.<VoxelShape>of(), mixedVoxels())) {
                List<AABB> boxes = obstacles(8);
                Vec3 movement = new Vec3(0.25, 0.5, 0.75);
                assertVectorBits(referenceMovement(movement, BOX, boxes, voxels),
                        CollisionUtil.performCollisions(movement, BOX, voxels, boxes));
            }
            sweep.verify(() -> NativeCollisionSweep.flattenAabbs(anyList()), never());
            sweep.verify(() -> NativeCollisionSweep.calcMaxOffset(
                    anyInt(), any(double[].class), anyDouble(), any(double[].class), anyInt()), never());
        }
        try (var sweep = mockSweep(true)) {
            List<AABB> boxes = obstacles(8);
            for (Vec3 movement : List.of(new Vec3(0, 0, 0),
                    new Vec3(Math.nextDown(EPSILON), -EPSILON / 2, -0.0),
                    new Vec3(Double.NaN, 0, 0))) {
                assertVectorBits(referenceMovement(movement, BOX, boxes, List.of()),
                        CollisionUtil.performCollisions(movement, BOX, List.of(), boxes));
            }
            sweep.verify(() -> NativeCollisionSweep.flattenAabbs(anyList()), never());
        }
    }

    @Test
    void eachAxisUsesUpdatedBoundsAndOnlyItsMovementSharesObstacleArray() {
        List<AABB> boxes = farObstacles(8);
        List<double[]> encodings = new ArrayList<>();
        for (Vec3 movement : List.of(new Vec3(0.75, 0.5, 0.25), new Vec3(0.25, 0.5, 0.75))) {
            List<Integer> axes = new ArrayList<>();
            List<double[]> movingInputs = new ArrayList<>();
            List<double[]> obstacleInputs = new ArrayList<>();
            try (var sweep = mockSweep(true)) {
                sweep.when(() -> NativeCollisionSweep.calcMaxOffset(
                        anyInt(), any(double[].class), anyDouble(), any(double[].class), anyInt()))
                        .thenAnswer(call -> {
                            axes.add(call.getArgument(0));
                            movingInputs.add(call.<double[]>getArgument(1).clone());
                            obstacleInputs.add(call.getArgument(3));
                            return javaOffset(call);
                        });
                assertVectorBits(movement, CollisionUtil.performCollisions(movement, BOX, List.of(), boxes));
                boolean yzx = Math.abs(movement.x) < Math.abs(movement.z);
                assertEquals(yzx ? List.of(1, 2, 0) : List.of(1, 0, 2), axes);
                assertArrayEquals(encode(BOX), movingInputs.get(0));
                AABB afterY = CollisionUtil.offsetY(BOX, movement.y);
                assertArrayEquals(encode(afterY), movingInputs.get(1));
                AABB afterHorizontal = yzx ? CollisionUtil.offsetZ(afterY, movement.z)
                        : CollisionUtil.offsetX(afterY, movement.x);
                assertArrayEquals(encode(afterHorizontal), movingInputs.get(2));
                assertSame(obstacleInputs.get(0), obstacleInputs.get(1));
                assertSame(obstacleInputs.get(0), obstacleInputs.get(2));
                encodings.add(obstacleInputs.get(0));
                sweep.verify(() -> NativeCollisionSweep.flattenAabbs(same(boxes)), times(1));
            }
        }
        assertNotSame(encodings.get(0), encodings.get(1));
    }

    @Test
    void publicSingleAxisEntrypointsKeepTheirIndependentEncoding() {
        List<AABB> boxes = obstacles(8);
        try (var sweep = mockSweep(true)) {
            assertBits(referenceAxis(0, BOX, 0.75, boxes, List.of()),
                    CollisionUtil.performAABBCollisionsX(BOX, 0.75, boxes));
            assertBits(referenceAxis(1, BOX, 0.5, boxes, List.of()),
                    CollisionUtil.performAABBCollisionsY(BOX, 0.5, boxes));
            assertBits(referenceAxis(2, BOX, 0.25, boxes, List.of()),
                    CollisionUtil.performAABBCollisionsZ(BOX, 0.25, boxes));
            sweep.verify(() -> NativeCollisionSweep.flattenAabbs(same(boxes)), times(3));
        }
    }

    @Test
    void failedFlattenRetriesAtNextAxisThenSharesTheSuccessfulEncoding() {
        List<AABB> boxes = obstacles(8);
        Vec3 movement = new Vec3(0.75, 0.5, 0.25);
        AtomicInteger attempts = new AtomicInteger();
        try (var logs = mockStatic(LatticeNative.class); var sweep = mockSweep(true)) {
            sweep.when(() -> NativeCollisionSweep.flattenAabbs(anyList())).thenAnswer(call -> {
                if (attempts.getAndIncrement() == 0) throw new IllegalStateException("encoding failure");
                return call.callRealMethod();
            });
            assertVectorBits(referenceMovement(movement, BOX, boxes, mixedVoxels()),
                    CollisionUtil.performCollisions(movement, BOX, mixedVoxels(), boxes));
            sweep.verify(() -> NativeCollisionSweep.flattenAabbs(same(boxes)), times(2));
            logs.verify(() -> LatticeNative.logFallbackOnce("collision_sweep_y", "encoding failure"));
            logs.verifyNoMoreInteractions();
        }
    }

    @Test
    void nativeExceptionFallsBackForOnlyThatAxisAndRetainsSuccessfulEncoding() {
        List<AABB> boxes = obstacles(8);
        Vec3 movement = new Vec3(0.25, 0.5, 0.75);
        for (int failedAxis = 0; failedAxis < 3; ++failedAxis) {
            int axisToFail = failedAxis;
            try (var logs = mockStatic(LatticeNative.class); var sweep = mockSweep(true)) {
                sweep.when(() -> NativeCollisionSweep.calcMaxOffset(
                        anyInt(), any(double[].class), anyDouble(), any(double[].class), anyInt()))
                        .thenAnswer(call -> {
                            if (call.<Integer>getArgument(0) == axisToFail) {
                                throw new IllegalStateException("axis failure");
                            }
                            return javaOffset(call);
                        });
                assertVectorBits(referenceMovement(movement, BOX, boxes, mixedVoxels()),
                        CollisionUtil.performCollisions(movement, BOX, mixedVoxels(), boxes));
                sweep.verify(() -> NativeCollisionSweep.flattenAabbs(same(boxes)), times(1));
                String module = "collision_sweep_" + "xyz".charAt(axisToFail);
                logs.verify(() -> LatticeNative.logFallbackOnce(module, "axis failure"));
                logs.verifyNoMoreInteractions();
            }
        }
    }

    @Test
    void jniErrorsPropagateWithoutEnteringExceptionFallback() {
        List<AABB> boxes = obstacles(8);
        for (Error failure : new Error[] {new UnsatisfiedLinkError("missing JNI"), new AssertionError("verify failure")}) {
            try (var logs = mockStatic(LatticeNative.class); var sweep = mockSweep(true)) {
                sweep.when(() -> NativeCollisionSweep.calcMaxOffset(
                        anyInt(), any(double[].class), anyDouble(), any(double[].class), anyInt()))
                        .thenThrow(failure);
                Error actual = assertThrows(Error.class,
                        () -> CollisionUtil.performCollisions(new Vec3(0.25, 0.5, 0.75), BOX, mixedVoxels(), boxes));
                assertSame(failure, actual);
                logs.verifyNoInteractions();
                sweep.verify(() -> NativeCollisionSweep.flattenAabbs(same(boxes)), times(1));
            }
        }
    }

    @Test
    void javaFallbackStillVisitsEveryBoxAndVoxelAfterMovementReachesZero() {
        List<AABB> boxes = new ArrayList<>();
        boxes.add(new AABB(-2, 1, -2, 2, 2, 2));
        boxes.add(new AABB(1, -2, -2, 2, 2, 2));
        boxes.add(new AABB(-2, -2, 1, 2, 2, 2));
        boxes.addAll(farObstacles(5));
        CountingList<AABB> countedBoxes = new CountingList<>(boxes);
        CountingList<VoxelShape> countedVoxels = new CountingList<>(mixedVoxels());
        try (var sweep = mockSweep(false)) {
            Vec3 actual = CollisionUtil.performCollisions(new Vec3(1, 1, 1), BOX, countedVoxels, countedBoxes);
            assertVectorBits(new Vec3(0, 0, 0), actual);
            assertEquals(boxes.size() * 3, countedBoxes.reads);
            assertEquals(countedVoxels.size() * 3, countedVoxels.reads);
            sweep.verify(() -> NativeCollisionSweep.flattenAabbs(anyList()), never());
        }
    }

    private static MockedStatic<NativeCollisionSweep> mockSweep(boolean available) {
        MockedStatic<NativeCollisionSweep> sweep = mockStatic(NativeCollisionSweep.class);
        sweep.when(NativeCollisionSweep::isAvailable).thenReturn(available);
        sweep.when(() -> NativeCollisionSweep.flattenAabbs(anyList())).thenCallRealMethod();
        sweep.when(() -> NativeCollisionSweep.calcMaxOffset(
                anyInt(), any(double[].class), anyDouble(), any(double[].class), anyInt()))
                .thenAnswer(CollisionMovementParityTestSuite::javaOffset);
        return sweep;
    }

    private static double javaOffset(InvocationOnMock call) {
        final int axis = call.getArgument(0);
        final double[] moving = call.getArgument(1);
        double value = call.getArgument(2);
        final double[] obstacles = call.getArgument(3);
        final int count = call.getArgument(4);
        final AABB current = new AABB(moving[0], moving[1], moving[2], moving[3], moving[4], moving[5]);
        for (int i = 0; i < count; ++i) {
            final int base = i * NativeCollisionSweep.AABB_STRIDE;
            final AABB target = new AABB(obstacles[base], obstacles[base + 1], obstacles[base + 2],
                    obstacles[base + 3], obstacles[base + 4], obstacles[base + 5]);
            value = switch (axis) {
                case 0 -> CollisionUtil.collideX(target, current, value);
                case 1 -> CollisionUtil.collideY(target, current, value);
                default -> CollisionUtil.collideZ(target, current, value);
            };
        }
        return value;
    }

    private static Vec3 referenceMovement(Vec3 movement, AABB current, List<AABB> boxes, List<VoxelShape> voxels) {
        double[] result = {movement.x, movement.y, movement.z};
        int[] order = Math.abs(movement.x) < Math.abs(movement.z) ? new int[] {1, 2, 0} : new int[] {1, 0, 2};
        for (int axis : order) {
            if (result[axis] == 0.0) continue;
            result[axis] = referenceAxis(axis, current, result[axis], boxes, voxels);
            if (result[axis] != 0.0) {
                current = switch (axis) {
                    case 0 -> CollisionUtil.offsetX(current, result[axis]);
                    case 1 -> CollisionUtil.offsetY(current, result[axis]);
                    default -> CollisionUtil.offsetZ(current, result[axis]);
                };
            }
        }
        return new Vec3(result[0], result[1], result[2]);
    }

    private static double referenceAxis(int axis, AABB current, double value, List<AABB> boxes, List<VoxelShape> voxels) {
        for (AABB target : boxes) {
            value = switch (axis) {
                case 0 -> CollisionUtil.collideX(target, current, value);
                case 1 -> CollisionUtil.collideY(target, current, value);
                default -> CollisionUtil.collideZ(target, current, value);
            };
        }
        for (VoxelShape target : voxels) {
            value = switch (axis) {
                case 0 -> CollisionUtil.collideX(target, current, value);
                case 1 -> CollisionUtil.collideY(target, current, value);
                default -> CollisionUtil.collideZ(target, current, value);
            };
        }
        return value;
    }

    private static boolean hasEligibleAxis(Vec3 movement) {
        return Math.abs(movement.x) >= EPSILON || Math.abs(movement.y) >= EPSILON || Math.abs(movement.z) >= EPSILON;
    }

    private static List<AABB> obstacles(int count) {
        List<AABB> fixtures = List.of(
                new AABB(1.45, -2, -2, 2.5, 3, 3), new AABB(-2, -1, -2, 3, -0.35, 3),
                new AABB(-2, -2, 1.25, 3, 3, 2), new AABB(-2, 1.4, -2, 3, 2, 3),
                new AABB(-1.5, -2, -2, -0.4, 3, 3), new AABB(-2, -2, -1.5, 3, 3, -0.2));
        List<AABB> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; ++i) {
            boxes.add(i < fixtures.size() ? fixtures.get(i) : new AABB(20 + i, 0, 0, 21 + i, 1, 1));
        }
        return boxes;
    }

    private static List<AABB> farObstacles(int count) {
        List<AABB> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; ++i) boxes.add(new AABB(20 + i, 20, 20, 21 + i, 21, 21));
        return boxes;
    }

    private static List<VoxelShape> mixedVoxels() {
        return List.of(Shapes.or(Shapes.box(1.1, -1, -1, 2, 0.5, 2),
                Shapes.box(1.1, 0.5, 0.5, 2, 1.5, 2)), Shapes.box(-1, -1, 1.1, 2, 2, 2));
    }

    private static double[] encode(AABB box) {
        return new double[] {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ};
    }

    private static void assertVectorBits(Vec3 expected, Vec3 actual) {
        assertBits(expected.x, actual.x);
        assertBits(expected.y, actual.y);
        assertBits(expected.z, actual.z);
    }

    private static void assertBits(double expected, double actual) {
        assertEquals(Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual));
    }

    private static final class CountingList<T> extends AbstractList<T> {
        private final List<T> values;
        private int reads;

        private CountingList(List<T> values) {
            this.values = values;
        }

        @Override
        public T get(int index) {
            ++this.reads;
            return this.values.get(index);
        }

        @Override
        public int size() {
            return this.values.size();
        }
    }
}
