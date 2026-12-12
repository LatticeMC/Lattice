package com.latticemc.lattice.benchmark;

import com.latticemc.lattice.nativelib.NativeCollisionSweep;
import com.sun.management.ThreadMXBean;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.VarLong;
import net.minecraft.world.phys.AABB;

/** Hand-rolled harness; no JMH. Measures representative Leaf porting optimizations. */
public final class LeafPortingBenchmark {
    private static final ThreadMXBean ALLOCATIONS =
        (ThreadMXBean)ManagementFactory.getThreadMXBean();
    private static final long[] LONG_VALUES = {
        0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0102_0304_0506_0708L
    };
    private static final long[] LONG_ARRAY_VALUES = new long[2048];
    private static final int[] INT_VALUES = {0, 1, 127, 128, 16_383, 1 << 20, -1};
    private static final int[] VARINT_REALISTIC_VALUES = buildVarIntRealisticValues();
    private static final long[] VARLONG_REALISTIC_VALUES = buildVarLongRealisticValues();
    private static final ByteBuf VARINT_BUFFER = Unpooled.buffer(65536, 65536);
    private static final ByteBuf VARLONG_BUFFER = Unpooled.buffer(131072, 131072);
    private static final ByteBuf LONG_ARRAY_BUFFER = Unpooled.buffer(32768, 32768);
    private static final FriendlyByteBuf LONG_ARRAY_FRIENDLY = new FriendlyByteBuf(LONG_ARRAY_BUFFER);
    private static final List<AABB> COLLISION_BOXES = buildCollisionBoxes(32);
    private static final int[] SAMPLER_WORK = buildSamplerWork();
    private static final Set<Object> NETWORK_PLAYERS = buildNetworkPlayers(16);
    private static final List<Object> NETWORK_SEEN_BY = buildNetworkSeenBy(NETWORK_PLAYERS, false);
    private static final List<Object> NETWORK_SEEN_BY_STALE = buildNetworkSeenBy(NETWORK_PLAYERS, true);
    private static final List<Object> NETWORK_SEEN_BY_STALE_FIRST = buildNetworkSeenByFirst(NETWORK_PLAYERS);

    static {
        for (int i = 0; i < LONG_ARRAY_VALUES.length; i++) {
            LONG_ARRAY_VALUES[i] = 0x0102_0304_0506_0708L * (i + 1L);
        }
    }

    private static volatile Object sink;
    private static volatile long checksum;

    private LeafPortingBenchmark() {
    }

