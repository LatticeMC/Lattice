package com.latticemc.lattice.nativelib;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Standalone, Java 21 source-compatible backend/ABI probe; run each case in a fresh JVM.
 *
 * <p>Arguments: expectedLoaded expectedFfm [capability=boolean,...]. The first two
 * arguments are strict booleans. Overrides name individual FFM capabilities printed
 * below, or brain-jni/query-counted-jni/biological-jni (default: expectedLoaded). For example,
 * {@code true true approach=false,los-single=false} requires every other FFM binding.
 * {@code true false brain-jni=false,query-counted-jni=false} describes an older JNI
 * library missing those optional entries. Unknown names and unexpected fallbacks fail.
 *
 * <p>Use a Java 21 build of the production classes for the Java 21 case. A Java 25
 * run needs the java25 implementation classes on its classpath (or in the MR jar).
 * The probe itself imports no FFM API and changes no production interface. It forces
 * only request-size gates to one before initializing the affected modules; these are
 * routing checks, not measurements or evidence for changing production thresholds.
 *
 * <p>A capability assertion proves a binding exists, not that a public call used it.
 * Nonempty, unaliased inputs below satisfy the selected production branches; explicit
 * backend hooks additionally execute the ABI without exception-to-Java fallback.
 * No timing, mocking, assume/skip, or assertion-enable JVM flag is involved. The eight
 * implemented FFM families are covered. Biological capability inspects its actual
 * DECIDE handle; its nonnull ForeignHolder wrapper alone is not evidence of a symbol.
 */
public final class EntityBackendProbe {
    private final boolean loaded;
    private final Map<String, Boolean> expected = new LinkedHashMap<>();
    private final Map<String, Boolean> capabilities = new LinkedHashMap<>();
    private long checksum = 1;
    private int checks;

