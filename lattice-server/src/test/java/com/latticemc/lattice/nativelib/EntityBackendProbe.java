package com.latticemc.lattice.nativelib;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import net.minecraft.world.level.pathfinder.PathType;

/**
 * Standalone Java 25 backend/ABI probe; run each case in a fresh JVM.
 *
 * <p>Arguments: expectedLoaded expectedFfm [capability=boolean,...]. The first two
 * arguments are strict booleans. Overrides name individual FFM capabilities printed
 * below, or brain-jni/query-counted-jni/biological-jni/pathfinder-jni/spawn-jni
 * (default: expectedLoaded). For example,
 * {@code true true approach=false,los-single=false} requires every other FFM binding.
 * {@code true false brain-jni=false,query-counted-jni=false} describes an older JNI
 * library missing those optional entries. Unknown names and unexpected fallbacks fail.
 *
 * <p>The runtime classpath must contain the Java 25 production implementation classes.
 * The probe itself imports no FFM API and changes no production interface. It forces
 * only request-size gates to one before initializing the affected modules; these are
 * routing checks, not measurements or evidence for changing production thresholds.
 *
 * <p>A capability assertion proves a binding exists, not that a public call used it.
 * Nonempty, unaliased inputs below satisfy the selected production branches; explicit
 * backend hooks additionally execute the ABI without exception-to-Java fallback.
 * No timing, mocking, assume/skip, or assertion-enable JVM flag is involved. The ten
 * implemented FFM families are covered. Biological capability inspects its actual
 * DECIDE handle; its nonnull ForeignHolder wrapper alone is not evidence of a symbol.
 * Pathfinder requires its complete seven-symbol group and shares mirror generations
 * across transports. Spawn uses a packed-palette oracle independent of javaFilter,
 * whose documented fallback omits palette checks. These are prepared primitive-input
 * routing tests, not world/plugin integration or performance acceptance.
 * Console ANSI and JLine features are disabled before logger initialization so
 * logging and protocol records share plain PrintStream output.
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
                "brain-csr", "brain-packed", "approach", "flee", "home", "water", "biological",
                "pathfinder", "spawn"}) {
            expected.put(name, loaded && ffm);
        }
        expected.put("brain-jni", loaded);
        expected.put("query-counted-jni", loaded);
        expected.put("biological-jni", loaded);
        expected.put("pathfinder-jni", loaded);
        expected.put("spawn-jni", loaded);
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
        // A terminal logger can append an ANSI reset after its newline, prefixing the next record.
        System.setProperty("terminal.ansi", "false");
        System.setProperty("terminal.jline", "false");
        EntityBackendProbe probe = new EntityBackendProbe(loaded, ffm, args.length == 3 ? args[2] : "");
        System.setProperty("lattice.nativeTargetSampler.minWork", "1");
        System.setProperty("lattice.nativeBrainEligibility.minRequirements", "1");
        System.setProperty("lattice.nativeBrainEligibility.minBehaviors", "1");
        System.setProperty("lattice.nativeBrainEligibility.minWordChecks", "1");
        System.setProperty("lattice.nativeBiologicalAi.minStimuli", "1");

        // Initialize the production permission snapshot BEFORE System.load can affect warn-mode access.
        boolean allowed = LatticeNative.isEntityFfmAllowed();
        // Assemble protocol records before printing so asynchronous logging cannot split their fields.
        System.out.println("probe java=" + Runtime.version() + " expectedLoaded=" + loaded
                + " expectedFfm=" + ffm + " ffmAllowedBeforeLoad=" + allowed
                + " disable=" + System.getProperty("lattice.disable", "false")
                + " disableEntityFfm=" + System.getProperty("lattice.disableEntityFfm", "false")
                + " nativePath=" + System.getProperty("lattice.native.path", "(loader default)"));
        System.out.println("probe gates: targetSampler.minWork=1 brain.minRequirements/minBehaviors/minWordChecks=1 "
                + "biological.minStimuli=1");
        LatticeNative.load();
        probe.same("loaded", loaded, LatticeNative.isLoaded());
        probe.same("load-terminal-state", !loaded, LatticeNative.isUnavailable());
        if (ffm) probe.same("ffm-permission-snapshot", true, allowed);
        System.out.println("load loaded=" + LatticeNative.isLoaded() + " unavailable=" + LatticeNative.isUnavailable()
                + " reason=" + LatticeNative.failureReason() + " cpu=" + LatticeNative.cpuSummary());

        probe.aabb();
        probe.visibility();
        probe.query();
        probe.collision();
        probe.lineOfSight();
        probe.brain();
        probe.samplers();
        probe.biological();
        probe.pathfinder();
        probe.spawn();
        probe.same("all-capabilities-checked", probe.expected.keySet(), probe.capabilities.keySet());
        long ffmCount = probe.capabilities.entrySet().stream()
                .filter(entry -> !entry.getKey().endsWith("-jni") && entry.getValue()).count();
        boolean optionalJava = loaded && ((!probe.has("query") && !probe.has("query-counted-jni"))
                || ((!probe.has("brain-csr") || !probe.has("brain-packed")) && !probe.has("brain-jni"))
                || (!probe.has("biological") && !probe.has("biological-jni")));
        boolean optionalUnavailable = loaded && ((!probe.has("pathfinder") && !probe.has("pathfinder-jni"))
                || (!probe.has("spawn") && !probe.has("spawn-jni")));
        String backend = !loaded ? "JAVA" : ffmCount == 0 ? optionalJava ? "JNI_JAVA" : "JNI"
                : ffmCount == 18 && !optionalJava ? "FFM"
                : optionalJava ? "MIXED_FFM_JNI_JAVA" : "MIXED_FFM_JNI";
        System.out.println("PASS backend=" + backend + " loaded=" + loaded + " ffmCapabilities=" + ffmCount
                + "/18 checks=" + probe.checks + " checksum=" + probe.checksum);
        if (optionalUnavailable) System.out.println("limits optional-native-only-entry=UNAVAILABLE (not Java parity)");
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
        report("query", backend("query"), "explicit FFM capability and unsorted automatic output parity asserted separately");
        report("query-counted", has("query") ? "FFM" : has("query-counted-jni") ? "JNI" : "JAVA",
                "capability, not selected backend; unsorted automatic output parity asserted separately");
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
                System.out.println("abi collision-gather production applied=" + applied + " order=" + (yzx ? "YZX" : "YXZ"));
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
        boolean jniAvailable = false;
        if (loaded) {
            try {
                same("biological-jni-abi-version", 5, jni(NativeBiologicalAi.class, "nativeAbiVersion"));
                jniAvailable = true;
            } catch (UnsatisfiedLinkError absent) {
                System.out.println("abi biological JNI entry absent: " + absent.getMessage());
            }
        }
        capability("biological-jni", jniAvailable);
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
        report("biological", has("biological") ? "FFM" : has("biological-jni") ? "JNI" : "JAVA_ABI_UNAVAILABLE",
                "profile + wolf species; actual DECIDE handle and JNI ABI gate asserted separately");
    }

    private void pathfinder() throws ReflectiveOperationException {
        capability("pathfinder", NativePathfinder.isFfmAvailable());
        boolean jniAvailable = false;
        if (loaded) {
            try {
                same("pathfinder-jni-abi", NativePathfinder.EXPECTED_NATIVE_ABI,
                        jni(NativePathfinder.class, "nativeAbiVersion"));
                jniAvailable = true;
            } catch (UnsatisfiedLinkError absent) {
                System.out.println("abi pathfinder JNI entry absent: " + absent.getMessage());
            }
        }
        capability("pathfinder-jni", jniAvailable);
        same("pathfinder-production-availability", has("pathfinder") || has("pathfinder-jni"),
                NativePathfinder.isAvailable());
        NativePathfinder.ForeignPathfinder foreign = has("pathfinder")
                ? field(NativePathfinder.class, "ForeignHolder", "BACKEND", NativePathfinder.ForeignPathfinder.class)
                : null;
        PathfinderFixture f = new PathfinderFixture(foreign, has("pathfinder-jni"));
        if (!NativePathfinder.isAvailable()) {
            same("pathfinder-unavailable-generation", 0L, NativePathfinder.createMirrorWorld());
            same("pathfinder-unavailable-covers", false, f.publicCovers(1));
            for (int mode = 0; mode < 3; ++mode) {
                final int searchMode = mode;
                rejectsPathfinder(() -> f.production(searchMode, 1, pathOutput()));
            }
            rejectsPathfinder(NativePathfinder::mirrorLifecycleDiagnostics);
            report("pathfinder", "UNAVAILABLE_REJECTION", "no Java search is substituted");
            return;
        }

        long[] baseline = NativePathfinder.mirrorLifecycleDiagnostics();
        same("pathfinder-diagnostics-width", 7, baseline.length);
        int[] flat = pathOutput();
        long flatHeader = f.direct(0, 0, false, flat);
        same("pathfinder-flat-nonempty", true, (int) flatHeader > 0);
        same("pathfinder-flat-reached", true, ((flatHeader >>> 32) & 1) != 0);
        if (foreign != null) {
            int[] ffm = pathOutput();
            same("pathfinder-flat-explicit-ffm-header", flatHeader, f.ffm(0, 0, false, ffm));
            same("pathfinder-flat-explicit-ffm-output", flat, ffm);
        }
        decodedPath("pathfinder-flat-production", flatHeader, flat, f.production(0, 0, pathOutput()));

        long jniWorld = has("pathfinder-jni") ? (long) jni(NativePathfinder.class, "nativeCreateMirrorWorld")
                : foreign.createWorld();
        long publicWorld = NativePathfinder.createMirrorWorld();
        try {
            same("pathfinder-generation-nonzero", true, jniWorld != 0 && publicWorld != 0);
            same("pathfinder-generation-distinct", true, jniWorld != publicWorld);
            for (boolean legacy : new boolean[] {false, true}) {
                int[] snapshot = pathOutput();
                long header = f.direct(1, jniWorld, legacy, snapshot);
                same("pathfinder-snapshot-nonempty-" + legacy, true, (int) header > 0);
                same("pathfinder-jni-upload-public-covers-" + legacy, true, f.publicCovers(jniWorld));
                if (foreign != null) {
                    same("pathfinder-jni-upload-ffm-covers-" + legacy, true, f.ffmCovers(jniWorld));
                    int[] mirror = pathOutput();
                    same("pathfinder-jni-upload-ffm-mirror-header-" + legacy, header,
                            f.ffm(2, jniWorld, false, mirror));
                    mirrorPath("pathfinder-jni-upload-ffm-mirror-output-" + legacy, snapshot, mirror);
                    int[] directMirror = pathOutput();
                    same("pathfinder-direct-mirror-header-" + legacy, header,
                            f.direct(2, jniWorld, false, directMirror));
                    same("pathfinder-mirror-transports-output-" + legacy, directMirror, mirror);
                    int[] ffmSnapshot = pathOutput();
                    same("pathfinder-ffm-snapshot-header-" + legacy, header,
                            f.ffm(1, publicWorld, legacy, ffmSnapshot));
                    same("pathfinder-ffm-snapshot-output-" + legacy, snapshot, ffmSnapshot);
                } else {
                    decodedPath("pathfinder-jni-production-snapshot-" + legacy, header, snapshot,
                            f.production(1, publicWorld, pathOutput()));
                }
                if (has("pathfinder-jni")) {
                    same("pathfinder-public-upload-jni-covers-" + legacy, true, f.jniCovers(publicWorld));
                    int[] mirror = pathOutput();
                    same("pathfinder-public-upload-jni-mirror-header-" + legacy, header,
                            f.jni(2, publicWorld, false, mirror));
                    mirrorPath("pathfinder-public-upload-jni-mirror-output-" + legacy, snapshot, mirror);
                }
                decodedPath("pathfinder-production-mirror-" + legacy, header, snapshot,
                        f.production(2, publicWorld, pathOutput()));
                decodedPath("pathfinder-production-snapshot-" + legacy, header, snapshot,
                        f.production(1, publicWorld, pathOutput()));

                NativePathfinder.invalidateStateMirror(publicWorld, f.minX, 0, f.minZ);
                same("pathfinder-public-invalidate-covers-" + legacy, false, f.publicCovers(publicWorld));
                same("pathfinder-public-invalidate-mirror-" + legacy, 0L,
                        f.direct(2, publicWorld, false, pathOutput()));
                same("pathfinder-invalidated-public-result-" + legacy, null,
                        f.production(2, publicWorld, pathOutput()));
                f.direct(1, publicWorld, legacy, pathOutput());
                if (foreign != null) foreign.invalidate(publicWorld, f.minX, 0, f.minZ);
                else jni(NativePathfinder.class, "nativeInvalidateStateMirror", publicWorld, f.minX, 0, f.minZ);
                same("pathfinder-direct-invalidate-covers-" + legacy, false, f.publicCovers(publicWorld));
            }
            // A different high 32-bit generation must not alias a live world's mirror.
            f.direct(1, publicWorld, false, pathOutput());
            long alias = publicWorld + (1L << 32);
            same("pathfinder-generation-high-bits", false, f.publicCovers(alias));
            same("pathfinder-generation-alias-rejected", 0L, f.direct(1, alias, false, pathOutput()));
            // Re-upload after probing another generation: the service keeps one mirror per thread.
            f.direct(1, publicWorld, false, pathOutput());
            if (foreign != null) foreign.invalidate(alias, f.minX, 0, f.minZ);
            else jni(NativePathfinder.class, "nativeInvalidateStateMirror", alias, f.minX, 0, f.minZ);
            same("pathfinder-alias-invalidation-isolated", true, f.publicCovers(publicWorld));
            if (foreign != null && has("pathfinder-jni")) {
                long ffmWorld = foreign.createWorld();
                try {
                    same("pathfinder-ffm-created-upload", true,
                            f.ffm(1, ffmWorld, false, pathOutput()) != 0L);
                    same("pathfinder-ffm-created-jni-covers", true, f.jniCovers(ffmWorld));
                    jni(NativePathfinder.class, "nativeRetireMirrorWorld", ffmWorld);
                    same("pathfinder-jni-retire-ffm-covers", false, f.ffmCovers(ffmWorld));
                    same("pathfinder-jni-retire-ffm-search", 0L, f.ffm(2, ffmWorld, false, pathOutput()));
                } finally {
                    foreign.retireWorld(ffmWorld);
                }
            }
            NativePathfinder.setEnabled(false);
            // Public diagnostics require enabled=true; inspect the real backend while disabled.
            long[] beforeDisabledRetire = foreign != null ? foreign.diagnostics()
                    : (long[]) jni(NativePathfinder.class, "nativeMirrorLifecycleDiagnostics");
            same("pathfinder-disabled-before-diagnostics-width", 7, beforeDisabledRetire.length);
            NativePathfinder.retireMirrorWorld(publicWorld);
            long[] afterDisabledRetire = foreign != null ? foreign.diagnostics()
                    : (long[]) jni(NativePathfinder.class, "nativeMirrorLifecycleDiagnostics");
            same("pathfinder-disabled-after-diagnostics-width", 7, afterDisabledRetire.length);
            same("pathfinder-retire-still-disabled", false, NativePathfinder.isEnabled());
            same("pathfinder-disabled-retire-live-world-count",
                    beforeDisabledRetire[0] - 1L, afterDisabledRetire[0]);
            same("pathfinder-disabled-retire-count",
                    beforeDisabledRetire[4] + 1L, afterDisabledRetire[4]);
        } finally {
            NativePathfinder.setEnabled(true);
            NativePathfinder.retireMirrorWorld(publicWorld);
            // Retire a JNI-created generation through FFM, and the other through JNI.
            if (foreign != null) foreign.retireWorld(jniWorld);
            else NativePathfinder.retireMirrorWorld(jniWorld);
            if (has("pathfinder-jni")) jni(NativePathfinder.class, "nativeRetireMirrorWorld", publicWorld);
        }
        same("pathfinder-retired-public-covers", false, f.publicCovers(publicWorld));
        same("pathfinder-cross-retired-covers", false, f.publicCovers(jniWorld));
        same("pathfinder-retired-snapshot", null, f.production(1, publicWorld, pathOutput()));
        same("pathfinder-retired-mirror", 0L, f.direct(2, publicWorld, false, pathOutput()));
        long[] after = NativePathfinder.mirrorLifecycleDiagnostics();
        same("pathfinder-no-live-world-leak", baseline[0], after[0]);
        if (has("pathfinder-jni")) same("pathfinder-jni-diagnostics", after,
                jni(NativePathfinder.class, "nativeMirrorLifecycleDiagnostics"));
        if (foreign != null) same("pathfinder-ffm-diagnostics", after, foreign.diagnostics());
        same("pathfinder-no-swallowed-native-error", false, staticBoolean(NativePathfinder.class, "nativeDisabled"));
        report("pathfinder", backend("pathfinder"),
                "flat/snapshot/mirror; both upload orders; shared 64-bit generation/invalidation/retirement");
    }

    private void decodedPath(String name, long header, int[] raw, NativePathfinder.PathResult result) {
        same(name + "-nonnull", true, result != null);
        int[] decoded = raw.clone();
        decoded[0] = (int) header;
        decoded[1] = (int) ((header >>> 32) & 1);
        decoded[2] = (int) (header >> 33);
        same(name + "-length", decoded[0], result.length());
        same(name + "-reached", decoded[1] != 0, result.reachedTarget());
        same(name + "-target", decoded[2], result.targetIndex());
        same(name + "-ordered-output-and-tail", decoded, result.encodedPath());
    }

    private void mirrorPath(String name, int[] snapshot, int[] mirror) {
        // Raw mirror output[0] is the visited-node count, not snapshot's untouched sentinel.
        same(name + "-visited-nonnegative", true, mirror[0] >= 0);
        int[] comparable = mirror.clone();
        comparable[0] = snapshot[0];
        same(name + "-coordinates-and-tail", snapshot, comparable);
    }

    private static int[] pathOutput() {
        int[] out = new int[3 + 512 * 3 + 5];
        Arrays.fill(out, 0x12345678);
        return out;
    }

    private static final class PathfinderFixture {
        final NativePathfinder.ForeignPathfinder foreign;
        final boolean jniAvailable;
        final int size = 7, minX = -17, minZ = -16, nodes = 512;
        final byte[] types = new byte[size * size];
        final float[] floors = new float[types.length];
        final int[] cells = new int[(size + 2) * (size + 2) * 3];
        final byte[] descriptorTypes = {(byte) PathType.BLOCKED.ordinal(),
                (byte) PathType.WALKABLE.ordinal(), (byte) PathType.OPEN.ordinal()};
        final float[] descriptorFloors = {1, 0, 0};
        final float[] malus = NativePathfinder.pathfindingMalusFor(PathType.values());
        final int[] tx = {minX + size - 1}, ty = {0}, tz = {minZ + size - 1};

        PathfinderFixture(NativePathfinder.ForeignPathfinder foreign, boolean jniAvailable) {
            this.foreign = foreign;
            this.jniAvailable = jniAvailable;
            Arrays.fill(types, (byte) PathType.WALKABLE.ordinal());
            int plane = (size + 2) * (size + 2);
            Arrays.fill(cells, plane, 2 * plane, 1);
            Arrays.fill(cells, 2 * plane, cells.length, 2);
        }

        long direct(int mode, long world, boolean legacy, int[] out) {
            return jniAvailable ? jni(mode, world, legacy, out) : ffm(mode, world, legacy, out);
        }

        long ffm(int mode, long world, boolean legacy, int[] out) {
            return foreign.search(mode, world, cells, mode == 0 ? types : descriptorTypes,
                    mode == 0 ? floors : descriptorFloors, 3,
                    minX - 1, -1, minZ - 1, size + 2, 3, size + 2,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, true, false, minX, 0, minZ,
                    false, false, false, false, -64, legacy, out);
        }

        long jni(int mode, long world, boolean legacy, int[] out) {
            if (mode == 0) return (long) EntityBackendProbe.jni(NativePathfinder.class, "nativeFindPath",
                    types, floors, minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128F, nodes, 0,
                    1, 1, 1F, 3, malus, 1.125F, 0.6F, false, false, false, false, -64, out);
            if (mode == 1) return (long) EntityBackendProbe.jni(NativePathfinder.class, "nativeFindPathFromStateSnapshot",
                    cells, descriptorTypes, descriptorFloors, 3,
                    minX - 1, -1, minZ - 1, size + 2, 3, size + 2,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128F, nodes, 0,
                    1, 1, 1F, 3, malus, 1.125F, 0.6F, true, false, minX, 0, minZ,
                    false, false, false, false, -64, world, legacy, out);
            return (long) EntityBackendProbe.jni(NativePathfinder.class, "nativeFindPathFromStateMirror",
                    world, minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128F, nodes, 0,
                    1, 1, 1F, 3, malus, 1.125F, 0.6F, true, false, minX, 0, minZ,
                    false, false, false, false, -64, out);
        }

        NativePathfinder.PathResult production(int mode, long world, int[] out) {
            if (mode == 0) return NativePathfinder.findPath(types, floors,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, false, false, false, false, -64, out);
            if (mode == 1) return NativePathfinder.findPathFromStateSnapshot(cells, descriptorTypes, descriptorFloors, 3,
                    minX - 1, -1, minZ - 1, size + 2, 3, size + 2,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, true, false, minX, 0, minZ,
                    false, false, false, false, -64, world, out);
            return NativePathfinder.findPathFromStateMirror(world,
                    minX, 0, minZ, size, 1, size, minX, 0, minZ, tx, ty, tz, 1, 128, nodes, 0,
                    1, 1, 1, 3, malus, 1.125F, 0.6F, true, false, minX, 0, minZ,
                    false, false, false, false, -64, out);
        }

        boolean publicCovers(long world) {
            return NativePathfinder.stateMirrorCovers(world, minX - 1, -1, minZ - 1, size + 2, 3, size + 2);
        }

        boolean ffmCovers(long world) {
            return foreign.covers(world, minX - 1, -1, minZ - 1, size + 2, 3, size + 2);
        }

        boolean jniCovers(long world) {
            return (boolean) EntityBackendProbe.jni(NativePathfinder.class, "nativeStateMirrorCovers",
                    world, minX - 1, -1, minZ - 1, size + 2, 3, size + 2);
        }
    }

    private void spawn() {
        NativeSpawnFilter.ForeignFilter foreign = NativeSpawnFilter.foreignFilter();
        capability("spawn", foreign != null);
        SpawnFixture f = new SpawnFixture();
        boolean jniAvailable = false;
        if (loaded) {
            try {
                long[] out = f.output();
                same("spawn-explicit-jni-count", 57, f.filter(1, null, out));
                same("spawn-explicit-jni-palette-bitmap-and-tail", f.nativeExpected(false), out);
                jniAvailable = true;
            } catch (UnsatisfiedLinkError absent) {
                System.out.println("abi spawn JNI entry absent: " + absent.getMessage());
            }
        }
        capability("spawn-jni", jniAvailable);
        for (boolean denyAll : new boolean[] {false, true}) {
            Arrays.fill(f.masks, denyAll ? 0 : -1L);
            long[] out = f.output();
            same("spawn-java-documented-no-palette-count-" + denyAll, 63, f.filter(0, null, out));
            same("spawn-java-documented-no-palette-bitmap-" + denyAll,
                    new long[] {-3L, 0, f.sentinel, f.sentinel}, out);
            if (has("spawn-jni")) {
                out = f.output();
                same("spawn-jni-count-" + denyAll, denyAll ? 0 : 57, f.filter(1, null, out));
                same("spawn-jni-oracle-" + denyAll, f.nativeExpected(denyAll), out);
            }
            if (foreign != null) {
                out = f.output();
                same("spawn-ffm-count-" + denyAll, denyAll ? 0 : 57, f.filter(2, foreign, out));
                same("spawn-ffm-oracle-" + denyAll, f.nativeExpected(denyAll), out);
            }
            out = f.output();
            if (loaded && !has("spawn") && !has("spawn-jni")) {
                try {
                    f.filter(3, null, out);
                    throw new AssertionError("Missing spawn JNI must not be reported as Java parity");
                } catch (UnsatisfiedLinkError absent) {
                    same("spawn-public-missing-jni-output-" + denyAll, f.output(), out);
                }
            } else {
                same("spawn-production-count-" + denyAll, loaded ? denyAll ? 0 : 57 : 63,
                        f.filter(3, null, out));
                same("spawn-production-bitmap-" + denyAll, loaded ? f.nativeExpected(denyAll)
                        : new long[] {-3L, 0, f.sentinel, f.sentinel}, out);
            }
        }
        report("spawn", !loaded ? "JAVA_WITHOUT_PALETTE" : has("spawn") ? "FFM"
                        : has("spawn-jni") ? "JNI" : "MISSING_JNI_REJECTION",
                "65 candidates, 9-bit storage, palette 0/63/64/65/127/128/191/192/255/256; deny-all oracle");
    }

    private static final class SpawnFixture {
        final long sentinel = 0x123456789abcdefL;
        final double[] xyz = new double[65 * 3], dims = new double[65 * 2];
        final long[][] storage = {new long[(4096 + 6) / 7]};
        final int[] bits = {9};
        final long[] masks = {-1L, -1L, -1L, -1L};
        final double[] entities = {-14.85, -15.85, -15.85, -14.65, -15.65, -15.65};
        final double[] players = {-16, -16, -16};

        SpawnFixture() {
            int[] palette = {0, 63, 64, 65, 127, 128, 191, 192, 255, 256};
            for (int i = 0; i < 65; ++i) {
                xyz[i * 3] = i == 64 ? 1000 : -16 + (i & 15) + 0.25;
                xyz[i * 3 + 1] = -15.75;
                xyz[i * 3 + 2] = -16 + (i >>> 4) + 0.25;
                dims[i * 2] = 0.2;
                dims[i * 2 + 1] = 0.4;
                storage[0][i / 7] |= (long) palette[i % palette.length] << ((i % 7) * 9);
            }
        }

        long[] output() { return new long[] {sentinel, sentinel, sentinel, sentinel}; }

        long[] nativeExpected(boolean denyAll) {
            long[] result = {0, 0, sentinel, sentinel};
            // Fixture truth: every tenth cell is palette 256, cell 1 is occupied,
            // candidate 64 is too far away; the other 57 pass an all-ones mask.
            if (!denyAll) for (int i = 0; i < 64; ++i) {
                if (i % 10 != 9 && i != 1) result[0] |= 1L << i;
            }
            return result;
        }

        int filter(int route, NativeSpawnFilter.ForeignFilter foreign, long[] out) {
            if (route == 0) return NativeSpawnFilter.javaFilter(xyz, 65, dims, storage, bits, masks, 1, -16,
                    entities, 1, players, 1, 10000, out);
            if (route == 1) return NativeSpawnFilter.nativeFilterCandidates(xyz, 65, dims, storage, bits, masks, 1, -16,
                    entities, 1, players, 1, 10000, out);
            if (route == 2) return foreign.filter(xyz, 65, dims, storage, bits, masks, 1, -16,
                    entities, 1, players, 1, 10000, out);
            return NativeSpawnFilter.filterCandidates(xyz, 65, dims, storage, bits, masks, 1, -16,
                    entities, 1, players, 1, 10000, out);
        }
    }

    private static Object jni(Class<?> owner, String name, Object... arguments) {
        try {
            for (Method method : owner.getDeclaredMethods()) {
                if (method.getName().equals(name)) {
                    method.setAccessible(true);
                    return method.invoke(null, arguments);
                }
            }
            throw new AssertionError("Missing JNI method: " + owner.getName() + "." + name);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new AssertionError(cause);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private void rejectsPathfinder(Runnable call) {
        try {
            call.run();
        } catch (IllegalStateException unavailable) {
            same("pathfinder-disabled-entry", "native pathfinder unavailable", unavailable.getMessage());
            return;
        }
        throw new AssertionError("Unavailable pathfinder entry must reject the operation");
    }

    private void capability(String name, boolean actual) {
        same("capability-" + name, expected.get(name), actual);
        if (capabilities.put(name, actual) != null) throw new AssertionError("Duplicate capability: " + name);
        System.out.println("capability " + name + " expected=" + expected.get(name) + " actual=" + actual + " PASS");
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
        System.out.println("verified " + name + " dispatch=" + backend + " parity=PASS detail=" + detail);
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
