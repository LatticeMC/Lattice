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

class NativeEntityVisibilityParityTestSuite {
    private static final long STALE = -1L;

    @Test
    void jniAndPublicDispatchMatchJava() {
        assertTrue(NativeEntityVisibility.isAvailable(), LatticeNative.failureReason());
        assertParity(NativeEntityVisibility::nativeScanVisibility);
        assertParity(NativeEntityVisibility::scan);
    }

    @Test
    void ffmMatchesJavaForCriticalAndOrdinaryScans() {
        assumeTrue(Runtime.version().feature() >= 25, "FFM implementation requires Java 25");
        assumeTrue(!Boolean.getBoolean("lattice.disableEntityFfm"), "entity FFM disabled");
        assertTrue(NativeEntityVisibility.isAvailable(), LatticeNative.failureReason());
        assertParity((entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility) ->
                assertTrue(NativeEntityVisibility.tryFfmScan(
                        entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility),
                        "lattice_visibility_scan_v1 unavailable"));
    }

    @Test
    void jniRemainsAvailableWhenFfmIsDisabled() {
        assumeTrue(Runtime.version().feature() < 25 || Boolean.getBoolean("lattice.disableEntityFfm"));
        assertTrue(NativeEntityVisibility.isAvailable(), LatticeNative.failureReason());
        ScanInput input = tracker(16);
        long[] output = input.newVisibility();
        assertFalse(input.tryFfmScan(output));
        assertArrayEquals(input.newVisibility(), output);
        assertParity(NativeEntityVisibility::scan, input);
    }

    @Test
    void javaFallbackKeepsTrackerOrderAndIgnoresSpareCapacity() {
        ScanInput input = tracker(67);
        long[] expected = {Long.MIN_VALUE | 3L, 5L, STALE, STALE};
        long[] output = input.newVisibility();
        input.scan(NativeEntityVisibility::javaScan, output);
        assertArrayEquals(expected, output);

        try (var unavailable = mockStatic(LatticeNative.class)) {
            Arrays.fill(output, STALE);
            unavailable.when(LatticeNative::isLoaded).thenReturn(false);
            assertFalse(input.tryFfmScan(output));
            assertArrayEquals(input.newVisibility(), output);
            input.scan(NativeEntityVisibility::scan, output);
            assertArrayEquals(expected, output);
        }
    }

    @Test
    void invalidNativeInputsFailBeforeWritingOutput() {
        double[] xyz = {0, 0, 0};
        double[] ranges = {1};
        long[] visibility = {STALE};
        try (var loaded = mockStatic(LatticeNative.class)) {
            loaded.when(LatticeNative::isLoaded).thenReturn(true);
            assertRejected(new ScanInput(null, null, 0, null, 0), null, "null visibility");
            assertRejected(new ScanInput(null, null, -1, null, 0), visibility, "negative count");
            assertRejected(new ScanInput(null, null, 0, null, -1), visibility, "negative count");
            assertRejected(new ScanInput(xyz, ranges, 1, new double[65 * 3], 65), visibility,
                    "visibility array too short");
            assertRejected(new ScanInput(xyz, ranges, 1 << 26, xyz, 4096), visibility,
                    "visibility array too short");
            assertRejected(new ScanInput(null, ranges, 1, xyz, 1), visibility,
                    "lattice entity-vis: null entity arrays");
            assertRejected(new ScanInput(xyz, new double[0], 1, xyz, 1), visibility,
                    "lattice entity-vis: entity arrays too short");
            assertRejected(new ScanInput(new double[2], ranges, 1, xyz, 1), visibility,
                    "lattice entity-vis: entity arrays too short");
            assertRejected(new ScanInput(xyz, ranges, 1, null, 1), visibility,
                    "lattice entity-vis: null player array");
            assertRejected(new ScanInput(xyz, ranges, 1, new double[2], 1), visibility,
                    "lattice entity-vis: player array too short");
            assertRejected(new ScanInput(null, null, 0, xyz, 1 << 30), visibility,
                    "lattice entity-vis: player array too short");
        }
    }

