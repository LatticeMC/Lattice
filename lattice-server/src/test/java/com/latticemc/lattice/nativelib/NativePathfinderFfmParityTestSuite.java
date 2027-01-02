package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.pathfinder.PathType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

@EnabledForJreRange(min = JRE.JAVA_25)
class NativePathfinderFfmParityTestSuite {
    @BeforeAll
    static void requireRealFfmGroup() {
        assertTrue(NativePathfinder.isAvailable(), "ABI 12 library required");
        assertTrue(NativePathfinder.isFfmAvailable(), "complete FFM group/native authorization required");
        assertNotNull(foreign());
    }

    static NativePathfinder.ForeignPathfinder foreign() {
        NativePathfinder.ForeignPathfinder backend =
                EntityForeign.load(NativePathfinder.ForeignPathfinder.class, "PathfinderFfm");
        if (backend == null || !backend.available()) throw new AssertionError("Pathfinder FFM group unavailable");
        return backend;
    }

    @Test
    void flatRoutesKeepOrderingFloorsTargetsTailAndEmptyResult() {
        for (boolean optionalFloors : new boolean[] {false, true}) {
            Fixture f = new Fixture(7, -16, 4);
            if (optionalFloors) f.floors = null;
            compareFlat(f);
            f.types[3] = (byte) PathType.BLOCKED.ordinal();
            f.types[10] = (byte) PathType.FENCE.ordinal();
            compareFlat(f);
            f.targetX = new int[] {f.minX + 6, f.minX};
            f.targetY = new int[] {0, 0};
            f.targetZ = new int[] {f.minZ + 2, f.minZ + 4};
            compareFlat(f);
            Arrays.fill(f.types, (byte) PathType.BLOCKED.ordinal());
            assertEquals(0L, compareFlat(f));
            NativePathfinder.PathResult empty = f.publicSearch(0, 0, sentinel(f.nodes));
            assertNotNull(empty);
            assertEquals(0, empty.length());
        }
    }

    private static long compareFlat(Fixture f) {
        int[] jni = sentinel(f.nodes), ffm = jni.clone(), publicOut = jni.clone();
        long expected = f.jni(0, 0, false, jni);
        long actual = f.ffm(0, 0, false, ffm);
        assertEquals(expected, actual);
        assertArrayEquals(jni, ffm, "including untouched headers and output tail");
        assertDecoded(f.publicSearch(0, 0, publicOut), expected, jni);
        return actual;
    }

    @Test
    void bothSnapshotOrdersAndBothTransportsShareUploadMirrorAndInvalidation() {
        for (boolean legacy : new boolean[] {false, true}) {
            Fixture f = new Fixture(7, -17, -16);
            long jniWorld = (long) jni("nativeCreateMirrorWorld");
            long ffmWorld = foreign().createWorld();
            try {
                int[] a = sentinel(f.nodes), b = a.clone();
                long expected = f.jni(1, jniWorld, legacy, a);
                assertTrue(f.covered(jniWorld, true), "FFM sees JNI upload before a world switch");
                assertRawMirrorParity(f, jniWorld);
                long actual = f.ffm(1, ffmWorld, legacy, b);
                assertNotEquals(0, actual, "fixture must search successfully");
                assertEquals(expected, actual);
                assertArrayEquals(a, b);
                assertTrue(f.covered(ffmWorld, false), "JNI sees FFM upload");
                assertRawMirrorParity(f, ffmWorld);
                assertDecoded(f.publicSearch(2, ffmWorld, sentinel(f.nodes)), actual, b);
                assertDecoded(f.publicSearch(1, ffmWorld, sentinel(f.nodes)), actual, b);

                jni("nativeInvalidateStateMirror", ffmWorld, f.minX, 0, f.minZ);
                assertFalse(f.covered(ffmWorld, true));
                assertEquals(0, f.ffm(2, ffmWorld, false, sentinel(f.nodes)));
                assertNull(f.publicSearch(2, ffmWorld, sentinel(f.nodes)));
                f.ffm(1, ffmWorld, false, sentinel(f.nodes));
                foreign().invalidate(ffmWorld, f.minX, 0, f.minZ);
                assertFalse(f.covered(ffmWorld, false));
                assertEquals(0, f.jni(2, ffmWorld, false, sentinel(f.nodes)));
                // Re-upload a different descriptor: neither transport may retain old cells.
                Arrays.fill(f.cells, 0);
                a = sentinel(f.nodes); b = a.clone();
                assertEquals(f.jni(1, jniWorld, legacy, a), f.ffm(1, ffmWorld, legacy, b));
                assertArrayEquals(a, b);
                assertNull(f.publicSearch(1, ffmWorld, sentinel(f.nodes)));
            } finally {
                foreign().retireWorld(jniWorld);
                jni("nativeRetireMirrorWorld", ffmWorld);
            }
        }
    }

