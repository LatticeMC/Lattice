package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.latticemc.lattice.nativelib.NativeApproachTargetSampler.PreferredDistanceSampler;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

@EnabledForJreRange(min = JRE.JAVA_25)
class NativeTargetSamplersFfmParityTestSuite {
    private static final double[] ORIGIN = {0, 0, 0};
    private static SpatialSamplers[] spatial;
    private static NativeWaterTargetSampler.WaterSampler water;

    @BeforeAll
    static void requireRealLibraryAndAllFfmSymbols() {
        assertTrue(Runtime.version().feature() >= 25, "Target sampler FFM requires Java 25");
        assertTrue(LatticeNative.isEntityFfmAllowed(), "Entity FFM must be enabled with native access");
        LatticeNative.ensureLoaded();
        assertTrue(LatticeNative.isLoaded(), LatticeNative::failureReason);
        var foreign = NativeApproachTargetSampler.foreignSamplers();
        assertNotNull(foreign, "TargetSamplersFfm implementation unavailable");
        assertNotNull(foreign.approach(), "Missing lattice_approach_target_v1");
        assertNotNull(foreign.flee(), "Missing lattice_flee_target_v1");
        assertNotNull(foreign.home(), "Missing lattice_home_target_v1");
        water = foreign.water();
        assertNotNull(water, "Missing lattice_water_target_v1");
        spatial = new SpatialSamplers[] {
                new SpatialSamplers("approach",
                        NativeApproachTargetSampler::javaSampleApproachTarget,
                        NativeApproachTargetSampler::nativeSampleApproachTarget,
                        foreign.approach(), NativeApproachTargetSampler::sampleApproachTarget),
                new SpatialSamplers("home",
                        NativeHomeTargetSampler::javaSampleHomeTarget,
                        NativeHomeTargetSampler::nativeSampleHomeTarget,
                        foreign.home(), NativeHomeTargetSampler::sampleHomeTarget),
                new SpatialSamplers("flee",
                        (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                                NativeFleeTargetSampler.javaSampleFleeTarget(
                                        xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance),
                        (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                                NativeFleeTargetSampler.nativeSampleFleeTarget(
                                        xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance),
                        (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                                foreign.flee().sample(xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance),
                        (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                                NativeFleeTargetSampler.sampleFleeTarget(
                                        xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance))
        };
    }

    @Test
    void emptyPrefixesAndNoEligibleCandidatesReturnMinusOne() {
        checkSpatial(null, 0, null, 0, ORIGIN, ORIGIN, 0, 0.25, -1);
        checkSpatial(new double[0], 0, new double[0], 0, ORIGIN, ORIGIN, 0, 0.25, -1);
        checkSpatial(new double[] {1, 2, 3}, 0, new double[] {-10, -10, -10, 10, 10, 10},
                1, ORIGIN, ORIGIN, 0, 0.25, -1);
        checkSpatial(new double[] {0, 0, 0, 2, 0, 0}, 2,
                new double[] {-10, -10, -10, 10, 10, 10}, 1, ORIGIN, ORIGIN, 0, 0.25, -1);
        for (boolean prefer : new boolean[] {false, true}) {
            checkWater(null, null, 0, ORIGIN, prefer, -1);
            checkWater(new double[0], new boolean[0], 0, ORIGIN, prefer, -1);
            checkWater(new double[] {0, 0, 0}, new boolean[] {true}, 0, ORIGIN, prefer, -1);
            checkWater(new double[] {Double.NaN, 0, 0, 0, Double.NaN, 0},
                    new boolean[] {false, true}, 2, ORIGIN, prefer, -1);
        }
    }

    @Test
    void equalScoresKeepFirstIndexAndCollisionIncludesTouchingFaces() {
        double[] ties = {1, 2, 3, 1, 2, 3, 1, 2, 3};
        checkSpatial(ties, 3, null, 0, ORIGIN, ORIGIN, 0, 0.25, 0);
        checkWater(ties, new boolean[] {true, true, true}, 3, ORIGIN, true, 0);
        checkWater(ties, new boolean[] {false, false, false}, 3, ORIGIN, false, 0);
        // The candidate's max X touches the obstacle's min X at 0.25.
        checkSpatial(new double[] {0, 0, 0}, 1,
                new double[] {0.25, -1, -1, 1, 2, 1}, 1, ORIGIN, ORIGIN, 0, 0.25, -1);
    }

    @Test
    void unusedArrayCapacityIsNeitherSelectedNorModified() {
        // Unused origin and distant candidates would win different samplers if count were ignored.
        double[] candidates = {4, 1, -2, 6, 1, -2, 0, 0, 0, 1_000_000, 0, 0};
        double[] obstacles = {100, 100, 100, 101, 101, 101, -10, -10, -10, 10, 10, 10};
        checkSpatial(candidates, 2, obstacles, 1, ORIGIN, ORIGIN, 0, 0.25, null);
        checkWater(candidates, new boolean[] {false, true, true, false}, 2, ORIGIN, true, 1);
        checkWater(candidates, new boolean[] {false, true, true, false}, 2, ORIGIN, false, 0);
    }

    @Test
    void requestsCrossReusable4096ByteBufferInBothDirections() {
        // Spatial payload: 24*candidates + 48*obstacles; water: 26*candidates.
        for (int count : new int[] {171, 170, 1, 170, 171}) {
            checkSpatial(candidates(count), count, null, 0, ORIGIN, ORIGIN, 2, 0.25, null);
        }
        for (int[] shape : new int[][] {{168, 1}, {169, 1}, {1, 84}, {1, 85}, {1, 86}, {168, 1}}) {
            double[] candidates = candidates(shape[0]);
            double[] obstacles = obstacles(shape[1]);
            checkSpatial(candidates, shape[0], obstacles, shape[1],
                    ORIGIN, ORIGIN, 2, 0.25, null);
            int last = (shape[1] - 1) * 6;
            Arrays.fill(obstacles, last, last + 3, -1_000);
            Arrays.fill(obstacles, last + 3, last + 6, 1_000);
            checkSpatial(candidates, shape[0], obstacles, shape[1],
                    ORIGIN, ORIGIN, 2, 0.25, -1);
            Arrays.fill(obstacles, last, last + 3, 10_000);
            Arrays.fill(obstacles, last + 3, last + 6, 10_001);
            checkSpatial(candidates, shape[0], obstacles, shape[1],
                    ORIGIN, ORIGIN, 2, 0.25, null);
        }
        for (int count : new int[] {158, 157, 1, 157, 158}) {
            boolean[] flags = new boolean[count + 2];
            for (int i = 0; i < flags.length; ++i) flags[i] = (i & 1) == 0;
            for (boolean prefer : new boolean[] {false, true}) {
                checkWater(candidates(count), flags, count, ORIGIN, prefer, null);
            }
        }
    }

    @Test
    void waterBooleanEncodingTracksEveryFlagAndBothPreferences() {
        int count = 19;
        double[] candidates = new double[(count + 2) * 3];
        boolean[] flags = new boolean[count + 2];
        for (boolean prefer : new boolean[] {false, true}) {
            for (int selected = 0; selected < count; ++selected) {
                Arrays.fill(flags, !prefer);
                flags[selected] = prefer;
                checkWater(candidates, flags, count, ORIGIN, prefer, selected);
                Arrays.fill(flags, prefer);
                flags[selected] = !prefer;
                checkWater(candidates, flags, count, ORIGIN, prefer, selected == 0 ? 1 : 0);
            }
        }
    }

    @Test
    void fleeDistanceTradeoffRetainsJavaCandidateRanking() {
        double[] candidates = {24, 0, 0, 0, 0, 0};
        int expected = NativeFleeTargetSampler.javaSampleFleeTarget(
                candidates, 2, 0, 0, 0, 10, 0, 0, null, 0, 0.25);
        assertEquals(0, expected, "Java scoring contract");
        checkSpatial(candidates, 2, null, 0, ORIGIN, new double[] {10, 0, 0}, 2, 0.25, null);
    }

    @Test
    void repeatedCallsObserveChangedArraysCountsAndCrossSamplerScratch() throws Exception {
        exerciseChangingInputs(0, null);
    }

    @Test
    @Timeout(30)
    void concurrentThreadsKeepScratchAndWaterFlagsIsolated() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(4);
        try (var executor = Executors.newFixedThreadPool(4)) {
            var results = new ArrayList<Future<?>>();
            for (int worker = 0; worker < 4; ++worker) {
                int id = worker;
                results.add(executor.submit(() -> {
                    exerciseChangingInputs(id, barrier);
                    return null;
                }));
            }
            for (var result : results) result.get(25, TimeUnit.SECONDS);
        }
    }

    @Test
    void publicEntriesRejectMalformedPrefixesBeforeBackendDispatch() {
        for (var sampler : spatial) {
            for (int[] counts : new int[][] {
                    {-1, 0}, {0, -1}, {2, 0}, {0, 2}, {Integer.MAX_VALUE, 0}, {0, Integer.MAX_VALUE}
            }) {
                assertThrows(IllegalArgumentException.class, () -> sampler.production.sample(
                        new double[3], counts[0], 0, 0, 0, 0, 0, 0,
                        new double[6], counts[1], 1, 0.25), sampler.name);
            }
            assertThrows(IllegalArgumentException.class, () -> sampler.production.sample(
                    null, 1, 0, 0, 0, 0, 0, 0, null, 0, 1, 0.25), sampler.name);
            assertThrows(IllegalArgumentException.class, () -> sampler.production.sample(
                    null, 0, 0, 0, 0, 0, 0, 0, null, 1, 1, 0.25), sampler.name);
        }
        for (int count : new int[] {-1, 2, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> NativeWaterTargetSampler.sampleWaterTarget(
                    new double[3], new boolean[1], count, 0, 0, 0, true));
        }
        assertThrows(IllegalArgumentException.class, () -> NativeWaterTargetSampler.sampleWaterTarget(
                null, new boolean[1], 1, 0, 0, 0, true));
        assertThrows(IllegalArgumentException.class, () -> NativeWaterTargetSampler.sampleWaterTarget(
                new double[3], null, 1, 0, 0, 0, true));
        assertThrows(IllegalArgumentException.class, () -> NativeWaterTargetSampler.sampleWaterTarget(
                new double[3], new boolean[0], 1, 0, 0, 0, false));
    }

    private static void exerciseChangingInputs(int worker, CyclicBarrier barrier) throws Exception {
        double[] candidates = candidates(171);
        double[] obstacles = obstacles(86);
        boolean[] flags = new boolean[173];
        double[] self = {worker * 17, -worker * 3, worker * 5};
        for (int turn = 0; turn < 32; ++turn) {
            int count = switch (turn % 6) {
                case 0 -> 1;
                case 1 -> 19;
                case 2 -> 157;
                case 3 -> 158;
                case 4 -> 170;
                default -> 171;
            };
            int obstacleCount = turn % 2 == 0 ? 0 : 86;
            for (int i = 0; i < candidates.length / 3; ++i) {
                candidates[i * 3] = self[0] + 2 + (i + turn + worker) % 23;
                candidates[i * 3 + 1] = self[1] + (i + turn) % 3;
                candidates[i * 3 + 2] = self[2] - (i + worker) % 5;
            }
            int selected = (turn * 7 + worker) % count;
            System.arraycopy(self, 0, candidates, selected * 3, 3);
            double far = 1_000 + worker * 100 + turn;
            for (int i = 0; i < obstacles.length / 6; ++i) {
                Arrays.fill(obstacles, i * 6, i * 6 + 3, far);
                Arrays.fill(obstacles, i * 6 + 3, i * 6 + 6, far + 1);
            }
            if (barrier != null) barrier.await(5, TimeUnit.SECONDS);
            checkSpatial(candidates, count, obstacles, obstacleCount, self, self, 2, 0.25, null);
            boolean prefer = (turn & 1) == 0;
            for (int i = 0; i < candidates.length / 3; ++i) {
                System.arraycopy(self, 0, candidates, i * 3, 3);
            }
            Arrays.fill(flags, !prefer);
            flags[selected] = prefer;
            if (barrier != null) barrier.await(5, TimeUnit.SECONDS);
            checkWater(candidates, flags, count, self, prefer, selected);
        }
    }

    private static void checkSpatial(double[] candidates, int count, double[] obstacles, int obstacleCount,
                                     double[] self, double[] target, double preferred, double clearance,
                                     Integer knownIndex) {
        double[] candidatesBefore = candidates == null ? null : candidates.clone();
        double[] obstaclesBefore = obstacles == null ? null : obstacles.clone();
        assertAll(Arrays.stream(spatial).map(sampler -> () -> {
            int expected = sample(sampler.java, candidates, count, obstacles, obstacleCount,
                    self, target, preferred, clearance);
            int jni = sample(sampler.jni, candidates, count, obstacles, obstacleCount,
                    self, target, preferred, clearance);
            int ffm = sample(sampler.ffm, candidates, count, obstacles, obstacleCount,
                    self, target, preferred, clearance);
            int production = sample(sampler.production, candidates, count, obstacles, obstacleCount,
                    self, target, preferred, clearance);
            String context = sampler.name + " candidates=" + count + " obstacles=" + obstacleCount;
            assertAll(context,
                    () -> { if (knownIndex != null) assertEquals(knownIndex.intValue(), expected, "oracle"); },
                    () -> assertEquals(expected, jni, "Java/JNI"),
                    () -> assertEquals(expected, ffm, "Java/FFM"),
                    () -> assertEquals(jni, ffm, "JNI/FFM"),
                    () -> assertEquals(expected, production, "public dispatch"),
                    () -> assertTrue(ffm >= -1 && ffm < count, "result must stay in the valid prefix"),
                    () -> assertArrayEquals(candidatesBefore, candidates, "candidate capacity"),
                    () -> assertArrayEquals(obstaclesBefore, obstacles, "obstacle capacity"));
        }));
    }

    private static int sample(PreferredDistanceSampler sampler, double[] candidates, int count,
                              double[] obstacles, int obstacleCount, double[] self, double[] target,
                              double preferred, double clearance) {
        return sampler.sample(candidates, count, self[0], self[1], self[2],
                target[0], target[1], target[2], obstacles, obstacleCount, preferred, clearance);
    }

    private static void checkWater(double[] candidates, boolean[] flags, int count, double[] self,
                                   boolean prefer, Integer knownIndex) {
        double[] candidatesBefore = candidates == null ? null : candidates.clone();
        boolean[] flagsBefore = flags == null ? null : flags.clone();
        int expected = NativeWaterTargetSampler.javaSampleWaterTarget(
                candidates, flags, count, self[0], self[1], self[2], prefer);
        int jni = NativeWaterTargetSampler.nativeSampleWaterTarget(
                candidates, flags, count, self[0], self[1], self[2], prefer);
        int ffm = water.sample(candidates, flags, count, self[0], self[1], self[2], prefer);
        int production = NativeWaterTargetSampler.sampleWaterTarget(
                candidates, flags, count, self[0], self[1], self[2], prefer);
        assertAll("water candidates=" + count + " prefer=" + prefer,
                () -> { if (knownIndex != null) assertEquals(knownIndex.intValue(), expected, "oracle"); },
                () -> assertEquals(expected, jni, "Java/JNI"),
                () -> assertEquals(expected, ffm, "Java/FFM"),
                () -> assertEquals(jni, ffm, "JNI/FFM"),
                () -> assertEquals(expected, production, "public dispatch"),
                () -> assertTrue(ffm >= -1 && ffm < count, "result must stay in the valid prefix"),
                () -> assertArrayEquals(candidatesBefore, candidates, "candidate capacity"),
                () -> assertArrayEquals(flagsBefore, flags, "water flag capacity"));
    }

    private static double[] candidates(int count) {
        double[] candidates = new double[(count + 2) * 3];
        for (int i = 0; i < count; ++i) {
            candidates[i * 3] = i + 1;
            candidates[i * 3 + 1] = i % 3;
            candidates[i * 3 + 2] = -i % 7;
        }
        candidates[(count + 1) * 3] = 1_000_000;
        return candidates;
    }

    private static double[] obstacles(int count) {
        double[] obstacles = new double[(count + 1) * 6];
        for (int i = 0; i < count; ++i) {
            Arrays.fill(obstacles, i * 6, i * 6 + 3, 10_000 + i);
            Arrays.fill(obstacles, i * 6 + 3, i * 6 + 6, 10_001 + i);
        }
        Arrays.fill(obstacles, count * 6, count * 6 + 3, -1_000);
        Arrays.fill(obstacles, count * 6 + 3, count * 6 + 6, 1_000);
        return obstacles;
    }

    private record SpatialSamplers(String name, PreferredDistanceSampler java, PreferredDistanceSampler jni,
                                   PreferredDistanceSampler ffm, PreferredDistanceSampler production) {}
}