    public static void main(String[] args) {
        if (!ALLOCATIONS.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread allocation measurement is unavailable");
        }
        ALLOCATIONS.setThreadAllocatedMemoryEnabled(true);

        int warmup = Integer.getInteger("leafBench.warmup", 2_000);
        int rounds = Integer.getInteger("leafBench.rounds", 5_000);
        int samples = Integer.getInteger("leafBench.samples", 7);
        String only = System.getProperty("leafBench.case", "all");
        validateUnrolledWrites();

        if (only.equals("all") || only.equals("varint")) {
            report("varint", warmup, rounds, samples, LeafPortingBenchmark::baselineVarInt, LeafPortingBenchmark::optimizedVarInt);
        }
        if (only.equals("all") || only.equals("varlong")) {
            report("varlong", warmup, rounds, samples, LeafPortingBenchmark::baselineVarLong, LeafPortingBenchmark::optimizedVarLong);
        }
        if (only.equals("all") || only.equals("long-array")) {
            report("long-array", warmup, rounds, samples, LeafPortingBenchmark::baselineLongArray, LeafPortingBenchmark::optimizedLongArray);
        }
        if (only.equals("all") || only.equals("world-uuid")) {
            WorldUuidLookup uuid = new WorldUuidLookup(256);
            report("world-uuid", warmup, rounds, samples, uuid::baseline, uuid::optimized);
        }
        if (only.equals("all") || only.equals("effect-lookup")) {
            EffectLookup effects = new EffectLookup();
            report("effect-lookup", warmup, rounds, samples, effects::baseline, effects::optimized);
        }
        if (only.equals("all") || only.equals("world-map")) {
            WorldNameLookup names = new WorldNameLookup(256);
            report("world-map", warmup, rounds, samples, names::baseline, names::optimized);
        }
        if (only.equals("all") || only.equals("varint-paths")) {
            reportVarIntPath("varint/1-byte", 127, warmup, rounds, samples);
            reportVarIntPath("varint/2-byte", 16_383, warmup, rounds, samples);
            reportVarIntPath("varint/3-byte", 2_097_151, warmup, rounds, samples);
            reportVarIntPath("varint/4-byte", 268_435_455, warmup, rounds, samples);
            reportVarIntPath("varint/5-byte", -1, warmup, rounds, samples);
        }
        if (only.equals("all") || only.equals("varlong-paths")) {
            reportVarLongPath("varlong/1-byte", 127L, warmup, rounds, samples);
            reportVarLongPath("varlong/2-byte", 16_383L, warmup, rounds, samples);
            reportVarLongPath("varlong/3-byte", 2_097_151L, warmup, rounds, samples);
            reportVarLongPath("varlong/negative-10-byte", -1L, warmup, rounds, samples);
        }
        if (only.equals("varint-alternatives")) {
            reportVarIntAlternative("varint/3-byte", 2_097_151, warmup, rounds, samples);
            reportVarIntAlternative("varint/4-byte", 268_435_455, warmup, rounds, samples);
            reportVarIntAlternative("varint/5-byte", -1, warmup, rounds, samples);
        }
        if (only.equals("varlong-alternatives")) {
            reportVarLongAlternative("varlong/3-byte", 2_097_151L, warmup, rounds, samples);
            reportVarLongAlternative("varlong/5-byte", 1L << 28, warmup, rounds, samples);
            reportVarLongAlternative("varlong/9-byte", 1L << 56, warmup, rounds, samples);
            reportVarLongAlternative("varlong/negative-10-byte", -1L, warmup, rounds, samples);
        }
        if (only.equals("varint-realistic")) {
            report("varint/realistic baseline-vs-current", warmup, rounds, samples, LeafPortingBenchmark::baselineVarIntRealistic, LeafPortingBenchmark::currentVarIntRealistic);
            report("varint/realistic current-vs-unrolled", warmup, rounds, samples, LeafPortingBenchmark::currentVarIntRealistic, LeafPortingBenchmark::unrolledVarIntRealistic);
        }
        if (only.equals("varlong-realistic")) {
            report("varlong/realistic baseline-vs-current", warmup, rounds, samples, LeafPortingBenchmark::baselineVarLongRealistic, LeafPortingBenchmark::currentVarLongRealistic);
            report("varlong/realistic current-vs-unrolled", warmup, rounds, samples, LeafPortingBenchmark::currentVarLongRealistic, LeafPortingBenchmark::unrolledVarLongRealistic);
        }
        if (only.equals("all") || only.equals("query-marshal")) {
            report("query/marshal-8", warmup, rounds, samples, () -> baselineQueryMarshal(8), () -> optimizedQueryMarshal(8));
            report("query/marshal-32", warmup, rounds, samples, () -> baselineQueryMarshal(32), () -> optimizedQueryMarshal(32));
        }
        if (only.equals("all") || only.equals("sampler-gate")) {
            report("sampler/gate", warmup, rounds, samples, LeafPortingBenchmark::baselineSamplerGate, LeafPortingBenchmark::optimizedSamplerGate);
        }
        if (only.equals("all") || only.equals("collision-share")) {
            report("collision/share-8", warmup, rounds, samples, () -> baselineCollisionShare(8), () -> optimizedCollisionShare(8));
            report("collision/share-32", warmup, rounds, samples, () -> baselineCollisionShare(32), () -> optimizedCollisionShare(32));
        }
        if (only.equals("all") || only.equals("network-alloc")) {
            report("network/action-cas", warmup, rounds, samples, LeafPortingBenchmark::baselineActionCas, LeafPortingBenchmark::optimizedActionCas);
            report("network/cleanup-no-stale", warmup, rounds, samples, LeafPortingBenchmark::baselineCleanupNoStale, LeafPortingBenchmark::optimizedCleanupNoStale);
            report("network/cleanup-stale", warmup, rounds, samples, LeafPortingBenchmark::baselineCleanupStale, LeafPortingBenchmark::optimizedCleanupStale);
            report("network/cleanup-stale-first", warmup, rounds, samples, LeafPortingBenchmark::baselineCleanupStaleFirst, LeafPortingBenchmark::optimizedCleanupStaleFirst);
        }
        if (only.equals("all") || only.equals("world-map-ops")) {
            WorldNameLookup names = new WorldNameLookup(256);
            report("world-map/put", warmup, rounds, samples, names::baselinePut, names::optimizedPut);
            report("world-map/remove-reinsert", warmup, rounds, samples, names::baselineRemoveReinsert, names::optimizedRemoveReinsert);
            report("world-map/iterate", warmup, rounds, samples, names::baselineIterate, names::optimizedIterate);
            report("world-map/entry-view", warmup, rounds, samples, names::baselineIterate, names::optimizedEntrySetIterate);
            report("world-map/values-copy", warmup, rounds, samples, names::baselineValuesCopy, names::optimizedValuesCopy);
        }

        System.out.printf(Locale.ROOT, "result=success blackhole=%d%n", checksum);
    }

    private static void report(String name, int warmup, int rounds, int samples, Runnable baseline, Runnable optimized) {
        for (int i = 0; i < warmup; i++) {
            baseline.run();
            optimized.run();
        }

        double[] baselineNs = new double[samples];
        double[] optimizedNs = new double[samples];
        double[] baselineBytes = new double[samples];
        double[] optimizedBytes = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            if ((sample & 1) == 0) {
                measure(baseline, rounds, baselineNs, baselineBytes, sample);
                measure(optimized, rounds, optimizedNs, optimizedBytes, sample);
            } else {
                measure(optimized, rounds, optimizedNs, optimizedBytes, sample);
                measure(baseline, rounds, baselineNs, baselineBytes, sample);
            }
        }