    @Test
    void overflowArenaKeepsAllThreeRoutesAndOutputTails() {
        Fixture f = new Fixture(129, -17, -16);
        compareFlat(f);
        long world = foreign().createWorld();
        try {
            int[] a = sentinel(f.nodes), b = a.clone();
            long expected = f.jni(1, world, false, a);
            assertNotEquals(0, expected);
            assertEquals(expected, f.ffm(1, world, false, b));
            assertArrayEquals(a, b);
            assertDecoded(f.publicSearch(1, world, sentinel(f.nodes)), expected, a);
            assertRawMirrorParity(f, world);
        } finally {
            foreign().retireWorld(world);
        }
    }

    @Test
    void snapshotFlagsAndMobCoordinatesKeepNativeEvaluationBranches() {
        Fixture f = new Fixture(3, -17, -16);
        long world = foreign().createWorld();
        try {
            for (PathType type : new PathType[] {PathType.WALKABLE, PathType.DOOR_WOOD_CLOSED,
                    PathType.DOOR_IRON_CLOSED, PathType.RAIL, PathType.WATER, PathType.FENCE}) {
                f.descriptorTypes[1] = (byte) type.ordinal();
                f.malus[type.ordinal()] = 0;
                for (int flags = 0; flags < 64; ++flags) {
                    f.flags = flags;
                    int[] a = sentinel(f.nodes), b = a.clone();
                    long expected = f.jni(1, world, false, a);
                    long actual = f.ffm(1, world, false, b);
                    assertEquals(expected, actual, type + " flags=" + flags);
                    assertArrayEquals(a, b);
                    int[] publicOut = sentinel(f.nodes);
                    if (actual == 0) assertNull(f.publicSearch(1, world, publicOut));
                    else assertDecoded(f.publicSearch(1, world, publicOut), actual, b);
                    a = sentinel(f.nodes); b = a.clone();
                    expected = f.jni(2, world, false, a);
                    assertEquals(expected, f.ffm(2, world, false, b));
                    assertArrayEquals(a, b);
                }
            }
        } finally {
            foreign().retireWorld(world);
        }
    }

    private static void assertRawMirrorParity(Fixture f, long world) {
        int[] a = sentinel(f.nodes), b = a.clone();
        long expected = f.jni(2, world, false, a);
        assertNotEquals(0, expected);
        assertEquals(expected, f.ffm(2, world, false, b));
        assertArrayEquals(a, b, "mirror search node count and path must match");
    }

    @Test
    void generationsKeepAll64BitsAndRetirementWorksWithSearchDisabled() {
        Fixture f = new Fixture(1, 0, 0);
        long baseline = foreign().diagnostics()[0];
        long world = NativePathfinder.createMirrorWorld();
        try {
            f.ffm(1, world, false, sentinel(f.nodes));
            assertTrue(f.covered(world, false));
            long alias = world + (1L << 32);
            assertFalse(f.covered(alias, true));
            assertEquals(0, f.ffm(1, alias, false, sentinel(f.nodes)));
            assertEquals(0, f.jni(2, alias, false, sentinel(f.nodes)));
            foreign().invalidate(alias, 0, 0, 0);
            assertTrue(f.covered(world, false));
            NativePathfinder.setEnabled(false);
            NativePathfinder.retireMirrorWorld(world);
        } finally {
            NativePathfinder.setEnabled(true);
            NativePathfinder.retireMirrorWorld(world);
        }
        assertFalse(f.covered(world, true));
        assertFalse(f.covered(world, false));
        assertNull(f.publicSearch(1, world, sentinel(f.nodes)));
        assertNull(f.publicSearch(2, world, sentinel(f.nodes)));
        assertEquals(baseline, foreign().diagnostics()[0]);
        assertArrayEquals((long[]) jni("nativeMirrorLifecycleDiagnostics"), foreign().diagnostics());
    }

