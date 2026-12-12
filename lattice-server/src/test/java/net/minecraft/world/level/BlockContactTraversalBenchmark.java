package net.minecraft.world.level;

import com.sun.management.ThreadMXBean;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** 通过同一入口测量两个 JVM 中的生产 BlockGetter。预建的移动来自合成分布。 */
public final class BlockContactTraversalBenchmark {
    private static final String PREFIX = "blockContactBench.";
    private static final int GROUPS = 25;
    private static final int VILLAGERS_PER_GROUP = 80;
    private static final int VILLAGERS = GROUPS * VILLAGERS_PER_GROUP;
    private static final int TICKS = 5;
    private static final int STEP_BUDGET = 16;
    private static final long SEED = 0x25_2000_0192L;
    // 与成年 EntityType.VILLAGER 的宽、高一致。
    private static final EntityDimensions VILLAGER = EntityDimensions.fixed(0.6F, 1.95F);
    private static final List<Profile> PROFILES = List.of(
        new Profile("mixed", 575, 200, 1_040, 100),
        new Profile("mostly-still", 1_760, 40, 140, 20)
    );

    private BlockContactTraversalBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        String selection = System.getProperty(PREFIX + "case", "all");
        List<Profile> profiles = PROFILES.stream().filter(profile -> selection.equals("all") || selection.equals(profile.name())).toList();
        if (args.length != 0 || profiles.isEmpty()) {
            throw new IllegalArgumentException("Use -DblockContactBench.case=all|mixed|mostly-still");
        }

        int batches = Math.max(1, positiveProperty("rounds", 1_000_000) / (VILLAGERS * TICKS));
        int warmup = positiveProperty("warmup", 6);
        int samples = positiveProperty("samples", 11);
        ThreadMXBean bean = measurementBean();
        printSources();

