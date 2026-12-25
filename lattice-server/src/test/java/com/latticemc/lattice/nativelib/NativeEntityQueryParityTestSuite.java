package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class NativeEntityQueryParityTestSuite {
    @Test
    void ffmGateRequiresMeasuredSortedFullResultShape() {
        assertFalse(NativeEntityQuery.preferFfm(511, true, 0, 511));
        assertTrue(NativeEntityQuery.preferFfm(512, true, 0, 512));
        assertTrue(NativeEntityQuery.preferFfm(512, true, 512, 512));
        assertTrue(NativeEntityQuery.preferFfm(1024, true, 2048, 1024));
        assertFalse(NativeEntityQuery.preferFfm(1025, true, 0, 1025));
        assertFalse(NativeEntityQuery.preferFfm(512, false, 0, 512));
        assertFalse(NativeEntityQuery.preferFfm(512, true, 1, 512));
        assertFalse(NativeEntityQuery.preferFfm(512, true, 511, 512));
        assertFalse(NativeEntityQuery.preferFfm(512, true, 0, 511));
        assertFalse(NativeEntityQuery.preferFfm(512, true, 0, 768));
    }

    @Test
    void automaticEntryPointsDistinguishFfmJavaAndJni() {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        int[] calls = new int[2];
        boolean[] available = {true};
        RuntimeException failure = new IllegalStateException("test FFM failure");
        boolean[] fail = {false};
        var foreign = Mockito.mock(NativeEntityQuery.ForeignQuery.class, invocation -> {
            if (invocation.getMethod().getName().equals("isAvailable")) return true;
            ++calls[0];
            if (fail[0]) throw failure;
            return 0;
        });
        try (MockedStatic<NativeEntityQuery> ignored = Mockito.mockStatic(NativeEntityQuery.class, invocation -> {
            return switch (invocation.getMethod().getName()) {
                case "availableForeignQuery" -> available[0] ? foreign : null;
                case "javaQueryCounted" -> {
                    ++calls[1];
                    yield invocation.callRealMethod();
                }
                default -> invocation.callRealMethod();
            };
        })) {
            for (int count : new int[] {511, 512, 1024, 1025}) {
                Object[] args = scratchArgs(count);
                boolean eligible = count == 512 || count == 1024;
                Arrays.fill(calls, 0);
                assertEquals(eligible ? 0 : count, queryAutomaticInto(args, count));
                assertArrayEquals(eligible ? new int[] {1, 0} : new int[] {0, 1}, calls);
                Arrays.fill(calls, 0);
                assertEquals(eligible ? 0 : count, queryAutomatic(args).length);
                assertArrayEquals(eligible ? new int[] {1, 0} : new int[] {0, 1}, calls);
            }

            Object[] args = scratchArgs(768);
            for (int outputCapacity : new int[] {512, 768}) {
                resetScratchOutputs(args, outputCapacity, true);
                Arrays.fill(calls, 0);
                assertEquals(outputCapacity == 512 ? 0 : 512, queryAutomaticInto(args, 512));
                assertArrayEquals(outputCapacity == 512 ? new int[] {1, 0} : new int[] {0, 1}, calls);
                double[] distances = (double[]) args[21];
                assertEquals(-12345.5, distances[outputCapacity * 2]);
                if (outputCapacity == 768) {
                    assertEquals(511.0, distances[outputCapacity]);
                    assertEquals(0.0, distances[outputCapacity + 511]);
                    assertEquals(-12345.5, distances[outputCapacity + 512]);
                }
            }
            resetScratchOutputs(args, 512, true);
            args[15] = false;
            assertJavaRoute(args, calls, 512);
            args[15] = true;
            args[16] = 511;
            assertJavaRoute(args, calls, 511);
            args[16] = 0;
            resetScratchOutputs(args, 512, true);
            args[12] = args[20];
            assertJavaRoute(args, calls, 0);
            args[12] = null;
            args[21] = args[8];
            assertJavaRoute(args, calls, 512);

            resetScratchOutputs(args, 512, true);
            Arrays.fill(calls, 0);
            fail[0] = true;
            assertSame(failure, assertThrows(IllegalStateException.class, () -> queryAutomaticInto(args, 512)));
            assertArrayEquals(new int[] {1, 0}, calls);

            available[0] = false;
            Arrays.fill(calls, 0);
            assertEquals(512, queryAutomaticInto(args, 512));
            assertEquals(768, queryAutomatic(args).length);
            assertArrayEquals(new int[] {0, 0}, calls, "the real JNI library handles both calls");
        }
    }

    private static void assertJavaRoute(Object[] args, int[] calls, int expected) {
        Arrays.fill(calls, 0);
        assertEquals(expected, queryAutomaticInto(args, 512));
        assertArrayEquals(new int[] {0, 1}, calls);
    }

    private static int queryAutomaticInto(Object[] args, int count) {
        return NativeEntityQuery.queryInto(0, 0, 0, 10, 10, 10,
                (int[]) args[6], (int[]) args[7], (double[]) args[8], (double[]) args[9],
                (boolean[]) args[10], (boolean[]) args[11], count, (int[]) args[12],
                NativeEntityQuery.PredicateKind.NONE, -1, (boolean) args[15], (int) args[16],
                0, 0, 0, (int[]) args[20], (double[]) args[21]);
    }

    private static int[] queryAutomatic(Object[] args) {
        return NativeEntityQuery.query(0, 0, 0, 10, 10, 10,
                (int[]) args[6], (int[]) args[7], (double[]) args[8], (double[]) args[9],
                (boolean[]) args[10], (boolean[]) args[11], (int[]) args[12],
                NativeEntityQuery.PredicateKind.NONE, -1, (boolean) args[15], (int) args[16], 0, 0, 0);
    }

    @Test
    void countedQueryIgnoresStaleRowsAndPreservesDuplicateMatchesAndPredicates() {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        CountedBackend[] backends = availableCountedBackends();
        int[] ids = {7, 9, 9, 10, 11, 12, 13};
        int[] types = new int[ids.length];
        double[] positions = {0, 0, 0, 2, 0, 0, -2, 0, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0, 0, 0, 0};
        double[] boxes = new double[ids.length * 6];
        boolean[] alive = {true, true, true, false, true, true, true};
        boolean[] spectator = {false, false, false, false, true, false, false};
        var kind = NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC;
        int[] output = new int[8];
        double[] distances = new double[16];
        for (int count : new int[] {6, 2, 1, 0}) {
            int[] expected = switch (count) {
                case 6 -> new int[] {9, 9, 12};
                case 2 -> new int[] {9};
                default -> new int[0];
            };
            for (CountedBackend backend : backends) {
                Arrays.fill(output, -1);
                assertEquals(expected.length, backend.query(0, 0, 0, 0, 0, 0,
                        ids, types, positions, boxes, alive, spectator, count, null, kind.ordinal(), 7, true, 0,
                        0, 0, 0, output, distances));
                assertArrayEquals(expected, Arrays.copyOf(output, expected.length));
                assertEquals(-1, output[expected.length]);
            }
            try (MockedStatic<LatticeNative> unavailable = Mockito.mockStatic(LatticeNative.class)) {
                Arrays.fill(output, -1);
                assertEquals(expected.length, NativeEntityQuery.queryInto(0, 0, 0, 0, 0, 0,
                        ids, types, positions, boxes, alive, spectator, count, null, kind, 7, true, 0,
                        0, 0, 0, output, distances));
                assertArrayEquals(expected, Arrays.copyOf(output, expected.length));
                assertEquals(-1, output[expected.length]);
            }
        }
    }

    @Test
    void countedBackendsPreserveAliasedColumnsAndOutputTails() throws Exception {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        Object[] javaUnsorted = allowedTypeAliasArgs();
        Object[] javaSorted = positionAliasArgs();
        assertEquals(3, invokeQuery(false, javaUnsorted));
        assertEquals(3, invokeQuery(false, javaSorted));
        assertArrayEquals(new int[] {7, 42, 31, 5}, (int[]) javaUnsorted[20]);
        assertArrayEquals(new int[] {33, 22, 11, -1, -1}, (int[]) javaSorted[20]);
        assertArrayEquals(new double[] {1, 1, 9, 1, 0, 2, 1, 0, 0, 90, 91, 92}, (double[]) javaSorted[21]);

        for (CountedBackend backend : availableCountedBackends()) {
            Object[] unsorted = allowedTypeAliasArgs();
            Object[] sorted = positionAliasArgs();
            assertEquals(3, replayCounted(backend, unsorted, 3));
            assertEquals(3, replayCounted(backend, sorted, 3));
            assertArrayEquals((int[]) javaUnsorted[20], (int[]) unsorted[20]);
            assertArrayEquals((int[]) javaSorted[20], (int[]) sorted[20]);
            assertArrayEquals((double[]) javaSorted[21], (double[]) sorted[21]);
        }
    }

    @Test
    void forcedCountedBackendsDistinguishUnavailableFromEmptyAndMalformed() {
        Object[] args = contractArgs(true, 0, 4);
        try (MockedStatic<LatticeNative> unavailable = Mockito.mockStatic(LatticeNative.class)) {
            assertEquals(-1, replayCounted(NativeEntityQuery::queryJniCounted, args, 3));
            assertEquals(-1, replayCounted(NativeEntityQuery::queryFfmCounted, args, 3));
        }
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        for (CountedBackend backend : availableCountedBackends()) {
            assertEquals(0, replayCounted(backend, args, 0));
            assertThrows(IllegalArgumentException.class, () -> replayCounted(backend, args, -1));
            assertThrows(IllegalArgumentException.class, () -> replayCounted(backend, args, 4));
            Object[] shortDistances = args.clone();
            shortDistances[21] = new double[7];
            assertThrows(IllegalArgumentException.class, () -> replayCounted(backend, shortDistances, 3));
            assertArrayEquals(new int[] {-1, -1, -1, -1}, (int[]) args[20]);
            assertArrayEquals(new double[] {-1, -1, -1, -1, -1, -1, -1, -1}, (double[]) args[21]);
        }
    }

    @Test
    void actualFfmScratchHandlesLargeSmallLargeAndCapacityBoundary() throws Exception {
        requireFfmBackend();
        Object[] args = scratchArgs(643);
        int generation = 0;
        // With no aliases or allowed types, sorted capacity=count needs 102*count bytes:
        // 642 fits in 64 KiB; 643 requires the confined overflow allocation.
        for (int count : new int[] {643, 7, 642, 643, 642}) {
            for (boolean sorted : new boolean[] {true, false}) {
                for (int max : new int[] {1, 16, 17, 0}) {
                    updateScratchInputs(args, ++generation);
                    args[15] = sorted;
                    args[16] = max;
                    resetScratchOutputs(args, count, true);
                    String context = "count=" + count + ", sorted=" + sorted + ", max=" + max;
                    assertFfmMatchesJava(args, count, context, null);
                    if (!sorted) {
                        resetScratchOutputs(args, count, false);
                        assertFfmMatchesJava(args, count, context + ", null distances", null);
                    }
                }
            }
        }
        assertFfmMatchesJava(allowedTypeAliasArgs(), 3, "allowed/output alias after overflow", null);
        assertFfmMatchesJava(positionAliasArgs(), 3, "positions/distances alias after overflow", null);
        args[15] = true;
        args[16] = 0;
        resetScratchOutputs(args, 643, true);
        assertFfmMatchesJava(args, 643, "overflow after aliases", null);
    }

    @Test
    void actualFfmScratchReadsUpdatedReusableColumns() throws Exception {
        requireFfmBackend();
        Object[] args = scratchArgs(643);
        int[] allowed = {0, 1};
        args[12] = allowed;
        for (int generation = 1; generation <= 8; ++generation) {
            updateScratchInputs(args, generation);
            allowed[0] = generation % 3;
            allowed[1] = (generation + 1) % 3;
            args[15] = generation % 2 == 0;
            args[16] = new int[] {1, 16, 17, 0}[(generation - 1) % 4];
            resetScratchOutputs(args, 643, true);
            assertFfmMatchesJava(args, generation % 2 == 0 ? 643 : 642,
                    "updated reusable columns, generation=" + generation, null);
        }
    }

    @Test
    void actualFfmScratchIsIsolatedAcrossConcurrentThreads() throws Exception {
        requireFfmBackend();
        int workers = 4;
        CyclicBarrier barrier = new CyclicBarrier(workers);
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        Future<?>[] futures = new Future<?>[workers];
        try {
            for (int worker = 0; worker < workers; ++worker) {
                int workerId = worker;
                futures[worker] = executor.submit(() -> {
                    Object[] args = scratchArgs(643);
                    for (int round = 0; round < 32; ++round) {
                        int count = new int[] {643, 7, 642, 643}[round % 4];
                        updateScratchInputs(args, 100 * (workerId + 1) + round);
                        args[15] = round % 2 == 0;
                        args[16] = new int[] {1, 16, 17, 0}[(round / 2) % 4];
                        resetScratchOutputs(args, count, true);
                        assertFfmMatchesJava(args, count, "worker=" + workerId + ", round=" + round, barrier);
                    }
                    return null;
                });
            }
            for (Future<?> future : futures) future.get(60, TimeUnit.SECONDS);
        } finally {
            for (Future<?> future : futures) if (future != null) future.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "FFM query workers did not terminate");
        }
    }

    @Test
    void unsortedLimitIsIndependentOfOutputCapacity() throws Exception {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        for (int max : new int[] {0, 1, 2, 8}) {
            int expected = max == 1 ? 1 : max == 2 ? 2 : 3;
            for (boolean nativePath : new boolean[] {false, true}) {
                Object[] args = contractArgs(false, max, 4);
                assertEquals(expected, invokeQuery(nativePath, args));
                int[] ids = (int[]) args[20];
                double[] distances = (double[]) args[21];
                assertArrayEquals(Arrays.copyOf(new int[] {11, 22, 33}, expected), Arrays.copyOf(ids, expected));
                for (int i = 0; i < expected; ++i) assertEquals(0.0, distances[i]);
                for (int i = expected; i < ids.length; ++i) {
                    assertEquals(-1, ids[i]);
                    assertEquals(-1.0, distances[i]);
                }
            }
        }
    }

    @Test
    void zeroCapacityAndCapacityBelowLimitAreSafe() throws Exception {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        for (boolean nativePath : new boolean[] {false, true}) {
            for (boolean sorted : new boolean[] {false, true}) {
                assertEquals(0, invokeQuery(nativePath, contractArgs(sorted, 0, 0)));
                Object[] args = contractArgs(sorted, 8, 1);
                assertEquals(1, invokeQuery(nativePath, args));
                assertEquals(sorted ? 22 : 11, ((int[]) args[20])[0]);
            }
        }
    }

    @Test
    void malformedArraysFailBeforeWritingOutputInEitherPath() throws Exception {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        for (boolean nativePath : new boolean[] {false, true}) {
            for (int slot : new int[] {6, 7, 8, 9, 10, 11, 20, 21}) {
                Object[] args = contractArgs(true, 1, 4);
                int[] output = (int[]) args[20];
                args[slot] = null;
                assertThrows(IllegalArgumentException.class, () -> invokeQuery(nativePath, args), "null slot=" + slot);
                assertArrayEquals(new int[] {-1, -1, -1, -1}, output);
            }
            for (int slot : new int[] {7, 8, 9, 10, 11, 21}) {
                Object[] args = contractArgs(true, 1, 4);
                args[slot] = switch (slot) {
                    case 7 -> new int[2];
                    case 8 -> new double[8];
                    case 9 -> new double[17];
                    case 10, 11 -> new boolean[2];
                    default -> new double[7];
                };
                assertThrows(IllegalArgumentException.class, () -> invokeQuery(nativePath, args), "short slot=" + slot);
                assertArrayEquals(new int[] {-1, -1, -1, -1}, (int[]) args[20]);
            }
            Object[] args = contractArgs(false, -1, 4);
            assertThrows(IllegalArgumentException.class, () -> invokeQuery(nativePath, args));
            assertArrayEquals(new int[] {-1, -1, -1, -1}, (int[]) args[20]);
            Object[] optional = contractArgs(false, 1, 4);
            optional[21] = null;
            assertEquals(1, invokeQuery(nativePath, optional));
            Object[] shortOptional = contractArgs(false, 1, 4);
            shortOptional[21] = new double[3];
            assertThrows(IllegalArgumentException.class, () -> invokeQuery(nativePath, shortOptional));
        }
    }

    @Test
    void fullQueryAllowsPostFilteringBeyondTopOneAndOwnsItsResult() {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        var snapshots = new NativeEntityQuery.EntitySnapshot[3];
        for (int i = 0; i < 3; ++i) snapshots[i] = new NativeEntityQuery.EntitySnapshot(
                i + 1, 1, i + 1, 0, 0, 0, 0, 0, 1, 1, 1, true, false);
        int[] topOne = NativeEntityQuery.query(0, 0, 0, 10, 10, 10, snapshots, null,
                NativeEntityQuery.PredicateKind.NONE, -1, true, 1, 0, 0, 0);
        assertEquals(0, Arrays.stream(topOne).filter(id -> id == 3).count());
        int[] all = NativeEntityQuery.queryAll(0, 0, 0, 10, 10, 10, snapshots, null,
                NativeEntityQuery.PredicateKind.NONE, -1, true, 0, 0, 0);
        assertEquals(3, Arrays.stream(all).filter(id -> id == 3).findFirst().orElseThrow());
        NativeEntityQuery.queryAll(0, 0, 0, 10, 10, 10, snapshots, null,
                NativeEntityQuery.PredicateKind.NONE, -1, true, 9, 0, 0);
        assertArrayEquals(new int[] {1, 2, 3}, all);
    }

    @Test
    void publicColumnEntryMatchesJavaNativeAndOwnsItsResult() throws Exception {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        for (int max : new int[] {0, 1, 2, 8}) {
            Object[] args = contractArgs(true, max, 4);
            int[] ids = (int[]) args[6];
            int[] types = (int[]) args[7];
            double[] positions = (double[]) args[8];
            double[] boxes = (double[]) args[9];
            boolean[] alive = (boolean[]) args[10];
            boolean[] spectator = (boolean[]) args[11];
            NativeEntityQuery.PredicateKind predicate = (NativeEntityQuery.PredicateKind) args[13];
            int[] allowed = (int[]) args[12];

            int[] expected = new int[ids.length];
            double[] expectedDistances = new double[expected.length * 2];
            int expectedCount = NativeEntityQuery.javaQuery(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    ids, types, positions, boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], max,
                    (double) args[17], (double) args[18], (double) args[19],
                    expected, expectedDistances);

            int[] first = NativeEntityQuery.query(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    ids, types, positions, boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], max,
                    (double) args[17], (double) args[18], (double) args[19]);
            assertArrayEquals(Arrays.copyOf(expected, expectedCount), first);

            int[] second = NativeEntityQuery.query(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    ids, types, positions, boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], max,
                    (double) args[17], (double) args[18], (double) args[19]);
            assertNotSame(first, second);
            if (second.length != 0) second[0] = -999;
            assertArrayEquals(Arrays.copyOf(expected, expectedCount), first);

            int[] beforeIds = ids.clone();
            double[] beforePositions = positions.clone();
            assertThrows(IllegalArgumentException.class, () -> NativeEntityQuery.query(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    null, types, positions, boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], max,
                    (double) args[17], (double) args[18], (double) args[19]));
            assertThrows(IllegalArgumentException.class, () -> NativeEntityQuery.query(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    ids, new int[ids.length - 1], positions, boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], max,
                    (double) args[17], (double) args[18], (double) args[19]));
            assertThrows(IllegalArgumentException.class, () -> NativeEntityQuery.query(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    ids, types, new double[positions.length - 1], boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], max,
                    (double) args[17], (double) args[18], (double) args[19]));
            assertThrows(IllegalArgumentException.class, () -> NativeEntityQuery.query(
                    (double) args[0], (double) args[1], (double) args[2],
                    (double) args[3], (double) args[4], (double) args[5],
                    ids, types, positions, boxes, alive, spectator, allowed, predicate,
                    (int) args[14], (boolean) args[15], -1,
                    (double) args[17], (double) args[18], (double) args[19]));
            assertArrayEquals(beforeIds, ids);
            assertArrayEquals(beforePositions, positions);
        }
    }

    private static Object[] contractArgs(boolean sorted, int max, int capacity) {
        int[] output = new int[capacity];
        double[] distances = new double[capacity * (sorted ? 2 : 1)];
        Arrays.fill(output, -1);
        Arrays.fill(distances, -1.0);
        return new Object[] {0., 0., 0., 10., 10., 10.,
                new int[] {11, 22, 33}, new int[] {1, 1, 1},
                new double[] {3, 0, 0, 1, 0, 0, 2, 0, 0}, new double[18],
                new boolean[] {true, true, true}, new boolean[3], null,
                NativeEntityQuery.PredicateKind.NONE, -1, sorted, max,
                0., 0., 0., output, distances};
    }

    private static Object[] allowedTypeAliasArgs() {
        Object[] args = contractArgs(false, 0, 4);
        args[6] = new int[] {7, 42, 31};
        args[7] = new int[] {5, 7, 7};
        args[12] = args[20] = new int[] {5, 5, 5, 5};
        args[21] = null;
        return args;
    }

    private static Object[] positionAliasArgs() {
        Object[] args = contractArgs(true, 0, 5);
        args[8] = args[21] = new double[] {3, 0, 0, 1, 0, 4, 2, 0, 0, 90, 91, 92};
        args[11] = args[10];
        args[13] = NativeEntityQuery.PredicateKind.IS_ALIVE;
        return args;
    }

    private static CountedBackend[] availableCountedBackends() {
        return hasFfmBackend()
                ? new CountedBackend[] {NativeEntityQuery::queryJniCounted, NativeEntityQuery::queryFfmCounted}
                : new CountedBackend[] {NativeEntityQuery::queryJniCounted};
    }

    private static void requireFfmBackend() {
        assumeTrue(hasFfmBackend(), "entity query FFM is not enabled in this test configuration");
    }

    private static boolean hasFfmBackend() {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        int count = replayCounted(NativeEntityQuery::queryFfmCounted, contractArgs(false, 0, 3), 3);
        if (count == -1 && !Boolean.getBoolean("lattice.test.requireEntityQueryFfm")) return false;
        assertEquals(3, count, "expected a working entity query FFM backend");
        return true;
    }

    private static Object[] scratchArgs(int capacity) {
        Object[] args = contractArgs(true, 0, capacity);
        args[6] = new int[capacity];
        args[7] = new int[capacity];
        args[8] = new double[capacity * 3];
        args[9] = new double[capacity * 6];
        args[10] = new boolean[capacity];
        args[11] = new boolean[capacity];
        args[13] = NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC;
        return args;
    }

    private static void updateScratchInputs(Object[] args, int generation) {
        int[] ids = (int[]) args[6], types = (int[]) args[7];
        double[] positions = (double[]) args[8], boxes = (double[]) args[9];
        boolean[] alive = (boolean[]) args[10], spectator = (boolean[]) args[11];
        for (int i = 0; i < ids.length; ++i) {
            ids[i] = generation * 10000 + i * 7 + 1;
            types[i] = (i + generation) % 3;
            positions[i * 3] = (i + generation) % 19 - 9;
            positions[i * 3 + 1] = (i / 19 + generation) % 7 - 3;
            positions[i * 3 + 2] = i % 5 - 2;
            double box = (i + generation) % 11 == 0 ? 20 : 0;
            Arrays.fill(boxes, i * 6, i * 6 + 6, box);
            alive[i] = (i + generation) % 7 != 0;
            spectator[i] = (i + generation) % 13 == 0;
        }
        args[14] = ids[generation % ids.length];
        args[17] = (double) (generation % 3);
        args[18] = (double) (generation % 2);
        args[19] = 0.;
    }

    private static void resetScratchOutputs(Object[] args, int capacity, boolean distances) {
        int[] output = new int[capacity];
        Arrays.fill(output, -1000000007);
        args[20] = output;
        if (distances) {
            double[] outputDistances = new double[capacity * 2 + 3];
            Arrays.fill(outputDistances, -12345.5);
            args[21] = outputDistances;
        } else {
            args[21] = null;
        }
    }

    private static Object[] copyQueryArgs(Object[] args) {
        Object[] copy = args.clone();
        IdentityHashMap<Object, Object> arrays = new IdentityHashMap<>();
        for (int i = 0; i < args.length; ++i) {
            if (args[i] instanceof int[] || args[i] instanceof double[] || args[i] instanceof boolean[]) {
                copy[i] = arrays.computeIfAbsent(args[i], array -> {
                    if (array instanceof int[] values) return values.clone();
                    if (array instanceof double[] values) return values.clone();
                    return ((boolean[]) array).clone();
                });
            }
        }
        return copy;
    }

    private static void assertFfmMatchesJava(Object[] args, int count, String context, CyclicBarrier barrier)
            throws Exception {
        Object[] expected = copyQueryArgs(args);
        Method javaCounted = Arrays.stream(NativeEntityQuery.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("javaQueryCounted")).findFirst().orElseThrow();
        javaCounted.setAccessible(true);
        Object[] callArgs = new Object[expected.length + 1];
        System.arraycopy(expected, 0, callArgs, 0, 12);
        callArgs[12] = count;
        System.arraycopy(expected, 12, callArgs, 13, expected.length - 12);
        int expectedCount = (int) javaCounted.invoke(null, callArgs);
        if (barrier != null) barrier.await(30, TimeUnit.SECONDS);
        assertEquals(expectedCount, replayCounted(NativeEntityQuery::queryFfmCounted, args, count), context);
        // Whole-array comparisons include both ordinal and distance tails, and input immutability.
        for (int i = 0; i < args.length; ++i) {
            String message = context + ", slot=" + i;
            if (expected[i] instanceof int[] values) assertArrayEquals(values, (int[]) args[i], message);
            else if (expected[i] instanceof double[] values) assertArrayEquals(values, (double[]) args[i], message);
            else if (expected[i] instanceof boolean[] values) assertArrayEquals(values, (boolean[]) args[i], message);
        }
    }

    private static int replayCounted(CountedBackend backend, Object[] args, int count) {
        return backend.query((double) args[0], (double) args[1], (double) args[2],
                (double) args[3], (double) args[4], (double) args[5],
                (int[]) args[6], (int[]) args[7], (double[]) args[8], (double[]) args[9],
                (boolean[]) args[10], (boolean[]) args[11], count, (int[]) args[12],
                ((NativeEntityQuery.PredicateKind) args[13]).ordinal(), (int) args[14], (boolean) args[15],
                (int) args[16], (double) args[17], (double) args[18], (double) args[19],
                (int[]) args[20], (double[]) args[21]);
    }

    @FunctionalInterface
    private interface CountedBackend {
        int query(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                  int[] ids, int[] types, double[] positions, double[] boxes,
                  boolean[] alive, boolean[] spectator, int count, int[] allowed,
                  int predicate, int excluded, boolean sort, int max, double x, double y, double z,
                  int[] outputIds, double[] outputDistances);
    }

    @Test
    void publicColumnsUseJavaFallbackWithoutMutatingInputsOrSharingResults() {
        try (MockedStatic<LatticeNative> nativeLibrary = Mockito.mockStatic(LatticeNative.class)) {
            nativeLibrary.when(LatticeNative::isLoaded).thenReturn(false);
            for (boolean sorted : new boolean[] {false, true}) {
                int[] ids = {11, 22, 33, 44, 55};
                int[] types = {1, 1, 1, 2, 1};
                double[] positions = {3, 0, 0, 1, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0};
                double[] boxes = new double[30];
                boolean[] alive = {true, true, true, true, false};
                boolean[] spectator = new boolean[5];
                int[] allowed = {1};
                int[] allExpected = sorted ? new int[] {22, 33, 11} : new int[] {11, 22, 33};
                int[] beforeIds = ids.clone(), beforeTypes = types.clone(), beforeAllowed = allowed.clone();
                double[] beforePositions = positions.clone(), beforeBoxes = boxes.clone();
                boolean[] beforeAlive = alive.clone(), beforeSpectator = spectator.clone();
                for (int max : new int[] {0, 1, 2, 8}) {
                    int[] expected = Arrays.copyOf(allExpected, max == 0 ? 3 : Math.min(max, 3));
                    int[] first = NativeEntityQuery.query(0, 0, 0, 10, 10, 10,
                            ids, types, positions, boxes, alive, spectator, allowed,
                            NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC,
                            -1, sorted, max, 0, 0, 0);
                    int[] second = NativeEntityQuery.query(0, 0, 0, 10, 10, 10,
                            ids, types, positions, boxes, alive, spectator, allowed,
                            NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC,
                            -1, sorted, max, 0, 0, 0);
                    assertArrayEquals(expected, first);
                    assertArrayEquals(expected, second);
                    assertNotSame(first, second);
                    second[0] = -999;
                    assertArrayEquals(expected, first);
                }
                int[] all = NativeEntityQuery.queryAll(0, 0, 0, 10, 10, 10,
                        ids, types, positions, boxes, alive, spectator, allowed,
                        NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC,
                        -1, sorted, 0, 0, 0);
                assertArrayEquals(allExpected, all);
                assertArrayEquals(beforeIds, ids);
                assertArrayEquals(beforeTypes, types);
                assertArrayEquals(beforeAllowed, allowed);
                assertArrayEquals(beforePositions, positions);
                assertArrayEquals(beforeBoxes, boxes);
                assertArrayEquals(beforeAlive, alive);
                assertArrayEquals(beforeSpectator, spectator);
            }
            nativeLibrary.verify(() -> LatticeNative.logFallbackOnce(
                    "entity_query", "native entity query unavailable"), Mockito.atLeastOnce());
        }
    }

    private static int invokeQuery(boolean nativePath, Object[] args) throws Exception {
        String name = nativePath ? "nativeQuery" : "javaQuery";
        Method method = Arrays.stream(NativeEntityQuery.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
        method.setAccessible(true);
        Object[] callArgs = args.clone();
        if (nativePath) callArgs[13] = ((NativeEntityQuery.PredicateKind) args[13]).ordinal();
        try {
            return (int) method.invoke(null, callArgs);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
    }

    @Test
    void actualBackendsMatchJavaOrderedSelectionIncludingNaN() throws Exception {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        boolean testFfm = hasFfmBackend();
        Method nativeQuery = Arrays.stream(NativeEntityQuery.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("nativeQuery")).findFirst().orElseThrow();
        nativeQuery.setAccessible(true);
        Random random = new Random(20261003);
        double[] values = {0, -0.0, 1, -1, 3, 1e200, Double.POSITIVE_INFINITY, Double.NaN};
        int[] allowed = {-1, Integer.MIN_VALUE, 2, 2, Integer.MAX_VALUE};
        for (int trial = 0; trial < 500; ++trial) {
            int n = 1 + random.nextInt(128), capacity = 1 + random.nextInt(n + 5);
            int[] ids = new int[n], types = new int[n];
            double[] positions = new double[n * 3], boxes = new double[n * 6];
            boolean[] alive = new boolean[n], spectator = new boolean[n];
            for (int i = 0; i < n; ++i) {
                ids[i] = i * 7 + 1; types[i] = allowed[random.nextInt(allowed.length)];
                positions[i * 3] = trial % 3 == 0 ? values[random.nextInt(values.length)] : random.nextInt(16);
                alive[i] = random.nextBoolean(); spectator[i] = random.nextBoolean();
            }
            int[] actual = new int[capacity], expected = new int[capacity];
            double[] ad = new double[capacity * 2], ed = new double[capacity * 2];
            NativeEntityQuery.PredicateKind predicate = NativeEntityQuery.PredicateKind.values()[trial % 5];
            int max = trial % 5 == 0 ? 0 : 1 + random.nextInt(n + 5);
            int[] filter = trial % 3 == 0 ? allowed : null;
            boolean sort = trial % 7 != 0;
            int want = NativeEntityQuery.javaQuery(0, 0, 0, 10, 10, 10,
                    ids, types, positions, boxes, alive, spectator, filter, predicate, ids[0], sort, max,
                    0, 0, 0, expected, ed);
            int[] beforeIds = ids.clone(), beforeTypes = types.clone(), beforeAllowed = allowed.clone();
            double[] beforePositions = positions.clone(), beforeBoxes = boxes.clone();
            boolean[] beforeAlive = alive.clone(), beforeSpectator = spectator.clone();
            int got = (int) nativeQuery.invoke(null, 0., 0., 0., 10., 10., 10.,
                    ids, types, positions, boxes, alive, spectator, filter, predicate.ordinal(), ids[0], sort, max,
                    0., 0., 0., actual, ad);
            assertEquals(want, got, "trial=" + trial);
            assertArrayEquals(Arrays.copyOf(expected, want), Arrays.copyOf(actual, got));
            if (sort) for (int i = 0; i < got; ++i) {
                assertEquals(Double.doubleToLongBits(ed[i]), Double.doubleToLongBits(ad[i]));
                assertEquals(ed[capacity + i], ad[capacity + i]);
            }
            if (testFfm) {
                Arrays.fill(actual, 0);
                Arrays.fill(ad, 0.0);
                assertEquals(want, NativeEntityQuery.queryFfmCounted(0, 0, 0, 10, 10, 10,
                        ids, types, positions, boxes, alive, spectator, n, filter, predicate.ordinal(), ids[0], sort, max,
                        0, 0, 0, actual, ad), "FFM trial=" + trial);
                assertArrayEquals(expected, actual, "FFM trial=" + trial);
                assertArrayEquals(ed, ad, "FFM trial=" + trial);
            }
            assertArrayEquals(beforeIds, ids); assertArrayEquals(beforeTypes, types); assertArrayEquals(beforeAllowed, allowed);
            assertArrayEquals(beforePositions, positions); assertArrayEquals(beforeBoxes, boxes);
            assertArrayEquals(beforeAlive, alive); assertArrayEquals(beforeSpectator, spectator);
        }
    }

    @Test
    void reverseSnapshotTiesRetainFirstThenNextCandidate() {
        assertTrue(NativeEntityQuery.isAvailable(), LatticeNative.failureReason());
        // GoalQuerySupport 逆序构造 snapshot；平距时较后 ordinal 对应原列表较前实体。
        var snapshots = new NativeEntityQuery.EntitySnapshot[3];
        for (int i = 0; i < 3; ++i) snapshots[i] = new NativeEntityQuery.EntitySnapshot(
                30 - i * 10, 1, 1, 0, 0, 0, 0, 0, 1, 1, 1, true, false);
        int[] result = NativeEntityQuery.query(0, 0, 0, 2, 2, 2, snapshots, null,
                NativeEntityQuery.PredicateKind.IS_ALIVE, -1, true, 3, 0, 0, 0);
        assertArrayEquals(new int[] {10, 20, 30}, result);
        assertEquals(20, Arrays.stream(result).filter(id -> id != 10).findFirst().orElseThrow());
    }
}