    private EntityBackendProbe(boolean loaded, boolean ffm, String overrides) {
        this.loaded = loaded;
        for (String name : new String[] {
                "aabb", "visibility", "query", "collision-offset", "collision-aos",
                "collision-soa", "collision-gather", "los-single", "los-batch",
                "brain-csr", "brain-packed", "approach", "flee", "home", "water", "biological"}) {
            expected.put(name, loaded && ffm);
        }
        expected.put("brain-jni", loaded);
        expected.put("query-counted-jni", loaded);
        expected.put("biological-jni", loaded);
        if (!overrides.equals("-") && !overrides.isEmpty()) {
            Map<String, Boolean> seen = new LinkedHashMap<>();
            for (String entry : overrides.split(",", -1)) {
                String[] pair = entry.split("=", -1);
                if (pair.length != 2 || !expected.containsKey(pair[0])) {
                    throw new IllegalArgumentException("Unknown capability override: " + entry
                            + "; names=" + expected.keySet());
                }
                boolean value = bool(pair[1]);
                if (seen.put(pair[0], value) != null) {
                    throw new IllegalArgumentException("Duplicate override: " + pair[0]);
                }
                if (value && (!loaded || (!ffm && !pair[0].endsWith("-jni")))) {
                    throw new IllegalArgumentException("Override contradicts expectedLoaded/expectedFfm: " + entry);
                }
                expected.put(pair[0], value);
            }
        }
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        if (args.length < 2 || args.length > 3) {
            throw new IllegalArgumentException("Usage: EntityBackendProbe expectedLoaded expectedFfm "
                    + "[capability=boolean,...]");
        }
        boolean loaded = bool(args[0]);
        boolean ffm = bool(args[1]);
        if (ffm && !loaded) throw new IllegalArgumentException("FFM requires expectedLoaded=true");
        EntityBackendProbe probe = new EntityBackendProbe(loaded, ffm, args.length == 3 ? args[2] : "");
        System.setProperty("lattice.nativeTargetSampler.minWork", "1");
        System.setProperty("lattice.nativeBrainEligibility.minRequirements", "1");
        System.setProperty("lattice.nativeBrainEligibility.minBehaviors", "1");
        System.setProperty("lattice.nativeBrainEligibility.minWordChecks", "1");
        System.setProperty("lattice.nativeBiologicalAi.minStimuli", "1");

        // Initialize the production permission snapshot BEFORE System.load can affect warn-mode access.
        boolean allowed = LatticeNative.isEntityFfmAllowed();
        System.out.printf("probe java=%s expectedLoaded=%s expectedFfm=%s ffmAllowedBeforeLoad=%s "
                        + "disable=%s disableEntityFfm=%s nativePath=%s%n",
                Runtime.version(), loaded, ffm, allowed, System.getProperty("lattice.disable", "false"),
                System.getProperty("lattice.disableEntityFfm", "false"),
                System.getProperty("lattice.native.path", "(loader default)"));
        System.out.println("probe gates: targetSampler.minWork=1 brain.minRequirements/minBehaviors/minWordChecks=1 "
                + "biological.minStimuli=1");
        LatticeNative.load();
        probe.same("loaded", loaded, LatticeNative.isLoaded());
        probe.same("load-terminal-state", !loaded, LatticeNative.isUnavailable());
        if (ffm) probe.same("ffm-permission-snapshot", true, allowed);
        System.out.printf("load loaded=%s unavailable=%s reason=%s cpu=%s%n", LatticeNative.isLoaded(),
                LatticeNative.isUnavailable(), LatticeNative.failureReason(), LatticeNative.cpuSummary());

        probe.aabb();
        probe.visibility();
        probe.query();
        probe.collision();
        probe.lineOfSight();
        probe.brain();
        probe.samplers();
        probe.biological();
        probe.same("all-capabilities-checked", probe.expected.keySet(), probe.capabilities.keySet());
        long ffmCount = probe.capabilities.entrySet().stream()
                .filter(entry -> !entry.getKey().endsWith("-jni") && entry.getValue()).count();
        boolean optionalJava = loaded && ((!probe.has("query") && !probe.has("query-counted-jni"))
                || ((!probe.has("brain-csr") || !probe.has("brain-packed")) && !probe.has("brain-jni"))
                || !probe.has("biological-jni"));
        System.out.printf("PASS backend=%s loaded=%s ffmCapabilities=%d/16 checks=%d checksum=%d%n",
                !loaded ? "JAVA" : ffmCount == 0 ? optionalJava ? "JNI_JAVA" : "JNI"
                        : ffmCount == 16 && !optionalJava ? "FFM"
                        : optionalJava ? "MIXED_FFM_JNI_JAVA" : "MIXED_FFM_JNI",
                loaded, ffmCount, probe.checks, probe.checksum);
    }

    private void aabb() {
        capability("aabb", NativeAabbQuery.hasFfmBackend());
        double[] queries = {-2, -2, -2, 2, 2, 2, 5, 5, 5, 6, 6, 6};
        double[] entities = {-1, 0, 0, 1, 1, 1, 2, 0, 0, 3, 1, 1, 5.25, 5.25, 5.25, 5.75, 5.75, 5.75};
        long[] reference = new long[2];
        NativeAabbQuery.javaScan(queries, 2, entities, 3, reference);
        same("aabb-known", new long[] {1, 4}, reference);
        long[] actual = {-1, -1};
        NativeAabbQuery.scan(queries, 2, entities, 3, actual);
        same("aabb-production-aos", reference, actual);
        double[] soa = new double[6 * 5];
        Arrays.fill(soa, Double.NaN);
        for (int entity = 0; entity < 3; ++entity) {
            for (int plane = 0; plane < 6; ++plane) soa[plane * 5 + entity] = entities[entity * 6 + plane];
        }
        Arrays.fill(actual, -1);
        NativeAabbQuery.scanSoaStrided(queries, 2, soa, 3, 5, actual);
        same("aabb-production-strided-soa", reference, actual);
        Arrays.fill(actual, -1);
        boolean invoked = NativeAabbQuery.tryFfmScan(queries, 2, soa, 3, 5, actual, true);
        same("aabb-explicit-ffm-invoked", has("aabb"), invoked);
        same("aabb-explicit-output", invoked ? reference : new long[] {-1, -1}, actual);
        report("aabb", backend("aabb"), "AoS + padded SoA, ordinary downcall");
    }

