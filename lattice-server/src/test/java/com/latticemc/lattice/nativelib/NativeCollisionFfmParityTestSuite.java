package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.latticemc.lattice.nativelib.NativeCollisionSweep.SweepKind;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class NativeCollisionFfmParityTestSuite {
    private static final int STRIDE = NativeCollisionSweep.AABB_STRIDE;
    private static final double EPSILON = NativeCollisionSweep.COLLISION_EPSILON;
    private static final double[] FAR = {16, 16, 16, 17, 17, 17};

    @BeforeAll
    static void requireFfm() throws ReflectiveOperationException {
        assumeTrue(Runtime.version().feature() >= 25);
        assumeFalse(Boolean.getBoolean("lattice.disableEntityFfm"));
        assumeFalse(Boolean.getBoolean("collisionAudit.legacyLibrary"));
        assumeTrue((boolean) Module.class.getMethod("isNativeAccessEnabled")
                .invoke(NativeCollisionSweep.class.getModule()));
        assumeTrue(NativeCollisionSweep.isAvailable(), LatticeNative::failureReason);
        assertTrue(NativeCollisionSweep.isFfmCalcMaxOffsetAvailable(), "Missing FFM calcMaxOffset symbol");
        for (SweepKind kind : SweepKind.values()) {
            assertTrue(NativeCollisionSweep.isFfmSweepAvailable(kind), "Missing FFM sweep symbol for " + kind);
        }
    }

    @Test
    void singleAxisMatchesJavaAndJniAcrossEpsilonAndBufferSizes() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] movingBefore = moving.clone();
        for (int count : new int[] {1, 7, 8, 9, 128, 1024, 1025}) {
            for (int axis = 0; axis < 3; ++axis) {
                for (int sign : new int[] {-1, 1}) {
                    for (double gap : new double[] {-2 * EPSILON, -0.5 * EPSILON, 0, 0.5 * EPSILON, 2 * EPSILON}) {
                        double[] box = {0.25, 0.25, 0.25, 0.75, 0.75, 0.75};
                        box[axis] = sign > 0 ? 1 + gap : -1 - gap;
                        box[axis + 3] = sign > 0 ? 2 + gap : -gap;
                        double[] obstacles = obstacles(count, box);
                        double[] obstaclesBefore = obstacles.clone();
                        double expected = NativeCollisionSweep.javaCalcMaxOffset(axis, moving, sign, obstacles, count);
                        double jni = NativeCollisionSweep.calcMaxOffsetJni(axis, moving, sign, obstacles, count);
                        double ffm = NativeCollisionSweep.calcMaxOffsetFfm(axis, moving, sign, obstacles, count);
                        String context = "axis=" + axis + " count=" + count + " sign=" + sign + " gap=" + gap;
                        assertBits(expected, ffm, context);
                        assertBits(jni, ffm, context);
                        assertBits(ffm, NativeCollisionSweep.calcMaxOffset(axis, moving, sign, obstacles, count), context);
                        assertArrayEquals(obstaclesBefore, obstacles);
                    }
                }
            }
        }
        assertArrayEquals(movingBefore, moving);
    }

    @Test
    void orderedZeroAndShallowPenetrationMatchCurrentJavaWrapper() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        for (int count : new int[] {8, 9}) {
            for (int axis = 0; axis < 3; ++axis) {
                for (int sign : new int[] {-1, 1}) {
                    double[] touching = moving.clone();
                    touching[axis] = sign > 0 ? 1 : -1;
                    touching[axis + 3] = sign > 0 ? 2 : 0;
                    double[] shallow = touching.clone();
                    if (sign > 0) shallow[axis] -= 5.0e-8;
                    else shallow[axis + 3] += 5.0e-8;
                    double gap = sign > 0 ? shallow[axis] - moving[axis + 3]
                            : shallow[axis + 3] - moving[axis];
                    assertTrue(gap * sign < 0 && Math.abs(gap) < EPSILON);
                    for (boolean touchingFirst : new boolean[] {true, false}) {
                        // Include obstacles 0/1 and a pair spanning the SIMD/tail boundary at count 9.
                        for (int pairStart : new int[] {0, count - 2}) {
                            double[] aos = obstacles(count, FAR);
                            System.arraycopy(touchingFirst ? touching : shallow, 0,
                                    aos, pairStart * STRIDE, STRIDE);
                            System.arraycopy(touchingFirst ? shallow : touching, 0,
                                    aos, (pairStart + 1) * STRIDE, STRIDE);
                            String context = "ordered axis=" + axis + " sign=" + sign + " count=" + count
                                    + " touchingFirst=" + touchingFirst + " pairStart=" + pairStart;
                            assertOffsetAndSweeps(axis, moving, sign, sign, aos, count,
                                    touchingFirst ? 0.0 : gap, context);
                        }
                    }
                }
            }
        }
    }

    @Test
    void orderedContactSweepsRespectExplicitAndProductionAxisOrders() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] aos = obstacles(9, FAR);
        System.arraycopy(new double[] {1, 0, 0, 2, 1, 1}, 0, aos, 0, STRIDE);
        System.arraycopy(new double[] {1 - 5.0e-8, 0, 0, 2, 1, 1}, 0, aos, STRIDE, STRIDE);
        double[] desired = {1, 0.25, 1.25, 99, -0.0};
        for (boolean yzxOrder : new boolean[] {false, true}) {
            double[] expected = desired.clone();
            if (!yzxOrder) expected[0] = 0.0;
            assertSweeps(moving, desired, aos, 9, yzxOrder, expected, "ordered multi-axis");
        }
    }

    @Test
    void nanPayloadAndCrossAxisComparisonsMatchCurrentJavaWrapper() {
        // These numeric contracts belong to the current wrapper, not a Paper parity oracle.
        double nan = Double.longBitsToDouble(0x7ff8000000001234L);
        for (int count : new int[] {8, 9}) {
            for (int axis = 0; axis < 3; ++axis) {
                for (int sign : new int[] {-1, 1}) {
                    double[] moving = {0, 0, 0, 1, 1, 1};
                    double[] near = moving.clone();
                    near[axis] = sign > 0 ? 1.5 : -1.5;
                    near[axis + 3] = sign > 0 ? 2.5 : -0.5;
                    double[] aos = obstacles(count, FAR);
                    int base = (count - 1) * STRIDE;
                    System.arraycopy(near, 0, aos, base, STRIDE);
                    String context = "numeric axis=" + axis + " sign=" + sign + " count=" + count;
                    double desiredNan = Double.longBitsToDouble(0x7ff8000000001234L
                            | (sign < 0 ? Long.MIN_VALUE : 0L));
                    assertOffsetAndSweeps(axis, moving, desiredNan, sign, aos, count, desiredNan, context);

                    // Probe all four operands of the two skip differences, across both cross axes.
                    for (int operand = 0; operand < 4; ++operand) {
                        int cross = (axis + 1 + operand % 2) % 3;
                        for (boolean otherComparisonSkips : new boolean[] {false, true}) {
                            double[] box = moving.clone();
                            double[] input = aos.clone();
                            switch (operand) {
                                case 0 -> box[cross] = nan;
                                case 1 -> input[base + cross + 3] = nan;
                                case 2 -> box[cross + 3] = nan;
                                case 3 -> input[base + cross] = nan;
                                default -> throw new AssertionError(operand);
                            }
                            if (otherComparisonSkips) {
                                if (operand < 2) input[base + cross] = box[cross + 3] + 2;
                                else input[base + cross + 3] = box[cross] - 2;
                            }
                            assertOffsetAndSweeps(axis, box, sign, sign, input, count,
                                    sign * (otherComparisonSkips ? 1 : 0.5),
                                    context + " operand=" + operand + " skip=" + otherComparisonSkips);
                        }
                    }
                }
            }
        }
    }

    @Test
    void fullSweepKeepsAxisOrderLayoutsAndOutputTail() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] movingBefore = moving.clone();
        for (int count : new int[] {0, 1, 7, 8, 9, 128, 341, 342}) {
            double[] aos = count == 0 ? null : obstacles(count, new double[] {1.25, -1, 1.25, 4, 2, 4});
            double[] soa = count == 0 ? null : toSoa(aos, count);
            for (boolean yzxOrder : new boolean[] {false, true}) {
                double[] desired = {2, 0.5, yzxOrder ? 2.5 : 2, 99};
                double[] expected = desired.clone();
                if (count > 0) expected[yzxOrder ? 0 : 2] = 0.25;
                double[] javaResult = desired.clone();
                NativeCollisionSweep.javaAdjustMovement(moving, javaResult, aos, count, yzxOrder);
                assertArrayEquals(expected, javaResult);
                for (SweepKind kind : SweepKind.values()) {
                    double[] input = kind == SweepKind.SOA ? soa : aos;
                    double[] inputBefore = input == null ? null : input.clone();
                    double[] jni = desired.clone();
                    double[] ffm = desired.clone();
                    double[] production = desired.clone();
                    boolean jniApplied = NativeCollisionSweep.adjustMovementJni(kind, moving, jni, input, count, yzxOrder);
                    boolean ffmApplied = NativeCollisionSweep.adjustMovementFfm(kind, moving, ffm, input, count, yzxOrder);
                    boolean productionApplied = switch (kind) {
                        case AOS -> {
                            NativeCollisionSweep.adjustMovement(moving, production, input, count);
                            yield true;
                        }
                        case SOA -> {
                            NativeCollisionSweep.adjustMovementExperimentalSoa(moving, production, input, count, yzxOrder);
                            yield true;
                        }
                        case GATHER -> NativeCollisionSweep.adjustMovementExperimentalGather(
                                moving, production, input, count, yzxOrder);
                    };
                    String context = "kind=" + kind + " count=" + count + " yzx=" + yzxOrder;
                    assertEquals(jniApplied, ffmApplied, context);
                    assertEquals(ffmApplied, productionApplied, context);
                    assertArrayEquals(ffmApplied ? expected : desired, ffm, context);
                    assertArrayEquals(jni, ffm, context);
                    assertArrayEquals(ffm, production, context);
                    assertArrayEquals(inputBefore, input);
                }
            }
        }
        assertArrayEquals(movingBefore, moving);
    }

    @Test
    void snapshotSweepsMatchJniWhenMovementSharesObstacleStorage() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] shared = {0.25, -0.0, 2, 1, 1, 3, 99};
        for (SweepKind kind : SweepKind.values()) {
            double[] jni = shared.clone();
            double[] ffm = shared.clone();
            assertEquals(NativeCollisionSweep.adjustMovementJni(kind, moving, jni, jni, 1, true),
                    NativeCollisionSweep.adjustMovementFfm(kind, moving, ffm, ffm, 1, true));
            assertArrayEquals(jni, ffm);
        }
    }

    @Test
    void aliasedYxzAosRetainsJniAndItsOutput() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] shared = {2, 0, 0.25, 3, 1, 3, 99};
        double[] expected = shared.clone();
        NativeCollisionSweep.adjustMovementJni(SweepKind.AOS, moving, expected, expected, 1, false);
        assertThrows(IllegalArgumentException.class, () -> NativeCollisionSweep.adjustMovementFfm(
                SweepKind.AOS, moving, shared, shared, 1, false));
        assertArrayEquals(new double[] {2, 0, 0.25, 3, 1, 3, 99}, shared);
        NativeCollisionSweep.adjustMovement(moving, shared, shared, 1);
        assertArrayEquals(expected, shared);
    }

    @Test
    void validationAndSignedZeroAgreeBeforeCrossingTheAbi() {
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] movement = {0.25, -0.0, 2, 99};
        double[] obstacle = {-1, -1, 2, 2, 2, 3};
        assertBits(0.0, NativeCollisionSweep.calcMaxOffsetFfm(5, null, -0.0, null, -1), "signed zero");
        assertBits(Double.POSITIVE_INFINITY,
                NativeCollisionSweep.calcMaxOffsetFfm(5, null, Double.POSITIVE_INFINITY, null, 0), "empty input");
        assertThrows(IllegalArgumentException.class,
                () -> NativeCollisionSweep.calcMaxOffsetFfm(3, moving, 1, obstacle, 1));
        assertThrows(IllegalArgumentException.class,
                () -> NativeCollisionSweep.calcMaxOffsetFfm(0, moving, 1, obstacle, Integer.MAX_VALUE));
        for (SweepKind kind : SweepKind.values()) {
            assertThrows(IllegalArgumentException.class, () -> NativeCollisionSweep.adjustMovementFfm(
                    kind, moving, movement, obstacle, Integer.MAX_VALUE, false));
            assertThrows(IllegalArgumentException.class, () -> NativeCollisionSweep.adjustMovementFfm(
                    kind, moving, movement, obstacle, 2, false));
        }
        assertArrayEquals(new double[] {0.25, -0.0, 2, 99}, movement);
    }

    private static void assertOffsetAndSweeps(int axis, double[] moving, double desired, int sign,
                                              double[] aos, int count, double expected, String context) {
        double[] movingBefore = moving.clone();
        double[] aosBefore = aos.clone();
        for (int backend = 0; backend < 4; ++backend) {
            double actual = switch (backend) {
                case 0 -> NativeCollisionSweep.javaCalcMaxOffset(axis, moving, desired, aos, count);
                case 1 -> NativeCollisionSweep.calcMaxOffsetJni(axis, moving, desired, aos, count);
                case 2 -> NativeCollisionSweep.calcMaxOffsetFfm(axis, moving, desired, aos, count);
                case 3 -> NativeCollisionSweep.calcMaxOffset(axis, moving, desired, aos, count);
                default -> throw new AssertionError(backend);
            };
            String label = context + " single-axis backend=" + backend;
            assertRawBits(expected, actual, label);
            assertRawBits(movingBefore, moving, label + " moving");
            assertRawBits(aosBefore, aos, label + " obstacles");
        }
        double[] movement = {sign * 0.125, sign * 0.125, sign * 0.125, 99,
                Double.longBitsToDouble(0xfff8000000005678L), -0.0};
        movement[axis] = desired;
        for (boolean yzxOrder : new boolean[] {false, true}) {
            double[] javaResult = movement.clone();
            NativeCollisionSweep.javaAdjustMovement(moving, javaResult, aos, count, yzxOrder);
            assertRawBits(expected, javaResult[axis], context + " Java sweep yzx=" + yzxOrder);
            assertSweeps(moving, movement, aos, count, yzxOrder, javaResult, context);
        }
    }

    private static void assertSweeps(double[] moving, double[] desired, double[] aos, int count,
                                     boolean yzxOrder, double[] expected, String context) {
        double[] movingBefore = moving.clone();
        double[] aosBefore = aos.clone();
        double[] javaResult = desired.clone();
        NativeCollisionSweep.javaAdjustMovement(moving, javaResult, aos, count, yzxOrder);
        assertRawBits(expected, javaResult, context + " Java");
        assertRawBits(movingBefore, moving, context + " Java moving");
        assertRawBits(aosBefore, aos, context + " Java obstacles");
        double[] soa = toSoa(aos, count);
        for (SweepKind kind : SweepKind.values()) {
            double[] input = kind == SweepKind.SOA ? soa : aos;
            double[] inputBefore = input.clone();
            String label = context + " kind=" + kind + " yzx=" + yzxOrder;
            double[] jni = desired.clone();
            boolean jniApplied = NativeCollisionSweep.adjustMovementJni(
                    kind, moving, jni, input, count, yzxOrder);
            assertTrue(jniApplied || kind == SweepKind.GATHER, label);
            assertRawBits(jniApplied ? expected : desired, jni, label + " JNI");
            assertRawBits(movingBefore, moving, label + " JNI moving");
            assertRawBits(inputBefore, input, label + " JNI obstacles");
            double[] ffm = desired.clone();
            boolean ffmApplied = NativeCollisionSweep.adjustMovementFfm(
                    kind, moving, ffm, input, count, yzxOrder);
            assertEquals(jniApplied, ffmApplied, label);
            assertRawBits(jni, ffm, label + " FFM");
            assertRawBits(movingBefore, moving, label + " FFM moving");
            assertRawBits(inputBefore, input, label + " FFM obstacles");
            double[] production = desired.clone();
            double[] productionExpected = jniApplied ? expected : desired;
            if (kind == SweepKind.AOS) {
                // Production AoS selects its order from the original X/Z magnitudes (also for NaN).
                productionExpected = desired.clone();
                NativeCollisionSweep.javaAdjustMovementVanilla(moving, productionExpected, aos, count);
            }
            boolean productionApplied = switch (kind) {
                case AOS -> {
                    NativeCollisionSweep.adjustMovement(moving, production, input, count);
                    yield true;
                }
                case SOA -> {
                    NativeCollisionSweep.adjustMovementExperimentalSoa(
                            moving, production, input, count, yzxOrder);
                    yield true;
                }
                case GATHER -> NativeCollisionSweep.adjustMovementExperimentalGather(
                        moving, production, input, count, yzxOrder);
            };
            assertEquals(jniApplied, productionApplied, label);
            assertRawBits(productionExpected, production, label + " production");
            assertRawBits(movingBefore, moving, label + " production moving");
            assertRawBits(inputBefore, input, label + " production obstacles");
        }
    }

    private static double[] obstacles(int count, double[] near) {
        double[] encoded = new double[count * STRIDE + 1];
        for (int index = 0; index < count; ++index) {
            System.arraycopy(index == count / 2 ? near : FAR, 0, encoded, index * STRIDE, STRIDE);
        }
        encoded[count * STRIDE] = 101;
        return encoded;
    }

    private static double[] toSoa(double[] aos, int count) {
        double[] soa = aos.clone();
        for (int field = 0; field < STRIDE; ++field) {
            for (int index = 0; index < count; ++index) {
                soa[field * count + index] = aos[index * STRIDE + field];
            }
        }
        return soa;
    }

    private static void assertBits(double expected, double actual, String context) {
        assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual), context);
    }

    private static void assertRawBits(double expected, double actual, String context) {
        assertEquals(Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual), context);
    }

    private static void assertRawBits(double[] expected, double[] actual, String context) {
        assertEquals(expected.length, actual.length, context + " length");
        for (int index = 0; index < expected.length; ++index) {
            assertRawBits(expected[index], actual[index], context + " index=" + index);
        }
    }
}