    private static void assertRejected(ScanInput input, long[] output, String message) {
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> input.scan(NativeEntityVisibility::scan, output)).getMessage());
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> input.scan(NativeEntityVisibility::tryFfmScan, output)).getMessage());
        if (output != null) assertArrayEquals(new long[] {STALE}, output);
    }

    private static void assertParity(Scan scan) {
        for (int players : new int[] {1, 7, 8, 16, 63, 64, 65, 67}) {
            assertParity(scan, tracker(players));
        }
        assertParity(scan, matrix(128)); // 64 * 128 == 8192 comparisons
        assertParity(scan, matrix(129)); // ordinary FFM and a SIMD tail
        assertParity(scan, new ScanInput(null, null, 0, null, 0));
        assertParity(scan, new ScanInput(null, null, 0, new double[3], 1));
        assertParity(scan, new ScanInput(new double[3], new double[1], 1, null, 0));
    }

    private static void assertParity(Scan scan, ScanInput input) {
        long[] expected = input.newVisibility();
        long[] actual = input.newVisibility();
        input.scan(NativeEntityVisibility::javaScan, expected);
        input.scan(scan, actual);
        assertArrayEquals(expected, actual, input.entityCount + " x " + input.playerCount);
    }

    private static ScanInput tracker(int playerCount) {
        double[] players = new double[68 * 3];
        for (int i = 0; i < players.length; i += 3) {
            players[i] = 6;
        }
        players[0] = 3;
        players[2] = 4;
        players[3] = Math.nextDown(5.0);
        players[6] = Math.nextUp(5.0);
        players[63 * 3] = -5;
        players[64 * 3] = 5;
        players[66 * 3] = 2;
        players[67 * 3] = 0;
        return new ScanInput(new double[6], new double[] {25, 0}, 1, players, playerCount);
    }

    private static ScanInput matrix(int playerCount) {
        int entityCount = 64;
        double[] entities = new double[(entityCount + 1) * 3];
        double[] ranges = new double[entityCount + 1];
        ranges[0] = 1;
        ranges[1] = Math.nextDown(1.0);
        ranges[2] = Double.POSITIVE_INFINITY;
        ranges[3] = -0.0;
        ranges[4] = Double.NaN;
        ranges[5] = -1;
        ranges[6] = Double.POSITIVE_INFINITY;
        entities[6 * 3] = Double.POSITIVE_INFINITY;
        for (int i = 7; i < entityCount; ++i) {
            entities[i * 3] = i - 32;
            entities[i * 3 + 1] = i % 5 - 2;
            entities[i * 3 + 2] = i % 13 - 6;
            int range = i % 20;
            ranges[i] = range * range;
        }

        double[] players = new double[(playerCount + 1) * 3];
        for (int j = 0; j < playerCount; ++j) {
            players[j * 3] = j % 31 - 15;
            players[j * 3 + 1] = j % 17 - 8;
            players[j * 3 + 2] = j % 7 - 3;
        }
        // The first position reaches exactly 1.0 only with left-to-right summation.
        double tiny = 0x1.2p-27;
        double[] edges = {
                1, tiny, tiny,
                Math.nextUp(1.0), 0, 0,
                Math.nextDown(1.0), 0, 0,
                -0.0, 0, 0,
                Double.MAX_VALUE, 0, 0,
                Double.POSITIVE_INFINITY, 0, 0,
                Double.NaN, 0, 0,
                Double.MIN_VALUE, 0, -0.0
        };
        System.arraycopy(edges, 0, players, 0, edges.length);
        System.arraycopy(edges, 0, players, (playerCount - 1) * 3, 3);
        return new ScanInput(entities, ranges, entityCount, players, playerCount);
    }

    @FunctionalInterface
    private interface Scan {
        void scan(double[] entityXyz, double[] entityRangeSq, int entityCount,
                  double[] playerXyz, int playerCount, long[] visibility);
    }

    private record ScanInput(double[] entityXyz, double[] entityRangeSq, int entityCount,
                             double[] playerXyz, int playerCount) {
        long[] newVisibility() {
            long[] visibility = new long[entityCount * NativeEntityVisibility.rowLongs(playerCount) + 2];
            Arrays.fill(visibility, STALE);
            return visibility;
        }

        void scan(Scan scan, long[] visibility) {
            scan.scan(entityXyz, entityRangeSq, entityCount, playerXyz, playerCount, visibility);
        }

        boolean tryFfmScan(long[] visibility) {
            return NativeEntityVisibility.tryFfmScan(entityXyz, entityRangeSq, entityCount,
                    playerXyz, playerCount, visibility);
        }
    }
}