        String output = System.getProperty(PREFIX + "output");
        try (BufferedWriter csv = output == null ? null : Files.newBufferedWriter(
            Path.of(output), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
        )) {
            write(csv, "case,sample,ns_op,cpu_ns_op,bytes_op,checksum,ops,calls,visits,early_stops");
            for (Profile profile : profiles) {
                benchmark(profile, batches, warmup, samples, bean, csv);
            }
        }
    }

    private static void printSources() throws Exception {
        Path production = sourceOf(BlockGetter.class);
        Path harness = sourceOf(BlockContactTraversalBenchmark.class);
        String baseline = System.getProperty(PREFIX + "baselineJar");
        Path expected = baseline == null ? harness : Path.of(baseline).toRealPath();
        if ((baseline != null || Files.isRegularFile(harness)) && !production.equals(expected)) {
            throw new IllegalStateException("BlockGetter expected from " + expected + ", loaded from " + production);
        }
        String digest;
        try (var bytecode = BlockGetter.class.getResourceAsStream("BlockGetter.class")) {
            if (bytecode == null) {
                throw new IllegalStateException("BlockGetter bytecode resource is missing");
            }
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytecode.readAllBytes()));
        }
        System.out.printf("BLOCK_CONTACT_SOURCE java=%s production=%s sha256=%s harness=%s%n", Runtime.version(), production, digest, harness);
    }

    private static Path sourceOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
    }

    private static int positiveProperty(String key, int fallback) {
        int value = Integer.parseInt(System.getProperty(PREFIX + key, Integer.toString(fallback)));
        if (value <= 0) {
            throw new IllegalArgumentException(PREFIX + key + " must be positive");
        }
        return value;
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isThreadAllocatedMemorySupported() || !bean.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Current-thread CPU time and allocations are required");
        }
        bean.setThreadAllocatedMemoryEnabled(true);
        bean.setThreadCpuTimeEnabled(true);
        if (bean.getCurrentThreadCpuTime() < 0 || bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) < 0) {
            throw new IllegalStateException("Current-thread CPU time or allocations could not be enabled");
        }
        return bean;
    }

    private static void benchmark(Profile profile, int batches, int warmup, int samples, ThreadMXBean bean, BufferedWriter csv) throws IOException {
        Move[] moves = fixture(profile);
        long operations = (long)moves.length * batches;
        RecordingVisitor visitor = new RecordingVisitor();
        Observation expected = run(moves, batches, visitor);
        check(expected.visits() > 0 && expected.calls() >= operations, "Empty or incomplete workload");
        long warmupStart = System.nanoTime();
        for (int batch = 0; batch < warmup || System.nanoTime() - warmupStart < 750_000_000L; batch++) {
            check(expected.equals(run(moves, batches, visitor)), "Workload changed during warmup");
        }

        long thread = Thread.currentThread().threadId();
        double[] elapsedTimes = new double[samples];
        double[] cpuTimes = new double[samples];
        double[] allocatedBytes = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            long allocatedBefore = bean.getThreadAllocatedBytes(thread);
            long cpuBefore = bean.getCurrentThreadCpuTime();
            long start = System.nanoTime();
            Observation observed = run(moves, batches, visitor);
            long elapsed = System.nanoTime() - start;
            long cpu = bean.getCurrentThreadCpuTime() - cpuBefore;
            long allocated = bean.getThreadAllocatedBytes(thread) - allocatedBefore;
            check(expected.equals(observed), "Visit sequence or work count changed");
            elapsedTimes[sample] = (double)elapsed / operations;
            cpuTimes[sample] = (double)cpu / operations;
            allocatedBytes[sample] = (double)allocated / operations;
            writeSample(csv, profile.name(), Integer.toString(sample), elapsedTimes[sample], cpuTimes[sample], allocatedBytes[sample], operations, observed);
        }
        writeSample(csv, profile.name(), "median", median(elapsedTimes), median(cpuTimes), median(allocatedBytes), operations, expected);
    }

    private static Move[] fixture(Profile profile) {
        SplittableRandom random = new SplittableRandom(SEED);
        Move[] moves = new Move[TICKS * VILLAGERS];
        int[] counts = new int[Motion.values().length];
        int[] footprints = new int[6];
        for (int tick = 0; tick < TICKS; tick++) {
            for (int villager = 0; villager < VILLAGERS; villager++) {
                int group = villager / VILLAGERS_PER_GROUP;
                int slot = villager % VILLAGERS_PER_GROUP;
                int originX = -176 + group % 5 * 80;
                int originZ = -176 + group / 5 * 80;
                // 同一 tick 内轮换各类移动，保持每种移动的数量及围栏遍历顺序固定。
                Motion motion = profile.select((villager * 997 + tick * 173) % VILLAGERS);
                int horizontal = random.nextInt(100);
                boolean spansX = horizontal >= 73 || horizontal >= 22 && random.nextBoolean();
                boolean spansZ = horizontal >= 73 || horizontal >= 22 && !spansX;
                double x = originX + 3 + slot % 10 * 3 + fraction(random, spansX);
                double z = originZ + 4 + slot / 10 * 4 + fraction(random, spansZ);
                double y = random.nextInt(VILLAGERS) < 575 ? -59.5 : -60.0;
                Move move = makeMove(motion, new Vec3(x, y, z), originX, originZ, random);
                moves[tick * VILLAGERS + villager] = move;
                counts[motion.ordinal()]++;
                AABB box = move.stationaryEnd().box();
                int xSpan = Mth.floor(box.maxX) - Mth.floor(box.minX);
                int ySpan = Mth.floor(box.maxY) - Mth.floor(box.minY);
                int zSpan = Mth.floor(box.maxZ) - Mth.floor(box.minZ);
                footprints[(ySpan - 1) * 3 + xSpan + zSpan]++;
            }
        }
        System.out.printf("BLOCK_CONTACT_FIXTURE case=%s ticks=%d villagers_per_tick=%d still/cardinal/axis-split/diagonal/crossing=%s "
            + "two-then-three-layer-boxes_by_horizontal_cells_1/2/4=%s%n",
            profile.name(), TICKS, VILLAGERS, Arrays.toString(counts), Arrays.toString(footprints));
        return moves;
    }

    private static double fraction(SplittableRandom random, boolean spans) {
        if (!spans) {
            return random.nextDouble(0.33, 0.67);
        }
        double nearEdge = random.nextDouble(0.04, 0.27);
        return random.nextBoolean() ? nearEdge : 1.0 - nearEdge;
    }

    private static Move makeMove(Motion motion, Vec3 to, int originX, int originZ, SplittableRandom random) {
        if (motion == Motion.STILL) {
            Sweep sweep = new Sweep(to, to);
            return new Move(new Sweep[]{sweep}, sweep);
        }

        double speed = random.nextInt(8) == 0 ? random.nextDouble(0.11, 0.24) : random.nextDouble(0.02, 0.09);
        Vec3 requested;
        if (motion == Motion.CARDINAL || motion == Motion.CROSSING) {
            boolean alongX = random.nextBoolean();
            double distance = random.nextBoolean() ? speed : -speed;
            if (motion == Motion.CROSSING) {
                double axis = alongX ? to.x : to.z;
                double boundary = random.nextBoolean() ? (alongX ? originX : originZ) + 16 : Mth.floor(axis);
                double destination = boundary - Math.copySign(VILLAGER.width() / 2.0F, distance) + distance * 0.5;
                to = alongX ? new Vec3(destination, to.y, to.z) : new Vec3(to.x, to.y, destination);
            }
            requested = alongX ? new Vec3(distance, 0.0, 0.0) : new Vec3(0.0, 0.0, distance);
        } else {
            double angle = random.nextDouble(2.0 * Math.PI);
            double dy = random.nextInt(16) == 0 ? (random.nextBoolean() ? 0.25 : -0.25) : 0.0;
            requested = new Vec3(speed * Math.cos(angle), dy, speed * Math.sin(angle));
        }

        Vec3 from = to.subtract(requested);
        Sweep stationaryEnd = new Sweep(to, to);
        if (motion != Motion.AXIS_SPLIT) {
            return new Move(new Sweep[]{new Sweep(from, to)}, stationaryEnd);
        }

        // 和 Entity.checkInsideBlocks 一样，用请求方向选轴，再按实际位移拆段。
        Vec3 delta = to.subtract(from);
        List<Sweep> sweeps = new ArrayList<>(3);
        Vec3 previous = from;
        for (Direction.Axis axis : Direction.axisStepOrder(requested)) {
            double distance = delta.get(axis);
            if (distance != 0.0) {
                Vec3 next = previous.relative(axis.getPositive(), distance);
                sweeps.add(new Sweep(previous, next));
                previous = next;
            }
        }
        return new Move(sweeps.toArray(Sweep[]::new), stationaryEnd);
    }

    private static Observation run(Move[] moves, int batches, RecordingVisitor visitor) {
        visitor.reset();
        long calls = 0;
        long earlyStops = 0;
        for (int batch = 0; batch < batches; batch++) {
            for (Move move : moves) {
                int remainingSteps = STEP_BUDGET;
                for (Sweep sweep : move.sweeps()) {
                    if (!sweep.visit(remainingSteps, visitor)) {
                        earlyStops++;
                    }
                    calls++;
                    remainingSteps -= visitor.lastStep + 1;
                }
                if (remainingSteps <= 0) {
                    if (!move.stationaryEnd().visit(1, visitor)) {
                        earlyStops++;
                    }
                    calls++;
                }
            }
        }
        long checksum = ((visitor.checksum * 31 + calls) * 31 + visitor.visits) * 31 + earlyStops;
        return new Observation(checksum, calls, visitor.visits, earlyStops);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static double median(double[] values) {
        Arrays.sort(values);
        int middle = values.length / 2;
        return values.length % 2 == 0 ? (values[middle - 1] + values[middle]) * 0.5 : values[middle];
    }

    private static void writeSample(
        BufferedWriter csv, String name, String sample, double wall, double cpu, double bytes, long operations, Observation result
    ) throws IOException {
        write(csv, String.format(Locale.ROOT, "%s,%s,%.6f,%.6f,%.6f,%016x,%d,%d,%d,%d",
            name, sample, wall, cpu, bytes, result.checksum(), operations, result.calls(), result.visits(), result.earlyStops()));
    }

    private static void write(BufferedWriter csv, String line) throws IOException {
        System.out.println(line);
        if (csv != null) {
            csv.write(line);
            csv.newLine();
        }
    }

    private enum Motion {
        STILL, CARDINAL, AXIS_SPLIT, DIAGONAL, CROSSING
    }

    private record Profile(String name, int still, int cardinal, int split, int diagonal) {
        Motion select(int slot) {
            if (slot < still) {
                return Motion.STILL;
            } else if (slot < still + cardinal) {
                return Motion.CARDINAL;
            } else if (slot < still + cardinal + split) {
                return Motion.AXIS_SPLIT;
            } else if (slot < still + cardinal + split + diagonal) {
                return Motion.DIAGONAL;
            }
            return Motion.CROSSING;
        }
    }

    private record Sweep(Vec3 from, Vec3 to, AABB box) {
        Sweep(Vec3 from, Vec3 to) {
            this(from, to, VILLAGER.makeBoundingBox(to).deflate(1.0E-5F));
        }

        boolean visit(int budget, RecordingVisitor visitor) {
            visitor.budget = budget;
            visitor.lastStep = 0;
            boolean completed = BlockGetter.forEachBlockIntersectedBetween(from, to, box, visitor);
            visitor.checksum = visitor.checksum * 31 + (completed ? 1 : 0);
            return completed;
        }
    }

    private record Move(Sweep[] sweeps, Sweep stationaryEnd) {
    }

    private record Observation(long checksum, long calls, long visits, long earlyStops) {
    }

    private static final class RecordingVisitor implements BlockGetter.BlockStepVisitor {
        private int budget;
        private int lastStep;
        private long checksum;
        private long visits;

        void reset() {
            this.checksum = SEED;
            this.visits = 0;
        }

        @Override
        public boolean visit(BlockPos pos, int step) {
            this.checksum = Long.rotateLeft(this.checksum, 7) ^ (pos.asLong() * 31 + step);
            this.visits++;
            if (step >= this.budget) {
                return false;
            }
            this.lastStep = step;
            return true;
        }
    }
}