    private void visibility() {
        capability("visibility", NativeEntityVisibility.hasFfmBackend());
        double[] entities = {0, 0, 0, -3, 0, 0};
        double[] ranges = {1, 0.25};
        double[] players = {1, 0, 0, -3, 0, 0, 20, 0, 0};
        long[] reference = new long[2];
        NativeEntityVisibility.javaScan(entities, ranges, 2, players, 3, reference);
        same("visibility-known", new long[] {1, 2}, reference);
        long[] actual = {-1, -1};
        NativeEntityVisibility.scan(entities, ranges, 2, players, 3, actual);
        same("visibility-production", reference, actual);
        Arrays.fill(actual, -1);
        boolean invoked = NativeEntityVisibility.tryFfmScan(entities, ranges, 2, players, 3, actual);
        same("visibility-explicit-ffm-invoked", has("visibility"), invoked);
        same("visibility-explicit-output", invoked ? reference : new long[] {-1, -1}, actual);
        report("visibility", backend("visibility"), "nonempty bitmap with inclusive distance boundary");
    }

    private void query() throws ReflectiveOperationException {
        NativeEntityQuery.ForeignQuery foreign = loaded
                ? field(NativeEntityQuery.class, "Foreign", "QUERY", NativeEntityQuery.ForeignQuery.class) : null;
        capability("query", foreign != null && foreign.isAvailable());
        int[] ids = {11, 12, 13, 14};
        int[] types = {1, 2, 1, 1};
        double[] xyz = {-1, 0, 0, 0, 0, 0, 1, 0, 0, 2, 0, 0};
        double[] boxes = new double[24];
        for (int i = 0; i < 4; ++i) {
            boxes[i * 6] = xyz[i * 3] - 0.25;
            boxes[i * 6 + 1] = boxes[i * 6 + 2] = -0.25;
            boxes[i * 6 + 3] = xyz[i * 3] + 0.25;
            boxes[i * 6 + 4] = boxes[i * 6 + 5] = 0.25;
        }
        boolean[] alive = {true, true, false, true};
        boolean[] spectator = {false, true, false, false};
        int[] allowed = {1};
        var predicate = NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC;
        int[] reference = new int[4];
        int count = NativeEntityQuery.javaQuery(-2, -2, -2, 2, 2, 2,
                ids, types, xyz, boxes, alive, spectator, allowed, predicate, -1, false, 0,
                0, 0, 0, reference, null);
        same("query-known", new int[] {11, 14}, Arrays.copyOf(reference, count));
        int[] legacyEntry = NativeEntityQuery.query(-2, -2, -2, 2, 2, 2,
                ids, types, xyz, boxes, alive, spectator, allowed, predicate, -1, false, 0, 0, 0, 0);
        same("query-production-legacy-entry", Arrays.copyOf(reference, count), legacyEntry);
        int[] actual = new int[4];
        int jniCount = NativeEntityQuery.queryJniCounted(-2, -2, -2, 2, 2, 2,
                ids, types, xyz, boxes, alive, spectator, 4, allowed, 3, -1, false, 0,
                0, 0, 0, actual, null);
        capability("query-counted-jni", jniCount != -1);
        if (jniCount != -1) same("query-explicit-jni", Arrays.copyOf(reference, count), Arrays.copyOf(actual, jniCount));
        Arrays.fill(actual, Integer.MIN_VALUE);
        int ffmCount = NativeEntityQuery.queryFfmCounted(-2, -2, -2, 2, 2, 2,
                ids, types, xyz, boxes, alive, spectator, 4, allowed, 3, -1, false, 0,
                0, 0, 0, actual, null);
        same("query-explicit-ffm-count", has("query") ? count : -1, ffmCount);
        if (ffmCount != -1) same("query-explicit-ffm", Arrays.copyOf(reference, count), Arrays.copyOf(actual, ffmCount));
        Arrays.fill(actual, Integer.MIN_VALUE);
        int actualCount = NativeEntityQuery.queryInto(-2, -2, -2, 2, 2, 2,
                ids, types, xyz, boxes, alive, spectator, 4, allowed, predicate, -1, false, 0,
                0, 0, 0, actual, null);
        same("query-production-counted-count", count, actualCount);
        same("query-production-counted", Arrays.copyOf(reference, count), Arrays.copyOf(actual, actualCount));
        if (loaded && !has("query")) {
            same("query-counted-fallback-latch", !has("query-counted-jni"),
                    staticBoolean(NativeEntityQuery.class, "countedNativeQueryUnavailable"));
        }
        report("query", backend("query"), "unsorted production entry executes native ABI when loaded");
        report("query-counted", has("query") ? "FFM" : has("query-counted-jni") ? "JNI" : "JAVA",
                "optional counted JNI symbol asserted separately");
    }