    @Test
    void validationMatchesJniIncludingNanAndOverflow() {
        Fixture f = new Fixture(1, 0, 0);
        for (float range : new float[] {Float.NaN, Float.POSITIVE_INFINITY, 0, -1}) {
            f.range = range;
            if (range <= 0) {
                assertThrows(IllegalArgumentException.class, () -> f.jni(0, 0, false, sentinel(f.nodes)));
                assertThrows(IllegalArgumentException.class, () -> f.ffm(0, 0, false, sentinel(f.nodes)));
            } else {
                compareFlat(f);
            }
        }
        f.range = 16;
        f.minX = Integer.MAX_VALUE;
        f.size = 2;
        assertThrows(IllegalArgumentException.class, () -> f.jni(0, 0, false, sentinel(f.nodes)));
        assertThrows(IllegalArgumentException.class, () -> f.ffm(0, 0, false, sentinel(f.nodes)));
        f.size = 1;
        f.minX = Integer.MIN_VALUE;
        assertThrows(IllegalArgumentException.class, () -> f.jni(2, 0, false, sentinel(f.nodes)));
        assertThrows(IllegalArgumentException.class, () -> f.ffm(2, 0, false, sentinel(f.nodes)));
    }

    @Test
    @Timeout(30)
    void threadLocalMirrorsReplayCrossTransportLogsAndOverflow() throws Exception {
        long world = foreign().createWorld();
        CountDownLatch uploaded = new CountDownLatch(2), invalidated = new CountDownLatch(1);
        CountDownLatch reuploaded = new CountDownLatch(2), retired = new CountDownLatch(1);
        @SuppressWarnings("unchecked")
        FutureTask<Void>[] tasks = new FutureTask[2];
        for (int index = 0; index < tasks.length; ++index) {
            final boolean useFfm = index == 0;
            tasks[index] = new FutureTask<>(() -> {
                Fixture f = new Fixture(useFfm ? 7 : 9, -17, -16);
                int[] out = sentinel(f.nodes);
                assertNotEquals(0, useFfm ? f.ffm(1, world, false, out) : f.jni(1, world, false, out));
                uploaded.countDown();
                assertTrue(invalidated.await(10, TimeUnit.SECONDS));
                assertFalse(f.covered(world, useFfm));
                assertNotEquals(0, useFfm ? f.ffm(1, world, false, out) : f.jni(1, world, false, out));
                assertTrue(f.covered(world, !useFfm));
                reuploaded.countDown();
                assertTrue(retired.await(10, TimeUnit.SECONDS));
                assertFalse(f.covered(world, !useFfm));
                assertEquals(0, foreign().diagnostics()[1]);
                return null;
            });
            new Thread(tasks[index], "pathfinder-ffm-parity-" + index).start();
        }
        try {
            assertTrue(uploaded.await(10, TimeUnit.SECONDS));
            for (int i = 0; i < 4100; ++i) {
                if ((i & 1) == 0) foreign().invalidate(world, -17, 0, -16);
                else jni("nativeInvalidateStateMirror", world, -17, 0, -16);
            }
            invalidated.countDown();
            assertTrue(reuploaded.await(10, TimeUnit.SECONDS));
        } finally {
            foreign().retireWorld(world);
            invalidated.countDown();
            retired.countDown();
        }
        for (FutureTask<Void> task : tasks) task.get(10, TimeUnit.SECONDS);
    }

    private static void assertDecoded(NativePathfinder.PathResult result, long header, int[] raw) {
        assertNotNull(result);
        assertEquals((int) header, result.length());
        assertEquals(((header >>> 32) & 1) != 0, result.reachedTarget());
        assertEquals((int) (header >> 33), result.targetIndex());
        for (int i = 0; i < result.length(); ++i) {
            assertEquals(raw[3 + i * 3], result.x(i));
            assertEquals(raw[4 + i * 3], result.y(i));
            assertEquals(raw[5 + i * 3], result.z(i));
        }
    }

    static int[] sentinel(int nodes) {
        int[] out = new int[3 + nodes * 3 + 5];
        Arrays.fill(out, 0x12345678);
        return out;
    }

