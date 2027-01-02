package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mockStatic;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class NativeAabbQueryTestSuite {
    private static final int AABB_STRIDE = NativeAabbQuery.AABB_STRIDE;

    @Test
    void touchingFacesDoNotIntersect() {
        double[] query = {0.0, 0.0, 0.0, 1.0, 1.0, 1.0};
        double[] entity = {1.0, 0.0, 0.0, 2.0, 1.0, 1.0};
        long[] visibility = new long[1];

        NativeAabbQuery.javaScan(query, 1, entity, 1, visibility);

        assertEquals(0L, visibility[0]);
    }

    @Test
    void soaScanMatchesTheAoSReferenceAcrossBitmapWords() {
        assertLayoutsMatchJava(4, 130, NativeAabbQuery::javaScan);
    }

    @Test
    void jniMatchesJavaAcrossLayoutsAndBatchSizes() {
        LatticeNative.ensureLoaded();
        assumeTrue(LatticeNative.isLoaded(), LatticeNative.failureReason());
        assertNativeScansMatchJava((queries, queryCount, entities, entityCount, stride, visibility, soa) -> {
            NativeAabbQuery.validateScan(queries, queryCount, entities, entityCount, stride, visibility, soa);
            NativeAabbQuery.nativeScanIntersect(queries, queryCount, entities, entityCount, stride, visibility, soa);
        });
    }

    @Test
    void ffmMatchesJavaAcrossLayoutsAndBatchSizes() {
        assumeTrue(Runtime.version().feature() >= 25, "AABB FFM requires Java 25");
        assumeTrue(EntityForeign.isNativeAccessEnabled(), "native access disabled");
        assumeTrue(!Boolean.getBoolean("lattice.disableEntityFfm"), "entity FFM disabled");
        LatticeNative.ensureLoaded();
        assumeTrue(LatticeNative.isLoaded(), LatticeNative.failureReason());
        assertNativeScansMatchJava((queries, queryCount, entities, entityCount, stride, visibility, soa) ->
                assertTrue(NativeAabbQuery.tryFfmScan(queries, queryCount, entities, entityCount, stride, visibility, soa),
                        "lattice_aabb_scan_v1 unavailable"));
    }

    @Test
    void unloadedEmptyScansIgnoreUnusedInputs() {
        long[] visibility = {-1L};
        try (var unloaded = mockStatic(LatticeNative.class)) {
            unloaded.when(LatticeNative::isLoaded).thenReturn(false);
            NativeAabbQuery.scan(null, 1, null, 0, visibility);
            NativeAabbQuery.scanSoa(null, 0, null, 1, visibility);
            NativeAabbQuery.scanSoaStrided(null, 0, null, 1, 32, visibility);
            assertFalse(NativeAabbQuery.tryFfmScan(null, 1, null, 0, 0, visibility, false));
            assertArrayEquals(new long[] {-1L}, visibility);
            assertEquals("null visibility", assertThrows(IllegalArgumentException.class,
                    () -> NativeAabbQuery.scan(null, 0, null, 0, null)).getMessage());
            assertEquals("negative count", assertThrows(IllegalArgumentException.class,
                    () -> NativeAabbQuery.scanSoaStrided(null, 0, null, 1, 0, visibility)).getMessage());
        }
    }

    @Test
    void rejectsOverflowingArraySizesBeforeScanning() {
        double[] empty = new double[0];
        long[] noVisibility = new long[0];
        assertEquals("visibility array too short", assertThrows(IllegalArgumentException.class,
                () -> NativeAabbQuery.scan(empty, 1 << 16, empty, 1 << 22, noVisibility)).getMessage());
        try (var loaded = mockStatic(LatticeNative.class)) {
            loaded.when(LatticeNative::isLoaded).thenReturn(true);
            assertEquals("lattice aabb: queries too short", assertThrows(IllegalArgumentException.class,
                    () -> NativeAabbQuery.scan(empty, Integer.MAX_VALUE, null, 0, noVisibility)).getMessage());
            assertEquals("lattice aabb: entities too short", assertThrows(IllegalArgumentException.class,
                    () -> NativeAabbQuery.scan(null, 0, empty, Integer.MAX_VALUE, noVisibility)).getMessage());
            assertEquals("lattice aabb: entities too short", assertThrows(IllegalArgumentException.class,
                    () -> NativeAabbQuery.tryFfmScan(new double[AABB_STRIDE], 1, new double[AABB_STRIDE],
                            1, Integer.MAX_VALUE, new long[1], true)).getMessage());
        }
    }

    private static void assertNativeScansMatchJava(Scan scan) {
        assertLayoutsMatchJava(1, 256, scan);
        assertLayoutsMatchJava(1, 257, scan);
        assertLayoutsMatchJava(1, 1360, scan);
        assertLayoutsMatchJava(1, 1361, scan);
        assertLayoutsMatchJava(1, 257, scan);
        assertLayoutsMatchJava(2, 128, scan);
        assertLayoutsMatchJava(4, 130, scan);

        long[] visibility = {-1L};
        scan.run(null, 0, new double[2 * AABB_STRIDE], 1, 2, visibility, true);
        assertEquals(-1L, visibility[0]);
        scan.run(new double[AABB_STRIDE], 1, null, 0, 0, visibility, false);
        assertEquals(-1L, visibility[0]);
    }

    private static void assertLayoutsMatchJava(int queryCount, int entityCount, Scan scan) {
        double[] queryCases = {
            Double.NEGATIVE_INFINITY, -0.0, 0.0, Double.POSITIVE_INFINITY, 1.0, 1.0,
            64.0, 0.0, 0.0, 65.0, 1.0, 1.0,
            Double.NaN, 0.0, 0.0, 65.0, 1.0, 1.0,
            Double.NEGATIVE_INFINITY, -1.0, 0.0, Double.POSITIVE_INFINITY, +0.0, 1.0,
        };
        double[] queries = new double[(queryCount + 1) * AABB_STRIDE];
        int caseCount = queryCases.length / AABB_STRIDE;
        for (int query = 0; query < queryCount; ++query) {
            System.arraycopy(queryCases, (query % caseCount) * AABB_STRIDE, queries, query * AABB_STRIDE, AABB_STRIDE);
        }

        int stride = entityCount + 7;
        double[] aos = new double[(entityCount + 1) * AABB_STRIDE];
        double[] soa = new double[entityCount * AABB_STRIDE];
        double[] strided = new double[stride * AABB_STRIDE];
        Arrays.fill(strided, Double.NaN);
        for (int entity = 0; entity < entityCount; ++entity) {
            int base = entity * AABB_STRIDE;
            aos[base] = entity;
            aos[base + 1] = -0.0;
            aos[base + 2] = 0.0;
            aos[base + 3] = entity == 32 ? Double.NaN : entity + 1.0;
            aos[base + 4] = 1.0;
            aos[base + 5] = 1.0;
            for (int component = 0; component < AABB_STRIDE; ++component) {
                soa[component * entityCount + entity] = aos[base + component];
                strided[component * stride + entity] = aos[base + component];
            }
        }

        long[] expected = new long[queryCount * NativeAabbQuery.rowLongs(entityCount) + 1];
        long[] actual = new long[expected.length];
        Arrays.fill(expected, -1L);
        NativeAabbQuery.javaScan(queries, queryCount, aos, entityCount, expected);

        Arrays.fill(actual, -1L);
        scan.run(queries, queryCount, aos, entityCount, entityCount, actual, false);
        assertArrayEquals(expected, actual, "AoS");
        Arrays.fill(actual, -1L);
        scan.run(queries, queryCount, soa, entityCount, entityCount, actual, true);
        assertArrayEquals(expected, actual, "SoA");
        Arrays.fill(actual, -1L);
        scan.run(queries, queryCount, strided, entityCount, stride, actual, true);
        assertArrayEquals(expected, actual, "strided SoA");
    }

    @FunctionalInterface
    private interface Scan {
        void run(double[] queries, int queryCount, double[] entities, int entityCount,
                 int stride, long[] visibility, boolean soa);
    }
}