    private void collision() {
        capability("collision-offset", NativeCollisionSweep.isFfmCalcMaxOffsetAvailable());
        for (var kind : NativeCollisionSweep.SweepKind.values()) {
            capability("collision-" + kind.name().toLowerCase(java.util.Locale.ROOT),
                    NativeCollisionSweep.isFfmSweepAvailable(kind));
        }
        double[] moving = {0, 0, 0, 1, 1, 1};
        double[] boxes = {1.5, -1, -1, 2.5, 2, 2, -10, -10, -10, -9, -9, -9};
        double[] soa = new double[12];
        for (int i = 0; i < 2; ++i) {
            for (int plane = 0; plane < 6; ++plane) soa[plane * 2 + i] = boxes[i * 6 + plane];
        }
        double referenceOffset = NativeCollisionSweep.javaCalcMaxOffset(0, moving, 2, boxes, 2);
        same("collision-offset-known", 0.5, referenceOffset);
        same("collision-offset-production", referenceOffset,
                NativeCollisionSweep.calcMaxOffset(0, moving, 2, boxes, 2));
        if (has("collision-offset")) {
            same("collision-offset-explicit-ffm", referenceOffset,
                    NativeCollisionSweep.calcMaxOffsetFfm(0, moving, 2, boxes, 2));
        }
        report("collision-offset", backend("collision-offset"), "nonzero desired offset and two obstacles");
        for (boolean yzx : new boolean[] {false, true}) {
            double[] desired = yzx ? new double[] {0.25, 0.25, 2} : new double[] {2, 0.25, 0.75};
            double[] reference = desired.clone();
            NativeCollisionSweep.javaAdjustMovementVanilla(moving, reference, boxes, 2);
            double[] actual = desired.clone();
            NativeCollisionSweep.adjustMovement(moving, actual, boxes, 2);
            same("collision-aos-production-" + yzx, reference, actual);
            for (var kind : NativeCollisionSweep.SweepKind.values()) {
                String key = "collision-" + kind.name().toLowerCase(java.util.Locale.ROOT);
                if (has(key)) {
                    actual = desired.clone();
                    boolean applied = NativeCollisionSweep.adjustMovementFfm(kind, moving, actual,
                            kind == NativeCollisionSweep.SweepKind.SOA ? soa : boxes, 2, yzx);
                    same("collision-explicit-ffm-" + kind + "-" + yzx, applied ? reference : desired, actual);
                    if (kind != NativeCollisionSweep.SweepKind.GATHER) same("collision-applied-" + kind, true, applied);
                    if (!applied) System.out.println("abi collision-gather FFM status=UNSUPPORTED output-unchanged=PASS");
                }
            }
            if (loaded) {
                actual = desired.clone();
                NativeCollisionSweep.adjustMovementExperimentalSoa(moving, actual, soa, 2, yzx);
                same("collision-soa-production-" + yzx, reference, actual);
                actual = desired.clone();
                boolean applied = NativeCollisionSweep.adjustMovementExperimentalGather(moving, actual, boxes, 2, yzx);
                same("collision-gather-production-" + yzx, applied ? reference : desired, actual);
                System.out.printf("abi collision-gather production applied=%s order=%s%n", applied, yzx ? "YZX" : "YXZ");
            } else {
                rejectsDisabled(() -> NativeCollisionSweep.adjustMovementExperimentalSoa(
                        moving, desired.clone(), soa, 2, yzx));
                rejectsDisabled(() -> NativeCollisionSweep.adjustMovementExperimentalGather(
                        moving, desired.clone(), boxes, 2, yzx));
            }
        }
        report("collision-aos", backend("collision-aos"), "YXZ + YZX; legacy JNI may remap YZX");
        report("collision-soa", loaded ? backend("collision-soa") : "DISABLED_REJECTION", "experimental entry");
        report("collision-gather", loaded ? backend("collision-gather") : "DISABLED_REJECTION",
                "experimental entry; unsupported hardware must leave output unchanged");
    }