        Arrays.sort(baselineNs);
        Arrays.sort(optimizedNs);
        Arrays.sort(baselineBytes);
        Arrays.sort(optimizedBytes);
        double baselineMid = baselineNs[samples / 2];
        double optimizedMid = optimizedNs[samples / 2];
        System.out.printf(
            Locale.ROOT,
            "%s baseline_ns=%.3f optimized_ns=%.3f ratio=%.3f baseline_B=%.3f optimized_B=%.3f%n",
            name,
            baselineMid,
            optimizedMid,
            baselineMid / optimizedMid,
            baselineBytes[samples / 2],
            optimizedBytes[samples / 2]
        );
    }

    private static void reportVarIntPath(String name, int value, int warmup, int rounds, int samples) {
        report(
            name,
            warmup,
            rounds,
            samples,
            () -> {
                VARINT_BUFFER.clear();
                writeVarIntBaseline(VARINT_BUFFER, value);
                checksum += VARINT_BUFFER.writerIndex();
            },
            () -> {
                VARINT_BUFFER.clear();
                VarInt.write(VARINT_BUFFER, value);
                checksum += VARINT_BUFFER.writerIndex();
            }
        );
    }

    private static void reportVarLongPath(String name, long value, int warmup, int rounds, int samples) {
        report(
            name,
            warmup,
            rounds,
            samples,
            () -> {
                VARLONG_BUFFER.clear();
                writeVarLongBaseline(VARLONG_BUFFER, value);
                checksum += VARLONG_BUFFER.writerIndex();
            },
            () -> {
                VARLONG_BUFFER.clear();
                VarLong.write(VARLONG_BUFFER, value);
                checksum += VARLONG_BUFFER.writerIndex();
            }
        );
    }

    private static void reportVarIntAlternative(String name, int value, int warmup, int rounds, int samples) {
        report(
            name + " baseline-vs-unrolled",
            warmup,
            rounds,
            samples,
            () -> {
                VARINT_BUFFER.clear();
                writeVarIntBaseline(VARINT_BUFFER, value);
                checksum += VARINT_BUFFER.writerIndex();
            },
            () -> {
                VARINT_BUFFER.clear();
                writeVarIntUnrolled(VARINT_BUFFER, value);
                checksum += VARINT_BUFFER.writerIndex();
            }
        );
        report(
            name + " current-vs-unrolled",
            warmup,
            rounds,
            samples,
            () -> {
                VARINT_BUFFER.clear();
                VarInt.write(VARINT_BUFFER, value);
                checksum += VARINT_BUFFER.writerIndex();
            },
            () -> {
                VARINT_BUFFER.clear();
                writeVarIntUnrolled(VARINT_BUFFER, value);
                checksum += VARINT_BUFFER.writerIndex();
            }
        );
    }

    private static void reportVarLongAlternative(String name, long value, int warmup, int rounds, int samples) {
        report(
            name + " baseline-vs-unrolled",
            warmup,
            rounds,
            samples,
            () -> {
                VARLONG_BUFFER.clear();
                writeVarLongBaseline(VARLONG_BUFFER, value);
                checksum += VARLONG_BUFFER.writerIndex();
            },
            () -> {
                VARLONG_BUFFER.clear();
                writeVarLongUnrolled(VARLONG_BUFFER, value);
                checksum += VARLONG_BUFFER.writerIndex();
            }
        );
        report(
            name + " current-vs-unrolled",
            warmup,
            rounds,
            samples,
            () -> {
                VARLONG_BUFFER.clear();
                VarLong.write(VARLONG_BUFFER, value);
                checksum += VARLONG_BUFFER.writerIndex();
            },
            () -> {
                VARLONG_BUFFER.clear();
                writeVarLongUnrolled(VARLONG_BUFFER, value);
                checksum += VARLONG_BUFFER.writerIndex();
            }
        );
    }

    private static void measure(Runnable work, int rounds, double[] times, double[] bytes, int index) {
        long thread = Thread.currentThread().threadId();
        long startBytes = ALLOCATIONS.getThreadAllocatedBytes(thread);
        long startNanos = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            work.run();
        }
        times[index] = (System.nanoTime() - startNanos) / (double)rounds;
        bytes[index] = (ALLOCATIONS.getThreadAllocatedBytes(thread) - startBytes) / (double)rounds;
    }

    private static void baselineQueryMarshal(int count) {
        final Snapshot[] snapshots = new Snapshot[count];
        for (int i = 0; i < count; i++) {
            snapshots[i] = snapshot(i);
        }
        final int[] ids = new int[count];
        final int[] types = new int[count];
        final double[] positions = new double[count * 3];
        final double[] aabbs = new double[count * 6];
        final boolean[] alive = new boolean[count];
        final boolean[] spectator = new boolean[count];
        for (int i = 0; i < count; i++) {
            final Snapshot snapshot = snapshots[i];
            ids[i] = snapshot.id();
            types[i] = snapshot.typeId();
            final int positionBase = i * 3;
            positions[positionBase] = snapshot.x();
            positions[positionBase + 1] = snapshot.y();
            positions[positionBase + 2] = snapshot.z();
            final int boxBase = i * 6;
            aabbs[boxBase] = snapshot.minX();
            aabbs[boxBase + 1] = snapshot.minY();
            aabbs[boxBase + 2] = snapshot.minZ();
            aabbs[boxBase + 3] = snapshot.maxX();
            aabbs[boxBase + 4] = snapshot.maxY();
            aabbs[boxBase + 5] = snapshot.maxZ();
            alive[i] = snapshot.alive();
            spectator[i] = snapshot.spectator();
        }
        sink = ids;
        checksum += ids.length + positions.length + aabbs.length;
    }

    private static void optimizedQueryMarshal(int count) {
        final int[] ids = new int[count];
        final int[] types = new int[count];
        final double[] positions = new double[count * 3];
        final double[] aabbs = new double[count * 6];
        final boolean[] alive = new boolean[count];
        final boolean[] spectator = new boolean[count];
        for (int i = 0; i < count; i++) {
            ids[i] = i + 1;
            types[i] = i % 4;
            final int positionBase = i * 3;
            positions[positionBase] = i;
            positions[positionBase + 1] = i % 3;
            positions[positionBase + 2] = i % 5;
            final int boxBase = i * 6;
            aabbs[boxBase] = i - 0.5D;
            aabbs[boxBase + 1] = i % 3 - 0.5D;
            aabbs[boxBase + 2] = i % 5 - 0.5D;
            aabbs[boxBase + 3] = i + 0.5D;
            aabbs[boxBase + 4] = i % 3 + 0.5D;
            aabbs[boxBase + 5] = i % 5 + 0.5D;
            alive[i] = i % 7 != 0;
            spectator[i] = i % 11 == 0;
        }
        sink = ids;
        checksum += ids.length + positions.length + aabbs.length;
    }

    private static void baselineSamplerGate() {
        int claims = 0;
        for (int work : SAMPLER_WORK) {
            if (samplerGate(work, 1)) claims++;
            if (samplerGate(work, 1)) claims++;
        }
        checksum += claims;
    }

    private static void optimizedSamplerGate() {
        int claims = 0;
        for (int work : SAMPLER_WORK) {
            if (samplerGate(work, 1)) claims++;
        }
        checksum += claims;
    }

    private static boolean samplerGate(int candidateCount, int obstacleCount) {
        if (candidateCount < 0 || obstacleCount < 0) {
            throw new IllegalArgumentException("negative request size");
        }
        return (long)candidateCount * Math.max(1, obstacleCount) >= Integer.MAX_VALUE;
    }

    private static void baselineCollisionShare(int count) {
        final List<AABB> boxes = COLLISION_BOXES.subList(0, count);
        final double[] moving = encodeAabb(new AABB(0, 0, 0, 1, 1, 1));
        final double[] x = NativeCollisionSweep.flattenAabbs(boxes);
        final double[] y = NativeCollisionSweep.flattenAabbs(boxes);
        final double[] z = NativeCollisionSweep.flattenAabbs(boxes);
        double sum = NativeCollisionSweep.javaCalcMaxOffset(0, moving, 0.25, x, count);
        sum += NativeCollisionSweep.javaCalcMaxOffset(1, moving, 0.5, y, count);
        sum += NativeCollisionSweep.javaCalcMaxOffset(2, moving, 0.75, z, count);
        checksum += Double.doubleToRawLongBits(sum);
    }

    private static void optimizedCollisionShare(int count) {
        final List<AABB> boxes = COLLISION_BOXES.subList(0, count);
        final double[] moving = encodeAabb(new AABB(0, 0, 0, 1, 1, 1));
        final double[] obstacles = NativeCollisionSweep.flattenAabbs(boxes);
        double sum = NativeCollisionSweep.javaCalcMaxOffset(0, moving, 0.25, obstacles, count);
        sum += NativeCollisionSweep.javaCalcMaxOffset(1, moving, 0.5, obstacles, count);
        sum += NativeCollisionSweep.javaCalcMaxOffset(2, moving, 0.75, obstacles, count);
        checksum += Double.doubleToRawLongBits(sum);
    }

    private static void baselineActionCas() {
        final AtomicBooleanAction[] actions = new AtomicBooleanAction[64];
        int claims = 0;
        for (int i = 0; i < actions.length; i++) {
            actions[i] = new AtomicBooleanAction();
            if (actions[i].claim()) claims++;
        }
        sink = actions;
        checksum += claims;
    }

    private static void optimizedActionCas() {
        final InlineAction[] actions = new InlineAction[64];
        int claims = 0;
        for (int i = 0; i < actions.length; i++) {
            actions[i] = new InlineAction();
            if (actions[i].claim()) claims++;
        }
        sink = actions;
        checksum += claims;
    }

    private static void baselineCleanupNoStale() {
        checksum += cleanupBaseline(NETWORK_SEEN_BY);
    }

    private static void optimizedCleanupNoStale() {
        checksum += cleanupOptimized(NETWORK_SEEN_BY);
    }

    private static void baselineCleanupStale() {
        checksum += cleanupBaseline(NETWORK_SEEN_BY_STALE);
    }

    private static void optimizedCleanupStale() {
        checksum += cleanupOptimized(NETWORK_SEEN_BY_STALE);
    }

    private static void baselineCleanupStaleFirst() {
        checksum += cleanupBaseline(NETWORK_SEEN_BY_STALE_FIRST);
    }

    private static void optimizedCleanupStaleFirst() {
        checksum += cleanupOptimized(NETWORK_SEEN_BY_STALE_FIRST);
    }

    private static int cleanupBaseline(List<Object> seenBy) {
        int removed = 0;
        for (Object connection : new ArrayList<>(seenBy)) {
            if (!NETWORK_PLAYERS.contains(connection)) removed++;
        }
        return removed;
    }

    private static int cleanupOptimized(List<Object> seenBy) {
        boolean hasStale = false;
        for (Object connection : seenBy) {
            if (!NETWORK_PLAYERS.contains(connection)) {
                hasStale = true;
                break;
            }
        }
        int removed = 0;
        if (hasStale) {
            for (Object connection : new ArrayList<>(seenBy)) {
                if (!NETWORK_PLAYERS.contains(connection)) removed++;
            }
        }
        return removed;
    }

    private static void baselineVarInt() {
        VARINT_BUFFER.clear();
        for (int value : INT_VALUES) {
            writeVarIntBaseline(VARINT_BUFFER, value);
        }
        checksum += VARINT_BUFFER.writerIndex();
    }

    private static void optimizedVarInt() {
        VARINT_BUFFER.clear();
        for (int value : INT_VALUES) {
            VarInt.write(VARINT_BUFFER, value);
        }
        checksum += VARINT_BUFFER.writerIndex();
    }

    private static void baselineVarLong() {
        VARLONG_BUFFER.clear();
        for (long value : LONG_VALUES) {
            writeVarLongBaseline(VARLONG_BUFFER, value);
        }
        checksum += VARLONG_BUFFER.writerIndex();
    }

    private static void optimizedVarLong() {
        VARLONG_BUFFER.clear();
        for (long value : LONG_VALUES) {
            VarLong.write(VARLONG_BUFFER, value);
        }
        checksum += VARLONG_BUFFER.writerIndex();
    }

    private static void baselineVarIntRealistic() {
        VARINT_BUFFER.clear();
        for (int value : VARINT_REALISTIC_VALUES) {
            writeVarIntBaseline(VARINT_BUFFER, value);
        }
        checksum += VARINT_BUFFER.writerIndex();
    }

    private static void currentVarIntRealistic() {
        VARINT_BUFFER.clear();
        for (int value : VARINT_REALISTIC_VALUES) {
            VarInt.write(VARINT_BUFFER, value);
        }
        checksum += VARINT_BUFFER.writerIndex();
    }

    private static void unrolledVarIntRealistic() {
        VARINT_BUFFER.clear();
        for (int value : VARINT_REALISTIC_VALUES) {
            writeVarIntUnrolled(VARINT_BUFFER, value);
        }
        checksum += VARINT_BUFFER.writerIndex();
    }

    private static void baselineVarLongRealistic() {
        VARLONG_BUFFER.clear();
        for (long value : VARLONG_REALISTIC_VALUES) {
            writeVarLongBaseline(VARLONG_BUFFER, value);
        }
        checksum += VARLONG_BUFFER.writerIndex();
    }

    private static void currentVarLongRealistic() {
        VARLONG_BUFFER.clear();
        for (long value : VARLONG_REALISTIC_VALUES) {
            VarLong.write(VARLONG_BUFFER, value);
        }
        checksum += VARLONG_BUFFER.writerIndex();
    }

    private static void unrolledVarLongRealistic() {
        VARLONG_BUFFER.clear();
        for (long value : VARLONG_REALISTIC_VALUES) {
            writeVarLongUnrolled(VARLONG_BUFFER, value);
        }
        checksum += VARLONG_BUFFER.writerIndex();
    }

    private static int[] buildVarIntRealisticValues() {
        int[] values = new int[10_000];
        int index = 0;
        index = fill(values, index, 7_934, 1);
        index = fill(values, index, 1_975, 128);
        index = fill(values, index, 38, 16_384);
        index = fill(values, index, 53, -1);
        return values;
    }

    private static long[] buildVarLongRealisticValues() {
        long[] values = new long[10_000];
        int index = 0;
        for (int i = 0; i < 19; i++) {
            values[index++] = 1L;
        }
        for (int i = 0; i < 472; i++) {
            values[index++] = 128L;
        }
        for (int i = 0; i < 8_647; i++) {
            values[index++] = 16_384L;
        }
        for (int i = 0; i < 862; i++) {
            values[index++] = 1L << 21;
        }
        return values;
    }

    private static int fill(int[] values, int index, int count, int value) {
        for (int i = 0; i < count; i++) {
            values[index + i] = value;
        }
        return index + count;
    }

    private static void validateUnrolledWrites() {
        ByteBuf expected = Unpooled.buffer(64);
        ByteBuf actual = Unpooled.buffer(64);
        try {
            for (int value : new int[]{0, 1, 127, 128, 16_383, 16_384, 2_097_151, 2_097_152, 268_435_455, 268_435_456, Integer.MAX_VALUE, -1, Integer.MIN_VALUE}) {
                expected.clear();
                actual.clear();
                writeVarIntBaseline(expected, value);
                writeVarIntUnrolled(actual, value);
                if (!ByteBufUtil.hexDump(expected).equals(ByteBufUtil.hexDump(actual))) {
                    throw new IllegalStateException("VarInt unrolled mismatch for " + value);
                }
            }
            for (long value : new long[]{0L, 1L, 127L, 128L, 16_383L, 16_384L, 2_097_151L, 2_097_152L, 1L << 28, 1L << 35, 1L << 42, 1L << 49, 1L << 56, Long.MAX_VALUE, Long.MIN_VALUE, -1L}) {
                expected.clear();
                actual.clear();
                writeVarLongBaseline(expected, value);
                writeVarLongUnrolled(actual, value);
                if (!ByteBufUtil.hexDump(expected).equals(ByteBufUtil.hexDump(actual))) {
                    throw new IllegalStateException("VarLong unrolled mismatch for " + value);
                }
            }
        } finally {
            expected.release();
            actual.release();
        }
    }

    private static void baselineLongArray() {
        LONG_ARRAY_BUFFER.clear();
        writeVarIntBaseline(LONG_ARRAY_BUFFER, LONG_ARRAY_VALUES.length);
        for (long value : LONG_ARRAY_VALUES) {
            LONG_ARRAY_BUFFER.writeLong(value);
        }
        checksum += LONG_ARRAY_BUFFER.writerIndex();
    }

    private static void optimizedLongArray() {
        LONG_ARRAY_BUFFER.clear();
        LONG_ARRAY_FRIENDLY.writeLongArray(LONG_ARRAY_VALUES);
        checksum += LONG_ARRAY_BUFFER.writerIndex();
    }

    private static void writeVarIntBaseline(ByteBuf buffer, int value) {
        if ((value & (0xFFFFFFFF << 7)) == 0) {
            buffer.writeByte(value);
        } else if ((value & (0xFFFFFFFF << 14)) == 0) {
            int w = (value & 0x7F | 0x80) << 8 | value >>> 7;
            buffer.writeShort(w);
        } else {
            writeVarIntOld(buffer, value);
        }
    }

    private static void writeVarLongBaseline(ByteBuf buffer, long value) {
        if ((value & -128L) == 0L) {
            buffer.writeByte((int)value);
        } else if ((value & -16384L) == 0L) {
            buffer.writeByte((int)(value & 127L) | 128);
            buffer.writeByte((int)(value >>> 7));
        } else {
            writeVarLongOld(buffer, value);
        }
    }

    private static void writeVarIntOld(ByteBuf buffer, int value) {
        while ((value & ~0x7F) != 0) {
            buffer.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        buffer.writeByte(value);
    }

    private static void writeVarLongOld(ByteBuf buffer, long value) {
        while ((value & ~0x7FL) != 0L) {
            buffer.writeByte((int)((value & 0x7FL) | 0x80L));
            value >>>= 7;
        }
        buffer.writeByte((int)value);
    }

    private static void writeVarIntUnrolled(ByteBuf buffer, int value) {
        if ((value & 0xFFFFFF80) == 0) {
            buffer.writeByte(value);
        } else if ((value & 0xFFFFC000) == 0) {
            buffer.writeByte((value & 0x7F) | 0x80);
            buffer.writeByte(value >>> 7);
        } else if ((value & 0xFFE00000) == 0) {
            buffer.writeByte((value & 0x7F) | 0x80);
            buffer.writeByte(((value >>> 7) & 0x7F) | 0x80);
            buffer.writeByte(value >>> 14);
        } else if ((value & 0xF0000000) == 0) {
            buffer.writeByte((value & 0x7F) | 0x80);
            buffer.writeByte(((value >>> 7) & 0x7F) | 0x80);
            buffer.writeByte(((value >>> 14) & 0x7F) | 0x80);
            buffer.writeByte(value >>> 21);
        } else {
            buffer.writeByte((value & 0x7F) | 0x80);
            buffer.writeByte(((value >>> 7) & 0x7F) | 0x80);
            buffer.writeByte(((value >>> 14) & 0x7F) | 0x80);
            buffer.writeByte(((value >>> 21) & 0x7F) | 0x80);
            buffer.writeByte(value >>> 28);
        }
    }

    private static void writeVarLongUnrolled(ByteBuf buffer, long value) {
        if ((value & 0xFFFFFFFFFFFFFF80L) == 0) {
            buffer.writeByte((int)value);
        } else if (value < 0L) {
            writeVarLongUnrolled(buffer, (int)(value & 0x0FFFFFFFL), (int)((value >>> 28) & 0x0FFFFFFFL), (int)(value >>> 56));
        } else if ((value & 0xFFFFFFFFFFFFC000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 7));
        } else if ((value & 0xFFFFFFFFFFE00000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 7) & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 14));
        } else if ((value & 0xFFFFFFFFF0000000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 7) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 14) & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 21));
        } else if ((value & 0xFFFFFFF800000000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 7) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 14) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 21) & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 28));
        } else if ((value & 0xFFFFFC0000000000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 7) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 14) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 21) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 28) & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 35));
        } else if ((value & 0xFFFE000000000000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 7) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 14) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 21) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 28) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 35) & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 42));
        } else if ((value & 0xFF00000000000000L) == 0) {
            buffer.writeByte((int)(value & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 7) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 14) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 21) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 28) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 35) & 0x7FL) | 0x80);
            buffer.writeByte((int)((value >>> 42) & 0x7FL) | 0x80);
            buffer.writeByte((int)(value >>> 49));
        } else {
            writeVarLongUnrolled(buffer, (int)(value & 0x7FL), (int)((value >>> 7) & 0x7FL), (int)((value >>> 14) & 0x7FL), (int)((value >>> 21) & 0x7FL), (int)((value >>> 28) & 0x7FL), (int)((value >>> 35) & 0x7FL), (int)((value >>> 42) & 0x7FL), (int)((value >>> 49) & 0x7FL), (int)(value >>> 56));
        }
    }

    private static void writeVarLongUnrolled(ByteBuf buffer, int low28, int mid28, int high28) {
        writeVarLongUnrolled(buffer, low28 & 0x7F, (low28 >>> 7) & 0x7F, (low28 >>> 14) & 0x7F, (low28 >>> 21) & 0x7F, mid28 & 0x7F, (mid28 >>> 7) & 0x7F, (mid28 >>> 14) & 0x7F, (mid28 >>> 21) & 0x7F, high28 & 0x7F, high28 >>> 7);
    }

    private static void writeVarLongUnrolled(
        ByteBuf buffer,
        int b0,
        int b1,
        int b2,
        int b3,
        int b4,
        int b5,
        int b6,
        int b7,
        int b8,
        int b9
    ) {
        buffer.writeByte(b0 | 0x80);
        buffer.writeByte(b1 | 0x80);
        buffer.writeByte(b2 | 0x80);
        buffer.writeByte(b3 | 0x80);
        buffer.writeByte(b4 | 0x80);
        buffer.writeByte(b5 | 0x80);
        buffer.writeByte(b6 | 0x80);
        buffer.writeByte(b7 | 0x80);
        buffer.writeByte(b8 | 0x80);
        buffer.writeByte(b9);
    }

    private static void writeVarLongUnrolled(
        ByteBuf buffer,
        int b0,
        int b1,
        int b2,
        int b3,
        int b4,
        int b5,
        int b6,
        int b7,
        int b8
    ) {
        buffer.writeByte(b0 | 0x80);
        buffer.writeByte(b1 | 0x80);
        buffer.writeByte(b2 | 0x80);
        buffer.writeByte(b3 | 0x80);
        buffer.writeByte(b4 | 0x80);
        buffer.writeByte(b5 | 0x80);
        buffer.writeByte(b6 | 0x80);
        buffer.writeByte(b7 | 0x80);
        buffer.writeByte(b8);
    }

    private static List<AABB> buildCollisionBoxes(int count) {
        final List<AABB> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            boxes.add(new AABB(i, i % 3, i % 5, i + 0.5D, i % 3 + 0.5D, i % 5 + 0.5D));
        }
        return boxes;
    }

    private static int[] buildSamplerWork() {
        final int[] work = new int[512];
        for (int i = 0; i < work.length; i++) {
            work[i] = (i % 31) + 1;
        }
        return work;
    }

    private static Set<Object> buildNetworkPlayers(int count) {
        final Set<Object> players = new HashSet<>();
        for (int i = 0; i < count; i++) {
            players.add(new Object());
        }
        return players;
    }

    private static List<Object> buildNetworkSeenBy(Set<Object> players, boolean stale) {
        final List<Object> seenBy = new ArrayList<>(players);
        if (stale) {
            seenBy.add(new Object());
        }
        return seenBy;
    }

    private static List<Object> buildNetworkSeenByFirst(Set<Object> players) {
        final List<Object> seenBy = new ArrayList<>();
        seenBy.add(new Object());
        seenBy.addAll(players);
        return seenBy;
    }

    private static Snapshot snapshot(int index) {
        return new Snapshot(index + 1, index % 4, index, index % 3, index % 5,
            index - 0.5D, index % 3 - 0.5D, index % 5 - 0.5D,
            index + 0.5D, index % 3 + 0.5D, index % 5 + 0.5D,
            index % 7 != 0, index % 11 == 0);
    }

    private static double[] encodeAabb(AABB box) {
        return new double[] {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ};
    }

    private record Snapshot(int id, int typeId,
                            double x, double y, double z,
                            double minX, double minY, double minZ,
                            double maxX, double maxY, double maxZ,
                            boolean alive, boolean spectator) {
    }

    private static final class AtomicBooleanAction {
        private final AtomicBoolean consumed = new AtomicBoolean();

        private boolean claim() {
            return this.consumed.compareAndSet(false, true);
        }
    }

    private static final class InlineAction {
        private static final AtomicIntegerFieldUpdater<InlineAction> UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(InlineAction.class, "consumed");

        private volatile int consumed;

        private boolean claim() {
            return UPDATER.compareAndSet(this, 0, 1);
        }
    }

    private enum Effect {
        HASTE, CONDUIT_POWER
    }

    private static final class EffectLookup {
        private final Map<Effect, Object> effects = new EnumMap<>(Effect.class);

        private EffectLookup() {
            this.effects.put(Effect.HASTE, new Object());
            this.effects.put(Effect.CONDUIT_POWER, new Object());
        }

        private void baseline() {
            Object value = null;
            if (this.effects.containsKey(Effect.HASTE)) {
                value = this.effects.get(Effect.HASTE);
            }
            if (this.effects.containsKey(Effect.CONDUIT_POWER)) {
                Object extra = this.effects.get(Effect.CONDUIT_POWER);
                if (extra != null) {
                    value = extra;
                }
            }
            sink = value;
        }

        private void optimized() {
            Object value = this.effects.get(Effect.HASTE);
            Object extra = this.effects.get(Effect.CONDUIT_POWER);
            if (extra != null) {
                value = extra;
            }
            sink = value;
        }
    }

    private static final class WorldUuidLookup {
        private final Map<UUID, Object> baseline = new LinkedHashMap<>();
        private final Map<UUID, Object> optimized = new Object2ObjectOpenHashMap<>();
        private final UUID[] keys;

        private WorldUuidLookup(int size) {
            this.keys = new UUID[size];
            for (int i = 0; i < size; i++) {
                UUID uuid = new UUID(0L, i + 1L);
                this.keys[i] = uuid;
                this.baseline.put(uuid, new Object());
                this.optimized.put(uuid, new Object());
            }
        }

        private void baseline() {
            UUID key = this.keys[checksumIndex()];
            for (Map.Entry<UUID, Object> entry : this.baseline.entrySet()) {
                if (entry.getKey().equals(key)) {
                    sink = entry.getValue();
                    return;
                }
            }
            sink = null;
        }

        private void optimized() {
            sink = this.optimized.get(this.keys[checksumIndex()]);
        }
    }

    private static final class WorldNameLookup {
        private final Map<String, Object> baseline = new LinkedHashMap<>();
        private final Object2ObjectLinkedOpenHashMap<String, Object> optimized = new Object2ObjectLinkedOpenHashMap<>();
        private final String[] keys;

        private WorldNameLookup(int size) {
            this.keys = new String[size];
            for (int i = 0; i < size; i++) {
                String key = "world_" + i;
                this.keys[i] = key;
                this.baseline.put(key, new Object());
                this.optimized.put(key, new Object());
            }
        }

        private void baseline() {
            sink = this.baseline.get(this.keys[checksumIndex()]);
        }

        private void optimized() {
            sink = this.optimized.get(this.keys[checksumIndex()]);
        }

        private void baselinePut() {
            String key = this.keys[checksumIndex()];
            Object value = this.baseline.get(key);
            this.baseline.put(key, value);
            sink = value;
        }

        private void optimizedPut() {
            String key = this.keys[checksumIndex()];
            Object value = this.optimized.get(key);
            this.optimized.put(key, value);
            sink = value;
        }

        private void baselineRemoveReinsert() {
            String key = this.keys[checksumIndex()];
            Object value = this.baseline.remove(key);
            this.baseline.put(key, value);
            sink = value;
        }

        private void optimizedRemoveReinsert() {
            String key = this.keys[checksumIndex()];
            Object value = this.optimized.remove(key);
            this.optimized.put(key, value);
            sink = value;
        }

        private void baselineIterate() {
            long sum = 0L;
            for (Map.Entry<String, Object> entry : this.baseline.entrySet()) {
                sum += entry.getKey().length();
            }
            checksum += sum;
        }

        private void optimizedIterate() {
            long sum = 0L;
            for (Map.Entry<String, Object> entry : this.optimized.entrySet()) {
                sum += entry.getKey().length();
            }
            checksum += sum;
        }

        private void optimizedEntrySetIterate() {
            long sum = 0L;
            for (Object2ObjectLinkedOpenHashMap.Entry<String, Object> entry : this.optimized.object2ObjectEntrySet()) {
                sum += entry.getKey().length();
            }
            checksum += sum;
        }

        private void baselineValuesCopy() {
            ArrayList<Object> copy = new ArrayList<>(this.baseline.values());
            sink = copy.get(checksumIndex() % copy.size());
        }

        private void optimizedValuesCopy() {
            ArrayList<Object> copy = new ArrayList<>(this.optimized.values());
            sink = copy.get(checksumIndex() % copy.size());
        }
    }

    private static int checksumIndex() {
        return (int)Math.floorMod(checksum, 251L);
    }
}
