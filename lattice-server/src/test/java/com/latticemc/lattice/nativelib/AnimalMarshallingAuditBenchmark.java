package com.latticemc.lattice.nativelib;

import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.LongSupplier;

/**
 * Isolates snapshot/column marshalling plus the same native query. This is not
 * a level scan or a replay of the complete old server. No Mockito is timed.
 */
public final class AnimalMarshallingAuditBenchmark {
    private static final long SEED = 20261108L;
    private static volatile long sink;

    private record Candidate(int id, int ordinal, boolean matches, double x, double y, double z,
                             boolean alive, boolean spectator) {
        double distance() {
            return x * x + y * y + z * z;
        }
    }

    private record Fixture(Candidate[] candidates, int matches, int[] expected, long checksum) {}
    private record Sample(long nanos, long bytes, long checksum) {}
    private record Columns(int[] ids, int[] types, double[] positions, double[] boxes,
                           boolean[] alive, boolean[] spectator) {
        Columns(int count) {
            this(new int[count], new int[count], new double[count * NativeEntityQuery.POSITION_STRIDE],
                    new double[count * NativeEntityQuery.AABB_STRIDE], new boolean[count], new boolean[count]);
        }

        void set(int index, Candidate candidate) {
            ids[index] = candidate.id();
            types[index] = 1;
            int p = index * NativeEntityQuery.POSITION_STRIDE;
            positions[p] = candidate.x();
            positions[p + 1] = candidate.y();
            positions[p + 2] = candidate.z();
            int b = index * NativeEntityQuery.AABB_STRIDE;
            boxes[b] = candidate.x() - 0.5;
            boxes[b + 1] = candidate.y() - 0.5;
            boxes[b + 2] = candidate.z() - 0.5;
            boxes[b + 3] = candidate.x() + 0.5;
            boxes[b + 4] = candidate.y() + 0.5;
            boxes[b + 5] = candidate.z() + 0.5;
            alive[index] = candidate.alive();
            spectator[index] = candidate.spectator();
        }
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        int warmup = positive("warmup"), samples = positive("samples"), rounds = positive("rounds");
        if (!NativeEntityQuery.isAvailable()) throw new IllegalStateException(LatticeNative.failureReason());
        ThreadMXBean allocations = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!allocations.isThreadAllocatedMemorySupported()) throw new IllegalStateException("allocation counter unavailable");
        allocations.setThreadAllocatedMemoryEnabled(true);
        long threadId = Thread.currentThread().threadId();
        System.out.printf("metadata,java=%s,vendor=%s,cpu=%s,seed=%d,warmup=%d,samples=%d,rounds=%d%n",
                System.getProperty("java.runtime.version"), System.getProperty("java.vendor"),
                LatticeNative.cpuSummary(), SEED, warmup, samples, rounds);
        System.out.println("sample,candidates,hitPercent,matches,productionNativeGate,arm,index,rounds,totalNs,allocatedBytes,checksum");
        int cases = 0;
        for (int count : new int[] {8, 32, 128, 512}) {
            for (int percent : new int[] {50, 100}) {
                Fixture fixture = fixture(count, percent);
                validateResult(fixture, false);
                validateResult(fixture, true);
                var scratch = new Scratch(fixture.matches());
                scratch.validate(fixture);
                LongSupplier[] arms = {() -> batch(fixture, false, rounds), () -> batch(fixture, true, rounds),
                        () -> scratch.batch(fixture, rounds)};
                String[] names = {"snapshot", "columns", "reused-columns"};
                for (int i = 0; i < warmup; ++i) {
                    for (int arm = 0; arm < arms.length; ++arm) arms[(i + arm) % arms.length].getAsLong();
                }
                Sample[][] measured = new Sample[arms.length][samples];
                for (int i = 0; i < samples; ++i) {
                    for (int position = 0; position < arms.length; ++position) {
                        int arm = (i + position) % arms.length;
                        measured[arm][i] = measure(arms[arm], allocations, threadId);
                    }
                }
                for (int arm = 0; arm < arms.length; ++arm) {
                    for (int i = 0; i < samples; ++i) {
                        Sample sample = measured[arm][i];
                        System.out.printf("sample,%d,%d,%d,%s,%s,%d,%d,%d,%d,%d%n",
                                count, percent, fixture.matches(), fixture.matches() >= 8,
                                names[arm], i, rounds,
                                sample.nanos(), sample.bytes(), sample.checksum());
                    }
                }
                ++cases;
            }
        }
        System.out.printf("completed,cases=%d,samples=%d,parity=passed%n", cases, cases * samples * 3);
    }

    private static int positive(String name) {
        int value = Integer.getInteger("animalMarshalling." + name, name.equals("rounds") ? 256 : name.equals("warmup") ? 32 : 21);
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    private static Fixture fixture(int count, int percent) {
        Random random = new Random(SEED + count * 100L + percent);
        Candidate[] candidates = new Candidate[count];
        int matches = count * percent / 100;
        for (int i = 0; i < count; ++i) {
            candidates[i] = new Candidate(1000 + i, i, i < matches,
                    random.nextInt(16), random.nextInt(16), random.nextInt(16),
                    i % 11 != 0, i % 13 == 0);
        }
        int[] expected = Arrays.stream(candidates)
                .filter(c -> c.matches() && c.alive() && !c.spectator())
                .sorted(Comparator.comparingDouble(Candidate::distance)
                        .thenComparing(Comparator.comparingInt(Candidate::ordinal).reversed()))
                .mapToInt(Candidate::id).toArray();
        long checksum = 1;
        for (int id : expected) checksum = checksum * 31 + id;
        return new Fixture(candidates, matches, expected, checksum);
    }

    private static Sample measure(LongSupplier batch, ThreadMXBean allocations, long threadId) {
        long beforeBytes = allocations.getThreadAllocatedBytes(threadId);
        long start = System.nanoTime();
        long checksum = batch.getAsLong();
        long nanos = System.nanoTime() - start;
        long bytes = allocations.getThreadAllocatedBytes(threadId) - beforeBytes;
        if (nanos <= 0 || bytes < 0) throw new IllegalStateException("invalid measurement");
        return new Sample(nanos, bytes, checksum);
    }

    private static long batch(Fixture fixture, boolean columns, int rounds) {
        long total = 0;
        for (int i = 0; i < rounds; ++i) {
            Map<Integer, Candidate> byId = new HashMap<>(fixture.matches());
            int[] result = query(fixture, columns, byId);
            long checksum = 1;
            for (int id : result) checksum = checksum * 31 + byId.get(id).id();
            total += checksum;
        }
        if (total != fixture.checksum() * rounds) throw new IllegalStateException("batch checksum mismatch");
        sink = total;
        return total;
    }

    private static void validateResult(Fixture fixture, boolean columns) {
        Map<Integer, Candidate> byId = new HashMap<>(fixture.matches());
        int[] result = query(fixture, columns, byId);
        if (!Arrays.equals(fixture.expected(), result)) throw new IllegalStateException("ordered result mismatch");
        for (int id : result) {
            Candidate original = fixture.candidates()[id - 1000];
            if (byId.get(id) != original) throw new IllegalStateException("candidate identity mismatch");
        }
    }

    private static int[] query(Fixture fixture, boolean columns, Map<Integer, Candidate> byId) {
        if (!columns) {
            NativeEntityQuery.EntitySnapshot[] snapshots = new NativeEntityQuery.EntitySnapshot[fixture.matches()];
            int index = 0;
            for (Candidate c : fixture.candidates()) {
                if (!c.matches()) continue;
                byId.put(c.id(), c);
                snapshots[index++] = new NativeEntityQuery.EntitySnapshot(c.id(), 1,
                        c.x(), c.y(), c.z(), c.x() - 0.5, c.y() - 0.5, c.z() - 0.5,
                        c.x() + 0.5, c.y() + 0.5, c.z() + 0.5, c.alive(), c.spectator());
            }
            return NativeEntityQuery.queryAll(-1, -1, -1, 16, 16, 16, snapshots, null,
                    NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC, -1, true, 0, 0, 0);
        }
        Columns packed = new Columns(fixture.matches());
        int index = 0;
        for (Candidate c : fixture.candidates()) {
            if (!c.matches()) continue;
            byId.put(c.id(), c);
            packed.set(index++, c);
        }
        return NativeEntityQuery.queryAll(-1, -1, -1, 16, 16, 16,
                packed.ids, packed.types, packed.positions, packed.boxes, packed.alive, packed.spectator, null,
                NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC, -1, true, 0, 0, 0);
    }

    private static final class Scratch {
        private final Columns packed;
        private final Int2ObjectOpenHashMap<Candidate> byId;
        private final int[] output;
        private final double[] distances;

        private Scratch(int capacity) {
            this.packed = new Columns(capacity);
            this.byId = new Int2ObjectOpenHashMap<>(capacity);
            this.output = new int[capacity];
            this.distances = new double[capacity * 2];
        }

        private int query(Fixture fixture) {
            int count = 0;
            for (Candidate c : fixture.candidates()) {
                if (!c.matches()) continue;
                this.byId.put(c.id(), c);
                this.packed.set(count++, c);
            }
            return NativeEntityQuery.queryInto(-1, -1, -1, 16, 16, 16,
                    this.packed.ids, this.packed.types, this.packed.positions, this.packed.boxes,
                    this.packed.alive, this.packed.spectator, count, null,
                    NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC, -1, true, 0, 0, 0, 0,
                    this.output, this.distances);
        }

        private long batch(Fixture fixture, int rounds) {
            long total = 0;
            for (int i = 0; i < rounds; ++i) {
                int count = this.query(fixture);
                long checksum = 1;
                for (int j = 0; j < count; ++j) checksum = checksum * 31 + this.byId.get(this.output[j]).id();
                this.byId.clear();
                total += checksum;
            }
            if (total != fixture.checksum() * rounds) throw new IllegalStateException("reused batch checksum mismatch");
            sink = total;
            return total;
        }

        private void validate(Fixture fixture) {
            int count = this.query(fixture);
            if (!Arrays.equals(fixture.expected(), Arrays.copyOf(this.output, count))) {
                throw new IllegalStateException("reused ordered result mismatch");
            }
            for (int i = 0; i < count; ++i) {
                int id = this.output[i];
                if (this.byId.get(id) != fixture.candidates()[id - 1000]) {
                    throw new IllegalStateException("reused candidate identity mismatch");
                }
            }
            this.byId.clear();
        }
    }
}