    private void lineOfSight() {
        capability("los-single", NativeLineOfSight.isFfmSingleAvailable());
        capability("los-batch", NativeLineOfSight.isFfmBatchAvailable());
        byte[] data = new byte[5 * 2 * 2];
        data[2] = 1;
        var mask = new NativeLineOfSight.SolidMask(data, -2, 0, -1, 5, 2, 2);
        same("los-single-fits-ffm-gate", true,
                NativeLineOfSight.maxMaskVisits(mask) <= NativeLineOfSight.FFM_SINGLE_MAX_VISITS);
        double[] fromX = {-1.5, -1.5}, fromY = {0.5, 0.5}, fromZ = {-0.5, 0.5};
        double[] toX = {1.5, 1.5}, toY = {0.5, 0.5}, toZ = {-0.5, 0.5};
        boolean[] reference = new boolean[2];
        NativeLineOfSight.checkBatchJavaInto(fromX, fromY, fromZ, toX, toY, toZ, mask, reference);
        same("los-known", new boolean[] {false, true}, reference);
        for (int i = 0; i < 2; ++i) {
            same("los-single-production-" + i, reference[i], NativeLineOfSight.hasLineOfSight(
                    fromX[i], fromY[i], fromZ[i], toX[i], toY[i], toZ[i], mask));
            if (has("los-single")) same("los-single-explicit-ffm-" + i, reference[i],
                    NativeLineOfSight.hasLineOfSightFfm(fromX[i], fromY[i], fromZ[i], toX[i], toY[i], toZ[i], mask));
        }
        same("los-batch-production", reference,
                NativeLineOfSight.hasLineOfSightBatch(fromX, fromY, fromZ, toX, toY, toZ, mask));
        if (has("los-batch")) {
            boolean[] actual = new boolean[2];
            NativeLineOfSight.checkBatchFfmInto(fromX, fromY, fromZ, toX, toY, toZ, mask, actual);
            same("los-batch-explicit-ffm", reference, actual);
        }
        report("los-single", backend("los-single"), "small native-compatible mask, blocked + clear ray");
        report("los-batch", backend("los-batch"), "two rays");
    }