    static Object jni(String name, Object... arguments) {
        try {
            for (Method method : NativePathfinder.class.getDeclaredMethods()) {
                if (method.getName().equals(name)) {
                    method.setAccessible(true);
                    return method.invoke(null, arguments);
                }
            }
            throw new AssertionError("missing JNI method " + name);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new AssertionError(cause);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    // Prepared immutable state cells; this fixture does not emulate a world or callbacks.
    static final class Fixture {
        final NativePathfinder.ForeignPathfinder backend;
        int minX, minZ, size;
        final int nodes = 512;
        byte[] types;
        float[] floors;
        int[] cells;
        final byte[] descriptorTypes = {(byte) PathType.BLOCKED.ordinal(),
                (byte) PathType.WALKABLE.ordinal(), (byte) PathType.OPEN.ordinal()};
        final float[] descriptorFloors = {1, 0, 0};
        final float[] malus = NativePathfinder.pathfindingMalusFor(PathType.values());
        int[] targetX, targetY, targetZ;
        float range = 128;
        int flags = 16;

        Fixture(int size, int minX, int minZ) {
            this(size, minX, minZ, foreign());
        }

        Fixture(int size, int minX, int minZ, NativePathfinder.ForeignPathfinder backend) {
            this.backend = backend;
            this.size = size; this.minX = minX; this.minZ = minZ;
            types = new byte[size * size];
            Arrays.fill(types, (byte) PathType.WALKABLE.ordinal());
            floors = new float[types.length];
            int edge = size + 2;
            cells = new int[edge * edge * 3];
            Arrays.fill(cells, edge * edge, edge * edge * 2, 1);
            Arrays.fill(cells, edge * edge * 2, cells.length, 2);
            targetX = new int[] {minX + size - 1};
            targetY = new int[] {0};
            targetZ = new int[] {minZ + size - 1};
        }

        long ffm(int mode, long world, boolean legacy, int[] out) {
            return backend.search(mode, world, cells, mode == 0 ? types : descriptorTypes,
                    mode == 0 ? floors : descriptorFloors, 3,
                    minX - 1, -1, minZ - 1, size + 2, 3, size + 2,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, flag(16), flag(32),
                    minX, 0, minZ, flag(1), flag(2), flag(4), flag(8), -64, legacy, out);
        }

        long jni(int mode, long world, boolean legacy, int[] out) {
            if (mode == 0) return (long) NativePathfinderFfmParityTestSuite.jni("nativeFindPath",
                    types, floors, minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1F, 3, malus, 1.125F, 0.6F, flag(1), flag(2), flag(4), flag(8), -64, out);
            if (mode == 1) return (long) NativePathfinderFfmParityTestSuite.jni("nativeFindPathFromStateSnapshot",
                    cells, descriptorTypes, descriptorFloors, 3,
                    minX - 1, -1, minZ - 1, size + 2, 3, size + 2,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1F, 3, malus, 1.125F, 0.6F, flag(16), flag(32), minX, 0, minZ,
                    flag(1), flag(2), flag(4), flag(8), -64, world, legacy, out);
            return (long) NativePathfinderFfmParityTestSuite.jni("nativeFindPathFromStateMirror",
                    world, minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1F, 3, malus, 1.125F, 0.6F, flag(16), flag(32), minX, 0, minZ,
                    flag(1), flag(2), flag(4), flag(8), -64, out);
        }

        NativePathfinder.PathResult publicSearch(int mode, long world, int[] out) {
            if (mode == 0) return NativePathfinder.findPath(types, floors,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, flag(1), flag(2), flag(4), flag(8), -64, out);
            if (mode == 1) return NativePathfinder.findPathFromStateSnapshot(
                    cells, descriptorTypes, descriptorFloors, 3,
                    minX - 1, -1, minZ - 1, size + 2, 3, size + 2,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, flag(16), flag(32), minX, 0, minZ,
                    flag(1), flag(2), flag(4), flag(8), -64, world, out);
            return NativePathfinder.findPathFromStateMirror(world,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ,
                    targetX, targetY, targetZ, targetX.length, range, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, flag(16), flag(32), minX, 0, minZ,
                    flag(1), flag(2), flag(4), flag(8), -64, out);
        }

        private boolean flag(int mask) { return (flags & mask) != 0; }

        boolean covered(long world, boolean ffm) {
            return ffm ? foreign().covers(world, minX - 1, -1, minZ - 1, size + 2, 3, size + 2)
                    : (boolean) NativePathfinderFfmParityTestSuite.jni("nativeStateMirrorCovers",
                            world, minX - 1, -1, minZ - 1, size + 2, 3, size + 2);
        }
    }
}
