package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OptionalCriticalEntityFfmTestSuite {
    private static final String CSR = "lattice_brain_evaluate_csr_v1";
    private static final String PACKED = "lattice_brain_evaluate_packed_v1";
    private static final String VISIBILITY = "lattice_visibility_scan_v1";
    private static final String AABB = "lattice_aabb_scan_v1";
    private static final String LOS_SINGLE = "lattice_los_check_single_v1";
    private static final String LOS_BATCH = "lattice_los_check_batch_v1";
    private static final long RESULT = 0x5a5a5a5a5a5a5a5aL;
    private static final long TAIL = 101;

    @BeforeAll
    static void requireForeignApi() {
        assumeTrue(Runtime.version().feature() >= 25);
    }

    @Test
    void brainRetainsBothNormalCallsWhenCriticalIsUnsupportedOrMissing() throws ReflectiveOperationException {
        for (CriticalMode mode : List.of(CriticalMode.UNSUPPORTED, CriticalMode.MISSING)) {
            Fixture fixture = new Fixture(mode);
            NativeBrainEligibility.ForeignEvaluator backend =
                    (NativeBrainEligibility.ForeignEvaluator) fixture.create("BrainEligibilityFfm");
            assertTrue(backend.hasCsr());
            assertTrue(backend.hasPacked());
            exerciseBrain(backend);
            assertEquals(List.of(new Call(CSR, false), new Call(PACKED, false)), fixture.calls);
            assertEquals(List.of(new Call(CSR, false), new Call(PACKED, false),
                    new Call(CSR, true), new Call(PACKED, true)), fixture.lookups);
        }
    }

    @Test
    void brainCriticalCapabilitiesAreIndependent() throws ReflectiveOperationException {
        for (String unsupported : List.of(CSR, PACKED)) {
            Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
            fixture.overrides.put(unsupported, CriticalMode.UNSUPPORTED);
            NativeBrainEligibility.ForeignEvaluator backend =
                    (NativeBrainEligibility.ForeignEvaluator) fixture.create("BrainEligibilityFfm");
            exerciseBrain(backend);
            assertEquals(List.of(new Call(CSR, !CSR.equals(unsupported)),
                    new Call(PACKED, !PACKED.equals(unsupported))), fixture.calls);
        }
    }

    @Test
    void visibilityUsesNormalCallAndCopiesResultsWithoutCritical() throws ReflectiveOperationException {
        for (CriticalMode mode : List.of(CriticalMode.UNSUPPORTED, CriticalMode.MISSING)) {
            Fixture fixture = new Fixture(mode);
            NativeEntityVisibility.ForeignScan backend =
                    (NativeEntityVisibility.ForeignScan) fixture.create("VisibilityFfm");
            assertTrue(backend.isAvailable());
            exerciseVisibility(backend, 1);
            exerciseVisibility(backend, 257);
            assertEquals(List.of(new Call(VISIBILITY, false), new Call(VISIBILITY, false)), fixture.calls);
            assertEquals(List.of(new Call(VISIBILITY, false), new Call(VISIBILITY, true)), fixture.lookups);
        }
    }

    @Test
    void visibilityKeepsSupportedCriticalCallWithinItsWorkLimit() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
        NativeEntityVisibility.ForeignScan backend =
                (NativeEntityVisibility.ForeignScan) fixture.create("VisibilityFfm");
        exerciseVisibility(backend, 1);
        exerciseVisibility(backend, 256);
        exerciseVisibility(backend, 257);
        assertEquals(List.of(new Call(VISIBILITY, true), new Call(VISIBILITY, true),
                new Call(VISIBILITY, false)), fixture.calls);
    }

    @Test
    void aabbUsesNormalCallAndCopiesResultsWithoutCritical() throws ReflectiveOperationException {
        for (CriticalMode mode : List.of(CriticalMode.UNSUPPORTED, CriticalMode.MISSING)) {
            Fixture fixture = new Fixture(mode);
            NativeAabbQuery.ForeignScan backend =
                    (NativeAabbQuery.ForeignScan) fixture.create("AabbFfm");
            assertTrue(backend.isAvailable());
            exerciseAabb(backend, 1, 256);
            exerciseAabb(backend, 1, 257);
            assertEquals(List.of(new Call(AABB, false), new Call(AABB, false)), fixture.calls);
            assertEquals(List.of(new Call(AABB, false), new Call(AABB, true)), fixture.lookups);
        }
    }

    @Test
    void aabbKeepsSupportedCriticalCallWithinItsExistingGate() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
        NativeAabbQuery.ForeignScan backend =
                (NativeAabbQuery.ForeignScan) fixture.create("AabbFfm");
        exerciseAabb(backend, 1, 256);
        exerciseAabb(backend, 1, 257);
        exerciseAabb(backend, 2, 256);
        assertEquals(List.of(new Call(AABB, true), new Call(AABB, false),
                new Call(AABB, false)), fixture.calls);
    }

    @Test
    void losRetainsNormalSingleAndIndependentBatchWithoutCritical() throws ReflectiveOperationException {
        for (CriticalMode mode : List.of(CriticalMode.UNSUPPORTED, CriticalMode.MISSING)) {
            Fixture fixture = new Fixture(mode);
            NativeLineOfSight.ForeignLos backend =
                    (NativeLineOfSight.ForeignLos) fixture.create("LineOfSightFfm");
            assertTrue(backend.hasSingle());
            assertTrue(backend.hasBatch());
            exerciseLosSingle(backend, 32);
            exerciseLosSingle(backend, 33);
            exerciseLosBatch(backend);
            assertEquals(List.of(new Call(LOS_SINGLE, false), new Call(LOS_SINGLE, false),
                    new Call(LOS_BATCH, false)), fixture.calls);
            assertEquals(List.of(new Call(LOS_SINGLE, false), new Call(LOS_SINGLE, true),
                    new Call(LOS_BATCH, false)), fixture.lookups);
        }
    }

    @Test
    void losKeepsSupportedCriticalCallWithinItsExistingGate() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
        NativeLineOfSight.ForeignLos backend =
                (NativeLineOfSight.ForeignLos) fixture.create("LineOfSightFfm");
        exerciseLosSingle(backend, 32);
        exerciseLosSingle(backend, 33);
        exerciseLosBatch(backend);
        assertEquals(List.of(new Call(LOS_SINGLE, true), new Call(LOS_SINGLE, false),
                new Call(LOS_BATCH, false)), fixture.calls);
    }

    @Test
    void losBatchRemainsAvailableWhenNormalSingleIsMissing() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
        fixture.missingNormals.add(LOS_SINGLE);
        NativeLineOfSight.ForeignLos backend =
                (NativeLineOfSight.ForeignLos) fixture.create("LineOfSightFfm");
        assertFalse(backend.hasSingle());
        assertTrue(backend.hasBatch());
        exerciseLosBatch(backend);
        assertEquals(List.of(new Call(LOS_BATCH, false)), fixture.calls);
        assertEquals(List.of(new Call(LOS_SINGLE, false), new Call(LOS_BATCH, false)), fixture.lookups);
    }

    @Test
    void missingNormalSymbolsSkipCriticalResolution() throws ReflectiveOperationException {
        Fixture brainFixture = new Fixture(CriticalMode.SUPPORTED);
        brainFixture.missingNormal = true;
        NativeBrainEligibility.ForeignEvaluator brain =
                (NativeBrainEligibility.ForeignEvaluator) brainFixture.create("BrainEligibilityFfm");
        assertFalse(brain.hasCsr());
        assertFalse(brain.hasPacked());
        assertEquals(List.of(new Call(CSR, false), new Call(PACKED, false)), brainFixture.lookups);

        Fixture visibilityFixture = new Fixture(CriticalMode.SUPPORTED);
        visibilityFixture.missingNormal = true;
        NativeEntityVisibility.ForeignScan visibility =
                (NativeEntityVisibility.ForeignScan) visibilityFixture.create("VisibilityFfm");
        assertFalse(visibility.isAvailable());
        long[] output = {TAIL};
        assertFalse(visibility.scan(new double[3], new double[1], 1, new double[3], 1, output, 1));
        assertArrayEquals(new long[] {TAIL}, output);
        assertEquals(List.of(new Call(VISIBILITY, false)), visibilityFixture.lookups);

        Fixture aabbFixture = new Fixture(CriticalMode.SUPPORTED);
        aabbFixture.missingNormal = true;
        NativeAabbQuery.ForeignScan aabb =
                (NativeAabbQuery.ForeignScan) aabbFixture.create("AabbFfm");
        assertFalse(aabb.isAvailable());
        assertFalse(aabb.tryScan(new double[6], 1, new double[6], 1, 1, output, true, 1));
        assertArrayEquals(new long[] {TAIL}, output);
        assertEquals(List.of(new Call(AABB, false)), aabbFixture.lookups);

        Fixture losFixture = new Fixture(CriticalMode.SUPPORTED);
        losFixture.missingNormal = true;
        NativeLineOfSight.ForeignLos los =
                (NativeLineOfSight.ForeignLos) losFixture.create("LineOfSightFfm");
        assertFalse(los.hasSingle());
        assertFalse(los.hasBatch());
        assertEquals(List.of(new Call(LOS_SINGLE, false), new Call(LOS_BATCH, false)), losFixture.lookups);
    }

    @Test
    void unrelatedCriticalFailuresAndUnsupportedNormalCallsPropagate() {
        for (String module : List.of("BrainEligibilityFfm", "VisibilityFfm", "AabbFfm", "LineOfSightFfm")) {
            for (Throwable failure : List.of(new IllegalStateException("critical resolver failed"),
                    new LinkageError("critical linkage failed"))) {
                Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
                fixture.criticalFailure = failure;
                InvocationTargetException thrown =
                        assertThrows(InvocationTargetException.class, () -> fixture.create(module));
                assertSame(failure, thrown.getCause());
            }
            Fixture fixture = new Fixture(CriticalMode.SUPPORTED);
            fixture.normalFailure = new UnsupportedOperationException("normal resolver failed");
            InvocationTargetException thrown =
                    assertThrows(InvocationTargetException.class, () -> fixture.create(module));
            assertSame(fixture.normalFailure, thrown.getCause());
        }
    }

    private static void exerciseBrain(NativeBrainEligibility.ForeignEvaluator backend) {
        NativeBrainEligibility.Batch batch = new NativeBrainEligibility.Batch(
                1, 1, new long[] {1}, new long[] {1}, new int[] {0},
                new int[] {0, 1}, new int[] {0}, new byte[] {NativeBrainEligibility.VALUE_PRESENT});
        long[] csrOutput = {0, TAIL};
        backend.evaluateCsr(batch, csrOutput);
        assertArrayEquals(new long[] {RESULT, TAIL}, csrOutput);
        long[] packedOutput = {0, TAIL};
        backend.evaluatePacked(NativeBrainEligibility.pack(batch), packedOutput);
        assertArrayEquals(new long[] {RESULT, TAIL}, packedOutput);
    }

    private static void exerciseVisibility(NativeEntityVisibility.ForeignScan backend, int players) {
        int needed = NativeEntityVisibility.rowLongs(players);
        long[] output = new long[needed + 1];
        output[needed] = TAIL;
        assertTrue(backend.scan(new double[3], new double[] {1}, 1,
                new double[3 * players], players, output, needed));
        long[] expected = new long[needed + 1];
        expected[0] = RESULT;
        expected[needed] = TAIL;
        assertArrayEquals(expected, output);
    }

    private static void exerciseAabb(NativeAabbQuery.ForeignScan backend, int queries, int entities) {
        int needed = queries * NativeAabbQuery.rowLongs(entities);
        int stride = entities + 3;
        long[] output = new long[needed + 1];
        output[needed] = TAIL;
        assertTrue(backend.tryScan(new double[6 * queries], queries, new double[6 * stride],
                entities, stride, output, true, needed));
        long[] expected = new long[needed + 1];
        expected[0] = RESULT;
        expected[needed] = TAIL;
        assertArrayEquals(expected, output);
    }

    private static void exerciseLosSingle(NativeLineOfSight.ForeignLos backend, int visits) {
        int sizeX = visits - 3;
        var mask = new NativeLineOfSight.SolidMask(new byte[sizeX], 0, 0, 0, sizeX, 1, 1);
        assertEquals(visits, NativeLineOfSight.maxMaskVisits(mask));
        assertTrue(backend.checkSingle(0.5, 0.5, 0.5, sizeX - 0.5, 0.5, 0.5,
                mask, mask.data().length));
    }

    private static void exerciseLosBatch(NativeLineOfSight.ForeignLos backend) {
        var mask = new NativeLineOfSight.SolidMask(new byte[2], 0, 0, 0, 2, 1, 1);
        double[] from = {0.25, 0.5, 0.75};
        double[] to = {1.25, 1.5, 1.75};
        boolean[] output = {false, true, false};
        backend.checkBatch(from, from, from, to, to, to, mask, mask.data().length, output);
        assertArrayEquals(new boolean[] {true, false, true}, output);
    }

    private enum CriticalMode {
        SUPPORTED, UNSUPPORTED, MISSING
    }

    private record Call(String symbol, boolean critical) {}

    // Reflection keeps this test source compilable on the Java 21 baseline.
    private static final class Fixture {
        private final CriticalMode mode;
        private final Map<String, CriticalMode> overrides = new HashMap<>();
        private final List<Call> lookups = new ArrayList<>();
        private final List<Call> calls = new ArrayList<>();
        private final List<String> missingNormals = new ArrayList<>();
        private boolean missingNormal;
        private Throwable normalFailure;
        private Throwable criticalFailure;

        private Fixture(CriticalMode mode) {
            this.mode = mode;
        }

        private Object create(String module) throws ReflectiveOperationException {
            String name = "com.latticemc.lattice.nativelib." + module;
            Class<?> backend = Class.forName(name);
            Class<?> resolverType = Class.forName(name + "$Resolver");
            Object resolver = Proxy.newProxyInstance(resolverType.getClassLoader(),
                    new Class<?>[] {resolverType}, (proxy, method, arguments) -> {
                        String symbol = (String) arguments[0];
                        boolean critical = ((Object[]) arguments[2]).length != 0;
                        lookups.add(new Call(symbol, critical));
                        if (!critical) {
                            if (normalFailure != null) throw normalFailure;
                            if (missingNormal || missingNormals.contains(symbol)) return null;
                        } else {
                            if (criticalFailure != null) throw criticalFailure;
                            switch (overrides.getOrDefault(symbol, mode)) {
                                case UNSUPPORTED -> throw new UnsupportedOperationException("critical unavailable");
                                case MISSING -> {
                                    return null;
                                }
                                case SUPPORTED -> {}
                            }
                        }
                        Class<?> descriptorType = Class.forName("java.lang.foreign.FunctionDescriptor");
                        MethodType callType = (MethodType) descriptorType.getMethod("toMethodType").invoke(arguments[1]);
                        MethodHandle callback = MethodHandles.lookup().findVirtual(Fixture.class, "invoke",
                                MethodType.methodType(Object.class, String.class, boolean.class, Object[].class))
                                .bindTo(this);
                        return MethodHandles.insertArguments(callback, 0, symbol, critical)
                                .asCollector(Object[].class, callType.parameterCount()).asType(callType);
                    });
            return backend.getDeclaredConstructor(resolverType).newInstance(resolver);
        }

        private Object invoke(String symbol, boolean critical, Object[] arguments) throws ReflectiveOperationException {
            calls.add(new Call(symbol, critical));
            Class<?> segmentType = Class.forName("java.lang.foreign.MemorySegment");
            for (Object argument : arguments) {
                if (segmentType.isInstance(argument)) {
                    assertEquals(!critical, (boolean) segmentType.getMethod("isNative").invoke(argument),
                            symbol + " must use native copies only for a normal downcall");
                }
            }
            if (LOS_SINGLE.equals(symbol)) return (byte) 1;
            Object output = arguments[AABB.equals(symbol) ? 5 : arguments.length - 1];
            if (LOS_BATCH.equals(symbol)) {
                int count = (int) arguments[1];
                for (int i = 0; i < count; ++i) {
                    Object element = segmentType.getMethod("asSlice", long.class, long.class)
                            .invoke(output, (long) i, 1L);
                    segmentType.getMethod("fill", byte.class).invoke(element, (byte) ((i & 1) == 0 ? 1 : 0));
                }
                return null;
            }
            if (AABB.equals(symbol)) {
                int words = (int) arguments[1] * NativeAabbQuery.rowLongs((int) arguments[3]);
                Object activeOutput = segmentType.getMethod("asSlice", long.class, long.class)
                        .invoke(output, 0L, (long) words * Long.BYTES);
                segmentType.getMethod("fill", byte.class).invoke(activeOutput, (byte) 0);
            }
            Object word = segmentType.getMethod("asSlice", long.class, long.class)
                    .invoke(output, 0L, (long) Long.BYTES);
            segmentType.getMethod("fill", byte.class).invoke(word, (byte) 0x5a);
            return null;
        }
    }
}