    private void brain() throws ReflectiveOperationException {
        NativeBrainEligibility.ForeignEvaluator foreign = loaded
                ? field(NativeBrainEligibility.class, "Foreign", "EVALUATOR", NativeBrainEligibility.ForeignEvaluator.class)
                : null;
        capability("brain-csr", foreign != null && foreign.hasCsr());
        capability("brain-packed", foreign != null && foreign.hasPacked());
        capability("brain-jni", NativeBrainEligibility.isJniAvailable());
        var batch = new NativeBrainEligibility.Batch(1, 3, new long[] {3}, new long[] {1},
                new int[] {0, 0, 0, 0}, new int[] {0, 1, 2, 3, 4},
                new int[] {0, 1, 1, 2}, new byte[] {0, 0, 1, 2});
        var packed = NativeBrainEligibility.pack(batch);
        same("brain-gate", true, NativeBrainEligibility.shouldUseNative(4, 4, 1));
        boolean[] reference = NativeBrainEligibility.javaEvaluate(batch);
        same("brain-known", new boolean[] {true, false, true, false}, reference);
        same("brain-packed-reference", reference, NativeBrainEligibility.javaEvaluatePacked(packed));
        same("brain-csr-production", reference, NativeBrainEligibility.evaluate(batch));
        long[] output = {-1};
        NativeBrainEligibility.evaluatePackedInto(packed, output);
        same("brain-packed-production", new long[] {5}, output);
        same("brain-no-swallowed-native-error", false, staticBoolean(NativeBrainEligibility.class, "nativeDisabled"));
        for (boolean csr : new boolean[] {true, false}) {
            output[0] = -1;
            boolean invoked = csr ? NativeBrainEligibility.tryFfmEvaluateValidatedCsrInto(batch, output)
                    : NativeBrainEligibility.tryFfmEvaluatePreparedPackedInto(packed, output);
            same("brain-explicit-ffm-invoked-" + csr, has(csr ? "brain-csr" : "brain-packed"), invoked);
            same("brain-explicit-ffm-output-" + csr, new long[] {invoked ? 5 : -1}, output);
            if (has("brain-jni")) {
                output[0] = -1;
                if (csr) NativeBrainEligibility.jniEvaluateValidatedCsrInto(batch, output);
                else NativeBrainEligibility.jniEvaluatePreparedPackedInto(packed, output);
                same("brain-explicit-jni-output-" + csr, new long[] {5}, output);
            }
        }
        report("brain-csr", brainBackend("brain-csr"), "gate asserted; no nativeDisabled fallback allowed");
        report("brain-packed", brainBackend("brain-packed"), "bitmap tail checked; JNI ABI asserted separately");
    }

