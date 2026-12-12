package net.minecraft.world.level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BlockGetterTraversalTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void preservesBaselineVisitsForStaticSmallTravelAndEarlyStop() {
        Vec3 travel = new Vec3(0.1, 0.1, 0.1);
        AABB boundingBox = new AABB(0.4, 0.4, 0.4, 0.9, 0.9, 0.9);

        assertTraversalMatchesBaseline(travel, boundingBox, Integer.MAX_VALUE);
        assertTraversalMatchesBaseline(travel, boundingBox, 1);
    }

    @Test
    void preservesBaselineVisitsAtNegativeTOneBoundary() {
        assertTraversalMatchesBaseline(new Vec3(-0.2, 0.0, -0.1), new AABB(5.0, 0.2, 0.4, 5.6, 0.8, 0.8), Integer.MAX_VALUE);
    }

    @Test
    void preservesBaselineVisitsAtZeroAxisIntegerPlane() {
        assertTraversalMatchesBaseline(new Vec3(0.1, 0.0, 0.0), new AABB(0.4, 0.0, 0.4, 0.9, 0.5, 0.9), Integer.MAX_VALUE);
    }

    @Test
    void preservesBaselineVisitsForMultiAxisTie() {
        assertTraversalMatchesBaseline(new Vec3(0.5, 0.5, 0.5), new AABB(1.0, 1.0, 1.0, 1.5, 1.5, 1.5), Integer.MAX_VALUE);
    }

    @Test
    void preservesBaselineVisitsWithZDominantTravel() {
        Vec3 travel = new Vec3(0.125, -0.25, -1.0);
        AABB boundingBox = new AABB(0.25, -0.25, -0.75, 1.75, 0.75, 0.75);
        assertTraversalMatchesBaseline(travel, boundingBox, Integer.MAX_VALUE);
    }

    @Test
    void preservesVisitsAndStopsForSweptPlanesAcrossNegativeChunkEdges() {
        AABB xPlane = new AABB(-16.075, -59.75, 15.2, -15.475, -57.8, 15.8);
        AABB zPlane = new AABB(15.2, -59.75, -16.075, 15.8, -57.8, -15.475);
        for (int stopAfter : new int[]{1, 4, 6, Integer.MAX_VALUE}) {
            assertTraversalMatchesBaseline(new Vec3(-0.24, 0.0, 0.0), xPlane, stopAfter);
            assertTraversalMatchesBaseline(new Vec3(0.24, -0.125, 0.0), xPlane, stopAfter);
            assertTraversalMatchesBaseline(new Vec3(0.0, 0.0, -0.24), zPlane, stopAfter);
            assertTraversalMatchesBaseline(new Vec3(0.0, -0.125, 0.24), zPlane, stopAfter);
        }
    }

    @Test
    void preservesOverriddenDirectionAxisAccessorInSweptPlanes() {
        Vec3 direction = new Vec3(0.125, 0.0, 0.0) {
            @Override
            public double get(Direction.Axis axis) {
                return axis == Direction.Axis.Y ? -1.0 : super.get(axis);
            }
        };
        Vec3 to = new Vec3(0.125, 0.0, 0.0) {
            @Override
            public Vec3 subtract(Vec3 from) {
                return direction;
            }
        };
        AABB box = new AABB(0.375, 0.375, 0.375, 1.375, 1.875, 0.875);
        assertTraversalMatchesBaseline(to, box, Integer.MAX_VALUE);
    }

    @Test
    void recordsMutatedInitialCursorAndAdvancesOverDuplicateEndPositions() {
        Vec3 travel = new Vec3(0.125, 0.0, 0.0);
        AABB boundingBox = new AABB(0.375, 0.375, 0.375, 1.375, 0.875, 0.875);

        for (boolean continueAtEnd : new boolean[]{true, false}) {
            List<BlockPos> cursors = new ArrayList<>();
            List<Visit> visits = new ArrayList<>();
            boolean result = BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, (pos, step) -> {
                cursors.add(pos);
                visits.add(new Visit(pos.immutable(), step));
                if (step == 0 && pos.getX() == 0) {
                    ((BlockPos.MutableBlockPos)pos).set(2, 0, 0);
                }

                return step == 0 || continueAtEnd;
            });

            assertEquals(continueAtEnd, result);
            assertEquals(List.of(new Visit(BlockPos.ZERO, 0), new Visit(new BlockPos(1, 0, 0), 0), new Visit(BlockPos.ZERO, 1)), visits);
            assertSame(cursors.get(0), cursors.get(1));
            assertNotSame(cursors.get(0), cursors.get(2));
            assertEquals(new BlockPos(continueAtEnd ? 1 : 0, 0, 0), cursors.get(2));
        }
    }

    @Test
    void countsAClippedStepWithOnlyDuplicatePositions() {
        Vec3 travel = new Vec3(2.0, 0.0, 0.0);
        AABB boundingBox = new AABB(1.875, 0.375, 0.375, 2.75, 0.875, 0.875);
        List<Visit> visits = new ArrayList<>();

        boolean result = BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, (pos, step) -> {
            visits.add(new Visit(pos.immutable(), step));
            if (step == 0 && pos.getX() == -1) {
                ((BlockPos.MutableBlockPos)pos).set(1, 0, 0);
            }

            return step == 0;
        });

        assertFalse(result);
        assertEquals(List.of(new Visit(new BlockPos(-1, 0, 0), 0), new Visit(BlockPos.ZERO, 0), new Visit(new BlockPos(2, 0, 0), 2)), visits);
    }

    @Test
    void preservesOverriddenBoxCornerAccessorsAndOrder() {
        List<String> reads = new ArrayList<>();
        AABB boundingBox = new AABB(0.375, 0.375, 0.375, 1.375, 0.875, 0.875) {
            @Override
            public Vec3 getMinPosition() {
                reads.add("min");
                return new Vec3(-0.125, this.minY, this.minZ);
            }

            @Override
            public Vec3 getMaxPosition() {
                reads.add("max");
                return super.getMaxPosition();
            }
        };

        assertTraversalMatchesBaseline(new Vec3(0.125, 0.0, 0.0), boundingBox, Integer.MAX_VALUE);
        assertEquals(List.of("min", "max", "min", "max"), reads);
    }

    @Test
    void preservesOuterTraversalWhenVisitorReenters() {
        Vec3 travel = new Vec3(0.5, 0.5, 0.5);
        AABB boundingBox = new AABB(1.0, 1.0, 1.0, 1.5, 1.5, 1.5);
        List<Visit> expected = new ArrayList<>();
        boolean expectedResult = baselineForEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, visitor(expected, Integer.MAX_VALUE));
        List<Visit> actual = new ArrayList<>();
        boolean[] reentered = new boolean[1];
        boolean actualResult = BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, (pos, index) -> {
            actual.add(new Visit(pos.immutable(), index));
            if (!reentered[0]) {
                reentered[0] = true;
                BlockPos beforeReentry = pos.immutable();
                BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, new Vec3(-0.25, 0.25, 0.0), boundingBox, (ignoredPos, ignoredIndex) -> true);
                assertEquals(beforeReentry, pos);
            }

            return true;
        });

        assertEquals(expected, actual);
        assertEquals(expectedResult, actualResult);
    }

    @Test
    void restoresScratchAfterVisitorThrows() {
        Vec3 travel = new Vec3(0.5, 0.5, 0.5);
        AABB boundingBox = new AABB(1.0, 1.0, 1.0, 1.5, 1.5, 1.5);

        assertThrows(IllegalStateException.class, () -> BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, (pos, index) -> {
            throw new IllegalStateException("visitor failure");
        }));

        assertTraversalMatchesBaseline(travel, boundingBox, Integer.MAX_VALUE);
    }

    @Test
    void preservesPlaneTraversalWhenVisitorReentersBeforeAndAfterDeduplication() throws ReflectiveOperationException {
        for (boolean alongX : new boolean[]{true, false}) {
            AABB box = alongX ? new AABB(0.375, 0.375, 0.375, 1.375, 1.875, 0.875)
                : new AABB(0.375, 0.375, 0.375, 0.875, 1.875, 1.375);
            for (int sign : new int[]{-1, 1}) {
                Vec3 travel = alongX ? new Vec3(sign * 2.0, 0.0, 0.0) : new Vec3(0.0, 0.0, sign * 2.0);
                assertPlaneBranch(travel, box);
                for (boolean initial : new boolean[]{true, false}) {
                    List<Visit> expected = new ArrayList<>();
                    boolean expectedResult = baselineForEachBlockIntersectedBetween(Vec3.ZERO, travel, box, visitor(expected, Integer.MAX_VALUE));
                    List<Visit> actual = new ArrayList<>();
                    boolean[] reentered = new boolean[1];
                    int depthBefore = scratchDepth();
                    boolean actualResult = BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, box, (pos, step) -> {
                        actual.add(new Visit(pos.immutable(), step));
                        if (!reentered[0] && (step == 0) == initial) {
                            reentered[0] = true;
                            BlockPos before = pos.immutable();
                            Vec3 innerTravel = travel.scale(-1.0);
                            assertPlaneBranch(innerTravel, box);
                            for (int stopAfter : new int[]{3, 5}) {
                                List<Visit> innerExpected = new ArrayList<>();
                                boolean innerExpectedResult = baselineForEachBlockIntersectedBetween(
                                    Vec3.ZERO, innerTravel, box, visitor(innerExpected, stopAfter));
                                List<Visit> innerActual = new ArrayList<>();
                                boolean innerResult = BlockGetter.forEachBlockIntersectedBetween(
                                    Vec3.ZERO, innerTravel, box, visitor(innerActual, stopAfter));
                                assertEquals(innerExpected, innerActual);
                                assertEquals(innerExpectedResult, innerResult);
                                assertFalse(innerResult);
                                assertEquals(stopAfter, innerActual.size());
                                assertEquals(stopAfter == 3, innerActual.get(stopAfter - 1).index() == 0);
                                assertEquals(before, pos);
                            }
                        }
                        return true;
                    });
                    assertTrue(reentered[0], "Must reenter from the selected plane phase");
                    assertEquals(expected, actual);
                    assertEquals(expectedResult, actualResult);
                    assertEquals(depthBefore, scratchDepth(), "Nested early stops must release their scratch slots");
                }
            }
        }
    }

    @Test
    void planeVisitorExceptionsKeepIdentityAndReleaseScratch() throws ReflectiveOperationException {
        for (boolean alongX : new boolean[]{true, false}) {
            AABB box = alongX ? new AABB(0.375, 0.375, 0.375, 1.375, 1.875, 0.875)
                : new AABB(0.375, 0.375, 0.375, 0.875, 1.875, 1.375);
            for (int sign : new int[]{-1, 1}) {
                Vec3 travel = alongX ? new Vec3(sign * 2.0, 0.0, 0.0) : new Vec3(0.0, 0.0, sign * 2.0);
                assertPlaneBranch(travel, box);
                for (boolean initial : new boolean[]{true, false}) {
                    List<Visit> expected = new ArrayList<>();
                    baselineForEachBlockIntersectedBetween(Vec3.ZERO, travel, box, visitor(expected, Integer.MAX_VALUE));
                    List<Visit> actual = new ArrayList<>();
                    IllegalStateException failure = new IllegalStateException("plane visitor failure");
                    int depthBefore = scratchDepth();
                    assertSame(failure, assertThrows(IllegalStateException.class, () ->
                        BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, box, (pos, step) -> {
                            actual.add(new Visit(pos.immutable(), step));
                            if ((step == 0) == initial) throw failure;
                            return true;
                        })));
                    assertEquals(depthBefore, scratchDepth(), "Throwing from either plane phase must release scratch");
                    assertEquals(expected.subList(0, actual.size()), actual);
                    assertTraversalMatchesBaseline(travel, box, Integer.MAX_VALUE);
                }
            }
        }
    }

    private static void assertPlaneBranch(Vec3 travel, AABB box) {
        assertEquals(Vec3.class, travel.subtract(Vec3.ZERO).getClass());
        for (AABB bounds : new AABB[]{box.move(travel.scale(-1.0)), box}) {
            int xSpan = Mth.floor(bounds.maxX) - Mth.floor(bounds.minX);
            int zSpan = Mth.floor(bounds.maxZ) - Mth.floor(bounds.minZ);
            assertTrue(xSpan == 0 || zSpan == 0, "Both directed boxes must use the plane branch");
        }
    }

    private static int scratchDepth() throws ReflectiveOperationException {
        Field depth = BlockIntersectionScratch.class.getDeclaredField("depth");
        depth.setAccessible(true);
        return depth.getInt(BlockIntersectionScratch.THREAD_LOCAL.get());
    }

    @Test
    void replacesOversizedReleasedSet() throws ReflectiveOperationException {
        BlockIntersectionScratch scratch = new BlockIntersectionScratch();
        LongSet oversizedSet = scratch.acquire();
        for (long value = 0; value <= 256; value++) {
            oversizedSet.add(value);
        }

        scratch.release();

        LongOpenHashSet replacement = scratchSets(scratch).get(0);
        assertNotSame(oversizedSet, replacement);
        assertSame(replacement, scratch.acquire());
        scratch.release();
    }

    @Test
    void trimsScratchDepthAfterNestedReleases() throws ReflectiveOperationException {
        BlockIntersectionScratch scratch = new BlockIntersectionScratch();
        for (int depth = 0; depth < 5; depth++) {
            scratch.acquire();
        }

        for (int depth = 0; depth < 5; depth++) {
            scratch.release();
        }

        assertEquals(4, scratchSets(scratch).size());
    }

    @Test
    void preservesOuterTraversalAfterLargeInnerTraversal() {
        Vec3 travel = new Vec3(0.5, 0.5, 0.5);
        AABB boundingBox = new AABB(1.0, 1.0, 1.0, 1.5, 1.5, 1.5);
        List<Visit> expected = new ArrayList<>();
        boolean expectedResult = baselineForEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, visitor(expected, Integer.MAX_VALUE));
        List<Visit> actual = new ArrayList<>();
        boolean[] reentered = new boolean[1];
        boolean actualResult = BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, (pos, index) -> {
            actual.add(new Visit(pos.immutable(), index));
            if (!reentered[0]) {
                reentered[0] = true;
                BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, new Vec3(300.0, 0.0, 0.0), boundingBox, (ignoredPos, ignoredIndex) -> true);
            }

            return true;
        });

        assertEquals(expected, actual);
        assertEquals(expectedResult, actualResult);
    }

    @SuppressWarnings("unchecked")
    private static List<LongOpenHashSet> scratchSets(BlockIntersectionScratch scratch) throws ReflectiveOperationException {
        Field sets = BlockIntersectionScratch.class.getDeclaredField("sets");
        sets.setAccessible(true);
        return (List<LongOpenHashSet>)sets.get(scratch);
    }

    private static void assertTraversalMatchesBaseline(Vec3 travel, AABB boundingBox, int stopAfter) {
        List<Visit> expected = new ArrayList<>();
        boolean expectedResult = baselineForEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, visitor(expected, stopAfter));
        List<Visit> actual = new ArrayList<>();
        boolean actualResult = BlockGetter.forEachBlockIntersectedBetween(Vec3.ZERO, travel, boundingBox, visitor(actual, stopAfter));

        assertEquals(expected, actual);
        assertEquals(expectedResult, actualResult);
    }

    private static BlockGetter.BlockStepVisitor visitor(List<Visit> visits, int stopAfter) {
        return (pos, index) -> {
            visits.add(new Visit(pos.immutable(), index));
            return visits.size() < stopAfter;
        };
    }

    private static boolean baselineForEachBlockIntersectedBetween(Vec3 from, Vec3 to, AABB boundingBox, BlockGetter.BlockStepVisitor visitor) {
        Vec3 travel = to.subtract(from);
        if (travel.lengthSqr() < Mth.square(1.0E-5F)) {
            for (BlockPos pos : BlockPos.betweenClosed(boundingBox)) {
                if (!visitor.visit(pos, 0)) {
                    return false;
                }
            }

            return true;
        }

        LongSet visited = new LongOpenHashSet();
        for (BlockPos pos : BlockPos.betweenCornersInDirection(boundingBox.move(travel.scale(-1.0)), travel)) {
            if (!visitor.visit(pos, 0)) {
                return false;
            }

            visited.add(pos.asLong());
        }

        int steps = baselineAddCollisionsAlongTravel(visited, travel, boundingBox, visitor);
        if (steps < 0) {
            return false;
        }

        for (BlockPos pos : BlockPos.betweenCornersInDirection(boundingBox, travel)) {
            if (visited.add(pos.asLong()) && !visitor.visit(pos, steps + 1)) {
                return false;
            }
        }

        return true;
    }

    private static int baselineAddCollisionsAlongTravel(LongSet output, Vec3 travel, AABB boundingBox, BlockGetter.BlockStepVisitor visitor) {
        double xsize = boundingBox.getXsize();
        double ysize = boundingBox.getYsize();
        double zsize = boundingBox.getZsize();
        Vec3i furthestCorner = getFurthestCorner(travel);
        Vec3 corner = boundingBox.getCenter();
        Vec3 end = new Vec3(
            corner.x() + xsize * 0.5 * furthestCorner.getX(),
            corner.y() + ysize * 0.5 * furthestCorner.getY(),
            corner.z() + zsize * 0.5 * furthestCorner.getZ()
        );
        Vec3 start = end.subtract(travel);
        int x = Mth.floor(start.x);
        int y = Mth.floor(start.y);
        int z = Mth.floor(start.z);
        int xDirection = Mth.sign(travel.x);
        int yDirection = Mth.sign(travel.y);
        int zDirection = Mth.sign(travel.z);
        double xStep = xDirection == 0 ? Double.MAX_VALUE : xDirection / travel.x;
        double yStep = yDirection == 0 ? Double.MAX_VALUE : yDirection / travel.y;
        double zStep = zDirection == 0 ? Double.MAX_VALUE : zDirection / travel.z;
        double xDistance = xStep * (xDirection > 0 ? 1.0 - Mth.frac(start.x) : Mth.frac(start.x));
        double yDistance = yStep * (yDirection > 0 ? 1.0 - Mth.frac(start.y) : Mth.frac(start.y));
        double zDistance = zStep * (zDirection > 0 ? 1.0 - Mth.frac(start.z) : Mth.frac(start.z));
        int steps = 0;

        while (xDistance <= 1.0 || yDistance <= 1.0 || zDistance <= 1.0) {
            if (xDistance < yDistance) {
                if (xDistance < zDistance) {
                    x += xDirection;
                    xDistance += xStep;
                } else {
                    z += zDirection;
                    zDistance += zStep;
                }
            } else if (yDistance < zDistance) {
                y += yDirection;
                yDistance += yStep;
            } else {
                z += zDirection;
                zDistance += zStep;
            }

            Optional<Vec3> intersection = AABB.clip(x, y, z, x + 1, y + 1, z + 1, start, end);
            if (intersection.isPresent()) {
                steps++;
                Vec3 point = intersection.get();
                double clampedX = Mth.clamp(point.x, x + 1.0E-5F, x + 1.0 - 1.0E-5F);
                double clampedY = Mth.clamp(point.y, y + 1.0E-5F, y + 1.0 - 1.0E-5F);
                double clampedZ = Mth.clamp(point.z, z + 1.0E-5F, z + 1.0 - 1.0E-5F);
                int endX = Mth.floor(clampedX - xsize * furthestCorner.getX());
                int endY = Mth.floor(clampedY - ysize * furthestCorner.getY());
                int endZ = Mth.floor(clampedZ - zsize * furthestCorner.getZ());
                int index = steps;

                for (BlockPos pos : BlockPos.betweenCornersInDirection(x, y, z, endX, endY, endZ, travel)) {
                    if (output.add(pos.asLong()) && !visitor.visit(pos, index)) {
                        return -1;
                    }
                }
            }
        }

        return steps;
    }

    private static Vec3i getFurthestCorner(Vec3 vector) {
        double x = Math.abs(Vec3.X_AXIS.dot(vector));
        double y = Math.abs(Vec3.Y_AXIS.dot(vector));
        double z = Math.abs(Vec3.Z_AXIS.dot(vector));
        int xDirection = vector.x >= 0.0 ? 1 : -1;
        int yDirection = vector.y >= 0.0 ? 1 : -1;
        int zDirection = vector.z >= 0.0 ? 1 : -1;
        if (x <= y && x <= z) {
            return new Vec3i(-xDirection, -zDirection, yDirection);
        }

        return y <= z ? new Vec3i(zDirection, -yDirection, -xDirection) : new Vec3i(-yDirection, xDirection, -zDirection);
    }

    private record Visit(BlockPos blockPos, int index) {
    }
}
