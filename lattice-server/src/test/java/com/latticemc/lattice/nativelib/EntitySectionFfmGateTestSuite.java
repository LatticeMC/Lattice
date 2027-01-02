package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import com.latticemc.lattice.nativelib.EntitySectionProductionBenchmark.Fixture;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.AbortableIterationConsumer.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/**
 * Exercises the real section selector and entity getters with the benchmark fixture.
 * Only native capability and the scan boundary are mocked; the scan uses the Java SoA kernel.
 * This suite proves routing and replay semantics, not native execution or performance.
 */
class EntitySectionFfmGateTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void onlyExact256WithStride256AdmitsFfmWhileJniKeepsItsThreshold() throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                for (int count : new int[] {255, 256, 257, 512}) {
                    Fixture fixture = fixture(count, false);
                    assertShape(fixture, count, count <= 256 ? 256 : 512, false);
                    for (int phase : new int[] {0, 1}) {
                        for (boolean limited : new boolean[] {false, true}) {
                            for (boolean prefix : new boolean[] {false, true}) {
                                assertQuery(scan, backend, fixture, phase, false, limited, Integer.MAX_VALUE, prefix);
                            }
                        }
                    }
                    fixture.reportRoute(backend.available, backend.ffm);
                    assertEquals(backend.available && (!backend.ffm || count == 256),
                        EntitySectionProductionBenchmark.read(section(fixture), "aabbs") != null);
                }
            }
        }
    }

    @Test
    void jniStartsAt32While31AndFfmKeepJavaForAllListShapes() throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                for (int count : new int[] {31, 32}) {
                    Fixture fixture = fixture(count, false);
                    Object section = section(fixture);
                    assertEquals(count, (int) EntitySectionProductionBenchmark.read(section, "size"));
                    assertEquals(32, ((Object[]) EntitySectionProductionBenchmark.read(section, "storage")).length);
                    assertNull(EntitySectionProductionBenchmark.read(section, "spatialAabbs"));
                    assertFalse((boolean) EntitySectionProductionBenchmark.read(section, "spatialAabbRejected"));
                    assertQueryMatrix(scan, backend, fixture);
                    assertEquals(backend == Backend.JNI && count == 32,
                        EntitySectionProductionBenchmark.read(section, "aabbs") != null);
                }
            }
        }
    }

    @Test
    void abortableConsumerKeepsJniThresholdAndFfmJavaReplayEvenWithAnExistingPlane()
        throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                for (int count : new int[] {31, 32, 255, 256, 257, 512}) {
                    Fixture fixture = fixture(count, false);
                    if (backend == Backend.FFM && count == 256) {
                        assertNotNull(EntitySectionProductionBenchmark.read(section(fixture), "aabbs"));
                    }
                    assertAbortableMatrix(scan, backend, fixture);
                }
            }
        }
    }

    @Test
    void abortableConsumerPrefersSpatialIndexAndPreservesOrderedAbortTrace()
        throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                for (int count : new int[] {255, 256, 257}) {
                    Fixture fixture = fixture(count, true);
                    assertShape(fixture, count, count <= 256 ? 256 : 512, true);
                    assertNull(EntitySectionProductionBenchmark.read(section(fixture), "aabbs"));
                    assertAbortableMatrix(scan, backend, fixture);
                    assertSpatialAbortableRoute(scan, backend, fixture);
                    assertNull(EntitySectionProductionBenchmark.read(section(fixture), "aabbs"));
                }
            }
        }
    }

    @Test
    void removing257thEntityKeepsStride512AndDoesNotReopenFfm() throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                Fixture fixture = fixture(257, false);
                Entity removed = fixture.entities[256];
                assertTrue(fixture.slice.removeEntity(removed, 0));
                assertShape(fixture, 256, 512, false);
                for (int phase : new int[] {0, 1}) {
                    // The fixture oracle retains construction order; tail removal preserves that order.
                    List<Entity> expected = new ArrayList<>();
                    fixture.reference(phase, null, false, Integer.MAX_VALUE, expected);
                    assertTrue(expected.remove(removed));
                    for (boolean limited : new boolean[] {false, true}) {
                        scan.clearInvocations();
                        assertFalse(fixture.query(phase, null, limited, Integer.MAX_VALUE, false));
                        assertOrder(expected, fixture.into, backend + " removed tail phase=" + phase);
                        verifyScans(scan, backend == Backend.JNI ? 1 : 0, 256, 512);
                    }
                }
                assertEquals(backend == Backend.JNI,
                    EntitySectionProductionBenchmark.read(section(fixture), "aabbs") != null);
            }
        }
    }

    @Test
    void predicateAndFiniteCapKeepJavaEarlyExitEvenWithAnExistingFfmPlane() throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                Fixture fixture = fixture(256, false);
                if (backend.available) {
                    assertNotNull(EntitySectionProductionBenchmark.read(section(fixture), "aabbs"));
                }
                assertQueryMatrix(scan, backend, fixture);
            }
        }
    }

    @Test
    void spatialIndexWinsBeforeNativeForAllQueryShapes() throws ReflectiveOperationException {
        for (Backend backend : Backend.values()) {
            try (var scan = mockScan(backend)) {
                for (int count : new int[] {255, 256, 257}) {
                    Fixture fixture = fixture(count, true);
                    assertShape(fixture, count, count <= 256 ? 256 : 512, true);
                    assertNull(EntitySectionProductionBenchmark.read(section(fixture), "aabbs"));
                    assertQueryMatrix(scan, backend, fixture);
                    fixture.reportRoute(backend.available, backend.ffm);
                    assertNull(EntitySectionProductionBenchmark.read(section(fixture), "aabbs"));
                }
            }
        }
    }

    private static void assertQueryMatrix(MockedStatic<NativeAabbQuery> scan, Backend backend, Fixture fixture)
        throws ReflectiveOperationException {
        for (int phase : new int[] {0, 1}) {
            for (boolean filtered : new boolean[] {false, true}) {
                for (boolean limited : new boolean[] {false, true}) {
                    for (int cap : limited ? new int[] {1, 8, Integer.MAX_VALUE} : new int[] {Integer.MAX_VALUE}) {
                        for (boolean prefix : new boolean[] {false, true}) {
                            assertQuery(scan, backend, fixture, phase, filtered, limited, cap, prefix);
                        }
                    }
                }
            }
        }
    }

    private static void assertQuery(MockedStatic<NativeAabbQuery> scan, Backend backend, Fixture fixture,
                                    int phase, boolean filtered, boolean limited, int cap, boolean prefix)
        throws ReflectiveOperationException {
        List<Entity> expected = new ArrayList<>();
        if (prefix) expected.add(fixture.entities[0]);
        List<Integer> expectedCalls = new ArrayList<>();
        List<Integer> actualCalls = new ArrayList<>();
        Predicate<Entity> referencePredicate = filtered ? entity -> {
            expectedCalls.add(entity.getId());
            return (entity.getId() & 3) != 0;
        } : null;
        Predicate<Entity> productionPredicate = filtered ? entity -> {
            actualCalls.add(entity.getId());
            return (entity.getId() & 3) != 0;
        } : null;
        boolean expectedCap = fixture.reference(phase, referencePredicate, limited, cap, expected);
        scan.clearInvocations();
        boolean actualCap = fixture.query(phase, productionPredicate, limited, cap, prefix);
        String context = backend + " " + fixture.name() + " phase=" + phase + " filtered=" + filtered
            + " limited=" + limited + " cap=" + cap + " prefix=" + prefix;
        assertEquals(expectedCap, actualCap, context + " cap");
        assertEquals(expectedCalls, actualCalls, context + " predicate trace");
        assertOrder(expected, fixture.into, context);
        Object section = section(fixture);
        int count = (int) EntitySectionProductionBenchmark.read(section, "size");
        int stride = ((Object[]) EntitySectionProductionBenchmark.read(section, "storage")).length;
        boolean admitted = !fixture.indexed && count >= 32 && backend.available
            && (!backend.ffm || (!filtered && cap == Integer.MAX_VALUE && count == 256 && stride == 256));
        verifyScans(scan, admitted ? 1 : 0, count, stride);
    }

    private static void assertAbortableMatrix(MockedStatic<NativeAabbQuery> scan, Backend backend, Fixture fixture)
        throws ReflectiveOperationException {
        for (int phase : new int[] {0, 1}) {
            fixture.update(phase);
            for (boolean filtered : new boolean[] {false, true}) {
                for (int abortAfter : new int[] {1, 2, 8, Integer.MAX_VALUE}) {
                    assertAbortableQuery(scan, backend, fixture, phase, filtered, abortAfter);
                }
            }
        }
    }

    private static void assertAbortableQuery(MockedStatic<NativeAabbQuery> scan, Backend backend, Fixture fixture,
                                            int phase, boolean filtered, int abortAfter)
        throws ReflectiveOperationException {
        assertAbortableQuery(scan, backend, fixture, phase, filtered, abortAfter, fixture.entities);
    }

    private static void assertSpatialAbortableRoute(MockedStatic<NativeAabbQuery> scan, Backend backend, Fixture fixture)
        throws ReflectiveOperationException {
        fixture.reset();
        fixture.queries[0] = new AABB(.125, 1.125, .125, 1.5, 1.5, .375);
        Entity moved = fixture.entities[2];
        moved.setBoundingBox(new AABB(1.1875, 1.25, .1875, 1.3125, 1.375, .3125));
        // All other hits occupy cell (0, 1, 0); the moved hit occupies (1, 1, 0).
        // The index visits that cell last, whereas the linear loop sees this entity second.
        List<Entity> spatialOrder = new ArrayList<>();
        for (Entity entity : fixture.entities) {
            if (entity != moved) spatialOrder.add(entity);
        }
        spatialOrder.add(moved);
        for (boolean filtered : new boolean[] {false, true}) {
            for (int abortAfter : new int[] {2, Integer.MAX_VALUE}) {
                assertAbortableQuery(scan, backend, fixture, 0, filtered, abortAfter,
                    spatialOrder.toArray(Entity[]::new));
            }
        }
    }

    private static void assertAbortableQuery(MockedStatic<NativeAabbQuery> scan, Backend backend, Fixture fixture,
                                            int phase, boolean filtered, int abortAfter, Entity[] expectedTraversal)
        throws ReflectiveOperationException {
        List<Entity> expected = new ArrayList<>();
        List<Entity> actual = new ArrayList<>();
        List<String> expectedTrace = new ArrayList<>();
        List<String> actualTrace = new ArrayList<>();
        boolean expectedAborted = false;
        // Independent traversal interleaves predicate and consumer events, stopping at the exact abort.
        for (Entity entity : expectedTraversal) {
            if (entity == fixture.entities[0] || !entity.getBoundingBox().intersects(fixture.queries[phase])) continue;
            if (filtered) {
                expectedTrace.add("predicate:" + entity.getId());
                if ((entity.getId() & 3) == 0) continue;
            }
            expected.add(entity);
            expectedAborted = expected.size() >= abortAfter;
            expectedTrace.add("consumer:" + entity.getId() + ":"
                + (expectedAborted ? Continuation.ABORT : Continuation.CONTINUE));
            if (expectedAborted) break;
        }
        Predicate<Entity> predicate = filtered ? entity -> {
            actualTrace.add("predicate:" + entity.getId());
            return (entity.getId() & 3) != 0;
        } : null;
        scan.clearInvocations();
        boolean actualAborted = fixture.slice.forEachEntity(
            fixture.entities[0], fixture.queries[phase], predicate, entity -> {
                actual.add(entity);
                Continuation result = actual.size() >= abortAfter ? Continuation.ABORT : Continuation.CONTINUE;
                actualTrace.add("consumer:" + entity.getId() + ":" + result);
                return result;
            });
        String context = backend + " " + fixture.name() + " abortable phase=" + phase
            + " filtered=" + filtered + " abortAfter=" + abortAfter;
        assertEquals(expectedAborted, actualAborted, context + " aborted");
        assertEquals(expectedTrace, actualTrace, context + " predicate/consumer trace");
        assertOrder(expected, actual, context);
        Object section = section(fixture);
        int count = (int) EntitySectionProductionBenchmark.read(section, "size");
        int stride = ((Object[]) EntitySectionProductionBenchmark.read(section, "storage")).length;
        verifyScans(scan, !fixture.indexed && backend == Backend.JNI && count >= 32 ? 1 : 0, count, stride);
    }

    private static void verifyScans(MockedStatic<NativeAabbQuery> scan, int calls, int count, int stride) {
        scan.verify(() -> NativeAabbQuery.scanSoaStrided(
            any(double[].class), anyInt(), any(double[].class), anyInt(), anyInt(), any(long[].class)), times(calls));
        if (calls != 0) {
            scan.verify(() -> NativeAabbQuery.scanSoaStrided(
                any(double[].class), eq(1), any(double[].class), eq(count), eq(stride), any(long[].class)), times(calls));
        }
    }

    private static MockedStatic<NativeAabbQuery> mockScan(Backend backend) {
        MockedStatic<NativeAabbQuery> scan = mockStatic(NativeAabbQuery.class);
        scan.when(NativeAabbQuery::isAvailable).thenReturn(backend.available);
        scan.when(NativeAabbQuery::hasFfmBackend).thenReturn(backend.ffm);
        scan.when(() -> NativeAabbQuery.rowLongs(anyInt())).thenCallRealMethod();
        scan.when(() -> NativeAabbQuery.javaScanSoa(
            any(double[].class), anyInt(), any(double[].class), anyInt(), anyInt(), any(long[].class)))
            .thenCallRealMethod();
        scan.when(() -> NativeAabbQuery.scanSoaStrided(
            any(double[].class), anyInt(), any(double[].class), anyInt(), anyInt(), any(long[].class)))
            .thenAnswer(call -> {
                NativeAabbQuery.javaScanSoa(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                    call.getArgument(3), call.getArgument(4), call.getArgument(5));
                return null;
            });
        return scan;
    }

    private static Fixture fixture(int count, boolean indexed) throws ReflectiveOperationException {
        return new Fixture(EntitySectionProductionBenchmark.allocator(), count, indexed);
    }

    private static Object section(Fixture fixture) throws ReflectiveOperationException {
        Object collection = EntitySectionProductionBenchmark.read(fixture.slice, "allEntities");
        return ((Object[]) EntitySectionProductionBenchmark.read(collection, "entitiesBySection"))[0];
    }

    private static void assertShape(Fixture fixture, int count, int stride, boolean indexed)
        throws ReflectiveOperationException {
        Object section = section(fixture);
        assertEquals(count, (int) EntitySectionProductionBenchmark.read(section, "size"));
        assertEquals(stride, ((Object[]) EntitySectionProductionBenchmark.read(section, "storage")).length);
        assertEquals(indexed, EntitySectionProductionBenchmark.read(section, "spatialAabbs") != null,
            "Production spatial index must remain enabled");
        assertEquals(!indexed, (boolean) EntitySectionProductionBenchmark.read(section, "spatialAabbRejected"));
    }

    private static void assertOrder(List<Entity> expected, List<Entity> actual, String context) {
        assertEquals(expected.size(), actual.size(), context + " size");
        for (int i = 0; i < expected.size(); ++i) {
            assertSame(expected.get(i), actual.get(i), context + " index=" + i);
        }
    }

    private enum Backend {
        JAVA(false, false),
        JNI(true, false),
        FFM(true, true);

        final boolean available;
        final boolean ffm;

        Backend(boolean available, boolean ffm) {
            this.available = available;
            this.ffm = ffm;
        }
    }
}