    private void samplers() {
        var foreign = loaded ? NativeApproachTargetSampler.foreignSamplers() : null;
        capability("approach", foreign != null && foreign.approach() != null);
        capability("flee", foreign != null && foreign.flee() != null);
        capability("home", foreign != null && foreign.home() != null);
        capability("water", foreign != null && foreign.water() != null);
        same("sampler-spatial-gate", true, NativeTargetSamplerGate.shouldUseNative(4, 1));
        same("sampler-water-gate", true, NativeTargetSamplerGate.shouldUseNative(4));
        spatial("approach", NativeApproachTargetSampler::javaSampleApproachTarget,
                NativeApproachTargetSampler::sampleApproachTarget, foreign == null ? null : foreign.approach());
        spatial("home", NativeHomeTargetSampler::javaSampleHomeTarget,
                NativeHomeTargetSampler::sampleHomeTarget, foreign == null ? null : foreign.home());
        NativeApproachTargetSampler.PreferredDistanceSampler fleeJava =
                (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                        NativeFleeTargetSampler.javaSampleFleeTarget(xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance);
        NativeApproachTargetSampler.PreferredDistanceSampler fleeProduction =
                (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                        NativeFleeTargetSampler.sampleFleeTarget(xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance);
        NativeApproachTargetSampler.PreferredDistanceSampler fleeFfm = !has("flee") ? null :
                (xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, preferred, clearance) ->
                        foreign.flee().sample(xyz, n, sx, sy, sz, tx, ty, tz, boxes, m, clearance);
        spatial("flee", fleeJava, fleeProduction, fleeFfm);
        double[] xyz = {-3, 0, 0, 1, 0, 0, 4, 0, 0, 8, 0, 0};
        boolean[] water = {false, true, false, true};
        for (boolean prefer : new boolean[] {false, true}) {
            int reference = NativeWaterTargetSampler.javaSampleWaterTarget(xyz, water, 4, 0, 0, 0, prefer);
            same("water-reference-nonempty-" + prefer, true, reference >= 0);
            same("water-production-" + prefer, reference,
                    NativeWaterTargetSampler.sampleWaterTarget(xyz, water, 4, 0, 0, 0, prefer));
            if (has("water")) same("water-explicit-ffm-" + prefer, reference,
                    foreign.water().sample(xyz, water, 4, 0, 0, 0, prefer));
        }
        report("water", backend("water"), "both preferences; gate forced and asserted");
    }

    private void spatial(String key, NativeApproachTargetSampler.PreferredDistanceSampler java,
                         NativeApproachTargetSampler.PreferredDistanceSampler production,
                         NativeApproachTargetSampler.PreferredDistanceSampler ffm) {
        double[] xyz = {-3, 0, 0, 1, 0, 0, 4, 0, 0, 8, 0, 0};
        double[] boxes = {0.5, -1, -1, 1.5, 2, 1};
        int reference = java.sample(xyz, 4, 0, 0, 0, 6, 0, 0, boxes, 1, 2, 0.25);
        same(key + "-reference-nonempty", true, reference >= 0);
        same(key + "-production", reference, production.sample(xyz, 4, 0, 0, 0, 6, 0, 0, boxes, 1, 2, 0.25));
        if (has(key)) same(key + "-explicit-ffm", reference,
                ffm.sample(xyz, 4, 0, 0, 0, 6, 0, 0, boxes, 1, 2, 0.25));
        report(key, backend(key), "four candidates + blocking obstacle; gate forced and asserted");
    }

    private void biological() throws ReflectiveOperationException {
        NativeBiologicalAi.ForeignDecision foreign = loaded
                ? field(NativeBiologicalAi.class, "ForeignHolder", "DECIDE", NativeBiologicalAi.ForeignDecision.class)
                : null;
        boolean bound = false;
        if (foreign != null) {
            Field downcall = foreign.getClass().getDeclaredField("DECIDE");
            downcall.setAccessible(true);
            bound = MethodHandle.class.cast(downcall.get(null)) != null;
        }
        capability("biological", bound);
        capability("biological-jni", NativeBiologicalAi.isAvailable());
        var stimuli = new NativeBiologicalAi.Stimulus[] {
                new NativeBiologicalAi.Stimulus(NativeBiologicalAi.StimulusKind.THREAT, 1, 1, true, true),
                new NativeBiologicalAi.Stimulus(NativeBiologicalAi.StimulusKind.FOOD, 2, 0.5F, true, true)};
        same("biological-gate", true, NativeBiologicalAi.shouldUseNative(stimuli.length));
        for (boolean species : new boolean[] {false, true}) {
            var profile = species ? BiologicalAiProfiles.WOLF : NativeBiologicalAi.DEFAULT_PROFILE;
            var reference = NativeBiologicalAi.javaDecide(0.25F, 0.5F, 0.75F, 2,
                    false, true, true, 0.75F, true, true, true, stimuli, profile);
            same("biological-known-action-" + species, NativeBiologicalAi.Action.FLEE, reference.action());
            same("biological-known-index-" + species, 0, reference.stimulusIndex());
            var actual = species
                    ? NativeBiologicalAi.decide(NativeBiologicalAi.Species.WOLF, 0.25F, 0.5F, 0.75F, 2,
                            false, true, true, 0.75F, true, true, true, stimuli, null)
                    : NativeBiologicalAi.decide(0.25F, 0.5F, 0.75F, 2,
                            false, true, true, 0.75F, true, true, true, stimuli, profile);
            same("biological-production-" + species, reference, actual);
            var direct = species
                    ? NativeBiologicalAi.ffmDecideForSpeciesWrapper(NativeBiologicalAi.Species.WOLF,
                            0.25F, 0.5F, 0.75F, 2, false, true, true, 0.75F, true, true, true, stimuli)
                    : NativeBiologicalAi.ffmDecideWrapper(0.25F, 0.5F, 0.75F, 2,
                            false, true, true, 0.75F, true, true, true, stimuli, profile);
            same("biological-explicit-ffm-" + species, has("biological") ? reference : null, direct);
            if (has("biological-jni")) {
                var jni = species
                        ? NativeBiologicalAi.nativeDecideForSpeciesWrapper(NativeBiologicalAi.Species.WOLF,
                                0.25F, 0.5F, 0.75F, 2, false, true, true, 0.75F, true, true, true, stimuli)
                        : NativeBiologicalAi.nativeDecideWrapper(0.25F, 0.5F, 0.75F, 2,
                                false, true, true, 0.75F, true, true, true, stimuli, profile);
                same("biological-explicit-jni-" + species, reference, jni);
            }
        }
        same("biological-no-swallowed-native-error", false,
                staticBoolean(NativeBiologicalAi.class, "nativeDisabled"));
        report("biological", !has("biological-jni") ? "JAVA_ABI_UNAVAILABLE" : backend("biological"),
                "profile + wolf species; actual DECIDE handle and JNI ABI gate asserted separately");
    }

    private void capability(String name, boolean actual) {
        same("capability-" + name, expected.get(name), actual);
        if (capabilities.put(name, actual) != null) throw new AssertionError("Duplicate capability: " + name);
        System.out.printf("capability %s expected=%s actual=%s PASS%n", name, expected.get(name), actual);
    }

    private boolean has(String name) {
        Boolean value = capabilities.get(name);
        if (value == null) throw new AssertionError("Capability not checked: " + name);
        return value;
    }

    private String backend(String name) {
        return !loaded ? "JAVA" : has(name) ? "FFM" : "JNI";
    }

    private String brainBackend(String name) {
        return has(name) ? "FFM" : has("brain-jni") ? "JNI" : "JAVA_ABI_UNAVAILABLE";
    }

    private void report(String name, String backend, String detail) {
        System.out.printf("verified %s dispatch=%s parity=PASS detail=%s%n", name, backend, detail);
    }

    private void same(String name, Object expectedValue, Object actualValue) {
        ++checks;
        if (!Objects.deepEquals(expectedValue, actualValue)) {
            throw new AssertionError(name + " expected=" + Arrays.deepToString(new Object[] {expectedValue})
                    + " actual=" + Arrays.deepToString(new Object[] {actualValue}));
        }
        checksum = checksum * 31 + Arrays.deepHashCode(new Object[] {actualValue});
    }

    private void rejectsDisabled(Runnable call) {
        try {
            call.run();
        } catch (IllegalStateException expectedFailure) {
            same("disabled-experimental-entry", "Native collision sweep is unavailable", expectedFailure.getMessage());
            return;
        }
        throw new AssertionError("Disabled experimental collision entry must reject native-only operation");
    }

    private static boolean bool(String value) {
        if (value.equals("true")) return true;
        if (value.equals("false")) return false;
        throw new IllegalArgumentException("Expected true or false, got: " + value);
    }

    private static <T> T field(Class<?> owner, String nested, String name, Class<T> type)
            throws ReflectiveOperationException {
        Field field = Class.forName(owner.getName() + "$" + nested, true, owner.getClassLoader()).getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(null));
    }

    private static boolean staticBoolean(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(null);
    }
}
