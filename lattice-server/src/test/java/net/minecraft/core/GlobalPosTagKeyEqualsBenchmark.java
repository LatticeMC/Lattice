package net.minecraft.core;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;

/**
 * Real record equals on 2000 owners and 32 deterministic replay phases, without a server.
 * Compile once and use the same test classes with each frozen runtime jar first on the
 * classpath. Arguments: label expected-server-jar 5 9 iterations global|tag|mixed|all [reverse].
 * Zero iterations only calibrates to >=200ms CPU; take the maximum suggestion for each
 * case across before/after, then run both jars with that identical positive count in ABBA.
 * Every formal window must have >=100ms CPU and <=5s wall. Zero CPU is never a benefit.
 *
 * <p>Inputs cover record identity, shared components, distinct equal coordinates/identifiers,
 * changed components, dimensions/registries and live MutableBlockPos. All timed operations
 * use real GlobalPos/TagKey.equals, with independent generated-record parity outside timing.
 * Input construction, bootstrap, interning, full POI/holder lookups and world ticks are
 * excluded. Cases are synthetic distributions; their equal-weight average is not server CPU.
 */
@SuppressWarnings("deprecation")
public final class GlobalPosTagKeyEqualsBenchmark {
    private static final int OWNERS = 2_000;
    private static final int INPUT_PHASES = 16;
    private static final int PHASES = INPUT_PHASES * 2;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long TARGET_CPU_NS = 200_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final int MAX_ITERATIONS = 100_000_000;
    private static volatile long sink;

    private GlobalPosTagKeyEqualsBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 6 || args.length > 7) {
            throw new IllegalArgumentException(
                "label expected-server-jar 5 9 iterations global|tag|mixed|all [reverse]");
        }
        int warmup = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        int iterations = Integer.parseInt(args[4]);
        if (warmup != 5 || samples != 9 || iterations < 0 || iterations > MAX_ITERATIONS
                || (args.length == 7 && !args[6].equals("reverse"))) {
            throw new IllegalArgumentException("Require 5 warmup, 9 samples, 0..100000000 iterations and optional reverse");
        }
        List<String> cases = args[5].equals("all") ? List.of("global", "tag", "mixed") : List.of(args[5]);
        for (String name : cases) {
            if (!List.of("global", "tag", "mixed").contains(name)) {
                throw new IllegalArgumentException("Unknown case: " + name);
            }
        }
        if (args.length == 7) {
            cases = cases.reversed();
        }
        Path expected = Path.of(args[1]).toRealPath();
        for (Class<?> type : List.of(GlobalPos.class, TagKey.class, BlockPos.class, Vec3i.class,
                ResourceKey.class, Identifier.class)) {
            Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            if (!actual.equals(expected)) {
                throw new IllegalStateException(type.getName() + " loaded from " + actual + ", expected " + expected);
            }
        }
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        print("RECORD_EQUALS_CONFIG label=%s jar=%s java=%s vm=%s owners=%d phases=%d warmup=5 samples=9 "
                + "iterations=%d targetCpuNs=%d minCpuNs=%d maxWallNs=%d mode=%s",
            args[0], expected, System.getProperty("java.version"), System.getProperty("java.vm.name"),
            OWNERS, PHASES, iterations, TARGET_CPU_NS, MIN_CPU_NS, MAX_WALL_NS,
            iterations == 0 ? "calibration-only" : "fixed-ABBA-by-parent");
        for (String name : cases) {
            Fixture fixture = new Fixture(name);
            fixture.verify();
            if (iterations == 0) {
                calibrate(args[0], fixture, bean);
            } else {
                measure(args[0], fixture, bean, iterations, samples);
            }
        }
    }

    private static void calibrate(String label, Fixture fixture, ThreadMXBean bean) {
        int iterations = 64;
        for (int warmup = 0; warmup < 5; warmup++) {
            window(fixture, bean, iterations);
        }
        for (int attempt = 0; attempt < 16; attempt++) {
            Measurement result = window(fixture, bean, iterations);
            print("RECORD_EQUALS_CALIBRATE label=%s case=%s attempt=%d iterations=%d cpuMs=%.3f wallMs=%.3f checksum=%016x",
                label, fixture.name, attempt, iterations, result.cpu / 1_000_000.0,
                result.wall / 1_000_000.0, result.checksum);
            if (result.cpu >= TARGET_CPU_NS) {
                print("RECORD_EQUALS_SUGGEST label=%s case=%s iterations=%d "
                        + "useCommonMaximumAcrossFrozenJars=true formalMeasurements=false",
                    label, fixture.name, iterations);
                return;
            }
            if (iterations == MAX_ITERATIONS) {
                break;
            }
            double factor = result.cpu == 0 ? 4.0
                : Math.min(4.0, Math.max(1.25, 1.2 * TARGET_CPU_NS / result.cpu));
            iterations = (int) Math.min(MAX_ITERATIONS, Math.max(iterations + 1L, (long) Math.ceil(iterations * factor)));
        }
        throw new IllegalStateException("Cannot calibrate " + fixture.name + "; no valid CPU evidence");
    }

    private static void measure(String label, Fixture fixture, ThreadMXBean bean, int iterations, int samples) {
        for (int warmup = 0; warmup < 5; warmup++) {
            window(fixture, bean, iterations);
        }
        double[] cpu = new double[samples];
        double[] wall = new double[samples];
        double[] allocation = new double[samples];
        double operations = (double) iterations * OWNERS * fixture.comparisonsPerOwner();
        for (int sample = 0; sample < samples; sample++) {
            Measurement result = window(fixture, bean, iterations);
            if (result.cpu < MIN_CPU_NS) {
                throw new IllegalStateException("Rejected CPU sample: " + result.cpu
                    + "ns; use a larger identical iteration count for all frozen jars");
            }
            cpu[sample] = result.cpu / operations;
            wall[sample] = result.wall / operations;
            allocation[sample] = result.bytes / operations;
            print("RECORD_EQUALS_SAMPLE label=%s case=%s sample=%d iterations=%d comparisons=%.0f "
                    + "cpuMs=%.3f wallMs=%.3f cpuNsPerEquals=%.6f wallNsPerEquals=%.6f "
                    + "bytesPerEquals=%.6f checksum=%016x",
                label, fixture.name, sample + 1, iterations, operations, result.cpu / 1_000_000.0,
                result.wall / 1_000_000.0, cpu[sample], wall[sample], allocation[sample], result.checksum);
        }
        print("RECORD_EQUALS_MEDIAN label=%s case=%s iterations=%d cpuNsPerEquals=%.6f "
                + "wallNsPerEquals=%.6f bytesPerEquals=%.6f cpuMsPer2000Owners=%.6f",
            label, fixture.name, iterations, median(cpu), median(wall), median(allocation),
            median(cpu) * OWNERS * fixture.comparisonsPerOwner() / 1_000_000.0);
    }

    private static Measurement window(Fixture fixture, ThreadMXBean bean, int iterations) {
        fixture.reset();
        long expected = fixture.expected(iterations);
        long bytesBefore = bean.getCurrentThreadAllocatedBytes();
        long wallBefore = System.nanoTime();
        long cpuBefore = bean.getCurrentThreadCpuTime();
        long checksum = fixture.replay(iterations, wallBefore);
        long cpuAfter = bean.getCurrentThreadCpuTime();
        long wall = System.nanoTime() - wallBefore;
        long bytesAfter = bean.getCurrentThreadAllocatedBytes();
        sink = checksum;
        if (wall > MAX_WALL_NS || cpuBefore < 0 || cpuAfter < cpuBefore
                || bytesBefore < 0 || bytesAfter < bytesBefore) {
            throw new IllegalStateException("Invalid window: cpuBefore=" + cpuBefore + " cpuAfter=" + cpuAfter
                + " wallNs=" + wall + " bytesBefore=" + bytesBefore + " bytesAfter=" + bytesAfter);
        }
        if (checksum != expected) {
            throw new AssertionError("Checksum mismatch: case=" + fixture.name + " expected="
                + Long.toHexString(expected) + " actual=" + Long.toHexString(checksum));
        }
        return new Measurement(cpuAfter - cpuBefore, wall, bytesAfter - bytesBefore, checksum);
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    private static void print(String format, Object... args) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, args));
    }

    private record Measurement(long cpu, long wall, long bytes, long checksum) {
    }

    private record GlobalReference(ResourceKey<Level> dimension, BlockPos pos) {
    }

    private record TagReference(ResourceKey<? extends Registry<?>> registry, Identifier location) {
    }

    private static final class Fixture {
        final String name;
        final GlobalPos[][] globals;
        final GlobalPos[][] otherGlobals;
        final TagKey<?>[][] tags;
        final TagKey<?>[][] otherTags;
        final BlockPos.MutableBlockPos[] mutable = new BlockPos.MutableBlockPos[OWNERS];
        final int[][] movingOwners = new int[INPUT_PHASES][OWNERS / 8];
        final long[] expectedPhases = new long[PHASES];

        Fixture(String name) {
            this.name = name;
            globals = name.equals("tag") ? null : new GlobalPos[INPUT_PHASES][OWNERS];
            otherGlobals = globals == null ? null : new GlobalPos[INPUT_PHASES][OWNERS];
            tags = name.equals("global") ? null : new TagKey<?>[INPUT_PHASES][OWNERS];
            otherTags = tags == null ? null : new TagKey<?>[INPUT_PHASES][OWNERS];
            for (int owner = 0; owner < OWNERS; owner++) {
                mutable[owner] = new BlockPos.MutableBlockPos(owner, 64, -owner);
                for (int phase = 0; phase < INPUT_PHASES; phase++) {
                    int shape = Math.floorMod(owner * 17 + phase * 13, 8);
                    if (globals != null) {
                        BlockPos position = shape == 7 ? mutable[owner] : new BlockPos(owner, 64 + phase, -owner);
                        GlobalPos left = GlobalPos.of(Level.OVERWORLD, position);
                        GlobalPos right = switch (shape) {
                            case 0 -> left;
                            case 1 -> GlobalPos.of(Level.OVERWORLD, position);
                            case 2, 3 -> GlobalPos.of(Level.OVERWORLD, new BlockPos(owner, 64 + phase, -owner));
                            case 4 -> GlobalPos.of(Level.OVERWORLD, new BlockPos(owner + 1, 64 + phase, -owner));
                            case 5 -> GlobalPos.of(Level.NETHER, new BlockPos(owner, 64 + phase, -owner));
                            case 7 -> GlobalPos.of(Level.OVERWORLD, new BlockPos(owner, 64, -owner));
                            default -> GlobalPos.of(Level.OVERWORLD, new BlockPos(owner, 65 + phase, -owner));
                        };
                        globals[phase][owner] = left;
                        otherGlobals[phase][owner] = right;
                        if (shape == 7) {
                            movingOwners[phase][owner / 8] = owner;
                        }
                    }
                    if (tags != null) {
                        Identifier id = Identifier.parse("lattice:tag_" + owner + "_" + phase);
                        TagKey<?> left = new TagKey<>(Registries.BLOCK, id);
                        TagKey<?> right = switch (shape) {
                            case 0, 7 -> left;
                            case 1 -> new TagKey<>(Registries.BLOCK, id);
                            case 2, 3 -> new TagKey<>(Registries.BLOCK, Identifier.parse(id.toString()));
                            case 4, 6 -> new TagKey<>(Registries.BLOCK, Identifier.parse("lattice:other_" + owner));
                            default -> new TagKey<>(Registries.ITEM, Identifier.parse(id.toString()));
                        };
                        tags[phase][owner] = left;
                        otherTags[phase][owner] = right;
                    }
                }
            }
        }

        int comparisonsPerOwner() {
            return name.equals("mixed") ? 2 : 1;
        }

        void reset() {
            for (int owner = 0; owner < OWNERS; owner++) {
                mutable[owner].set(owner, 64, -owner);
            }
        }

        void verify() {
            reset();
            long matches = 0;
            boolean[][] globalExpected = globals == null ? null : new boolean[PHASES][OWNERS];
            boolean[][] tagExpected = tags == null ? null : new boolean[PHASES][OWNERS];
            for (int phase = 0; phase < PHASES; phase++) {
                int inputPhase = phase % INPUT_PHASES;
                int cycle = phase / INPUT_PHASES;
                long digest = 0;
                for (int owner = 0; owner < OWNERS; owner++) {
                    if (globals != null) {
                        GlobalPos left = globals[inputPhase][owner];
                        GlobalPos right = otherGlobals[inputPhase][owner];
                        // The oracle uses an immutable coordinate, independent of preparePhase.
                        BlockPos position = left.pos() == mutable[owner]
                            ? new BlockPos(owner, 64 + ((inputPhase & 1) ^ cycle), -owner) : left.pos();
                        boolean expected = new GlobalReference(left.dimension(), position)
                            .equals(new GlobalReference(right.dimension(), right.pos()));
                        globalExpected[phase][owner] = expected;
                        if (cycle == 1 && left.pos() == mutable[owner]
                                && expected == globalExpected[inputPhase][owner]) {
                            throw new AssertionError("Mutable oracle did not flip: " + phase + "/" + owner);
                        }
                        matches += expected ? 1 : 0;
                        digest += weight(owner, phase, expected, 1);
                    }
                    if (tags != null) {
                        TagKey<?> left = tags[inputPhase][owner];
                        TagKey<?> right = otherTags[inputPhase][owner];
                        boolean expected = new TagReference(left.registry(), left.location())
                            .equals(new TagReference(right.registry(), right.location()));
                        tagExpected[phase][owner] = expected;
                        matches += expected ? 1 : 0;
                        digest += weight(owner, phase, expected, 3);
                    }
                }
                expectedPhases[phase] = digest;
            }
            long total = (long) PHASES * OWNERS * comparisonsPerOwner();
            if (matches == 0 || matches == total) {
                throw new AssertionError("Mixed fixture must contain both equality outcomes");
            }
            long checksum = 0;
            boolean[] mutableFlipped = new boolean[OWNERS];
            for (int replayPhase = 0; replayPhase < PHASES * 2; replayPhase++) {
                int phase = replayPhase % PHASES;
                int inputPhase = phase % INPUT_PHASES;
                preparePhase(phase);
                for (int owner = 0; owner < OWNERS; owner++) {
                    if (globals != null) {
                        GlobalPos left = globals[inputPhase][owner];
                        boolean actual = left.equals(otherGlobals[inputPhase][owner]);
                        if (actual != globalExpected[phase][owner]) {
                            throw new AssertionError("GlobalPos parity: " + replayPhase + "/" + owner);
                        }
                        if (phase >= INPUT_PHASES && left.pos() == mutable[owner]) {
                            if (actual == globalExpected[inputPhase][owner]) {
                                throw new AssertionError("Mutable replay did not flip: " + replayPhase + "/" + owner);
                            }
                            mutableFlipped[owner] = true;
                        }
                        checksum += weight(owner, phase, actual, 1);
                    }
                    if (tags != null) {
                        boolean actual = tags[inputPhase][owner].equals(otherTags[inputPhase][owner]);
                        if (actual != tagExpected[phase][owner]) {
                            throw new AssertionError("TagKey parity: " + replayPhase + "/" + owner);
                        }
                        checksum += weight(owner, phase, actual, 3);
                    }
                }
            }
            if (globals != null) {
                for (int owner = 0; owner < OWNERS; owner++) {
                    if (!mutableFlipped[owner]) {
                        throw new AssertionError("Mutable owner was not checked across cycles: " + owner);
                    }
                }
            }
            if (checksum != expected(PHASES * 2)) {
                throw new AssertionError("Parity replay checksum mismatch: " + name);
            }
            reset();
            if (replay(PHASES * 2, System.nanoTime()) != checksum) {
                throw new AssertionError("Timed replay checksum mismatch: " + name);
            }
            print("RECORD_EQUALS_PARITY case=%s comparisons=%d matches=%d mismatches=%d phaseChecksums=%s",
                name, total, matches, total - matches, Arrays.toString(expectedPhases));
            reset();
        }

        private void preparePhase(int phase) {
            if (globals != null) {
                int inputPhase = phase & (INPUT_PHASES - 1);
                int cycle = phase / INPUT_PHASES;
                for (int owner : movingOwners[inputPhase]) {
                    mutable[owner].set(owner, 64 + ((inputPhase & 1) ^ cycle), -owner);
                }
            }
        }

        long expected(int iterations) {
            long cycle = 0;
            for (long phase : expectedPhases) {
                cycle += phase;
            }
            long result = cycle * (iterations / PHASES);
            for (int phase = 0; phase < iterations % PHASES; phase++) {
                result += expectedPhases[phase];
            }
            return result;
        }

        long replay(int iterations, long wallStart) {
            long checksum = 0;
            for (int iteration = 0; iteration < iterations; iteration++) {
                if ((iteration & 255) == 0 && System.nanoTime() - wallStart > MAX_WALL_NS) {
                    throw new IllegalStateException("Window exceeded 5s; reduce the common iteration count");
                }
                int phase = iteration & (PHASES - 1);
                preparePhase(phase);
                int inputPhase = phase & (INPUT_PHASES - 1);
                if (globals != null) {
                    GlobalPos[] left = globals[inputPhase];
                    GlobalPos[] right = otherGlobals[inputPhase];
                    for (int owner = 0; owner < OWNERS; owner++) {
                        checksum += weight(owner, phase, left[owner].equals(right[owner]), 1);
                    }
                }
                if (tags != null) {
                    TagKey<?>[] left = tags[inputPhase];
                    TagKey<?>[] right = otherTags[inputPhase];
                    for (int owner = 0; owner < OWNERS; owner++) {
                        checksum += weight(owner, phase, left[owner].equals(right[owner]), 3);
                    }
                }
            }
            return checksum;
        }

        private static long weight(int owner, int phase, boolean equal, int family) {
            return ((long) (owner + 1) * 31 + phase * 17L + family) * (equal ? 3L : -5L);
        }
    }
}
