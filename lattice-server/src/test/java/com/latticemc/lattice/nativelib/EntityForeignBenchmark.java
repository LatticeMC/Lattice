package com.latticemc.lattice.nativelib;

import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Java, JNI and FFM with production-shaped packing, limits and result consumption. */
public final class EntityForeignBenchmark {
    private static final ThreadMXBean ALLOCATION = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final Backend[] BACKENDS = Backend.values();
    private static final int WARMUP_ROUNDS = 5;
    private static final int MEASURE_ROUNDS = 9;
    private static final long MIN_SAMPLE_CPU_NS = 100_000_000L;
    private static final long TARGET_SAMPLE_CPU_NS = 200_000_000L;
    private static final long MAX_SAMPLE_WALL_NS = 5_000_000_000L;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static volatile long checksum;

    private EntityForeignBenchmark() {}

    public static void main(String[] args) {
        LatticeNative.ensureLoaded();
        if (!LatticeNative.isLoaded()) {
            throw new IllegalStateException("Native entity library unavailable: " + LatticeNative.failureReason());
        }
        if (!ALLOCATION.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread allocation counter unavailable");
        }
        ALLOCATION.setThreadAllocatedMemoryEnabled(true);
        if (!ALLOCATION.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread CPU counter unavailable");
        }
        ALLOCATION.setThreadCpuTimeEnabled(true);
        final boolean reverse = Boolean.getBoolean("lattice.entityFfmBenchmark.reverse");
        final String family = args.length == 0 ? "geometry" : args[0];
        System.out.printf("java=%s cpu=%s reverse=%b family=%s%n",
            Runtime.version(), LatticeNative.cpuSummary(), reverse, family);
        System.out.println("shape,width,cap,backend,iterations,p50-ns/op,p90-ns/op,cpu-p50-ns/op,cpu-p90-ns/op,bytes/op,checksum,parity-checksum");
        final int[] widths = args.length > 1 ? Arrays.stream(args[1].split(",")).mapToInt(Integer::parseInt).toArray()
            : switch (family) {
                case "aabb" -> new int[] {256, 257, 512, 1024};
                case "los" -> new int[] {31, 32, 33};
                case "collision" -> new int[] {8, 32, 128, 256, 341, 342, 512, 1024, 1025};
                case "query", "query-unsorted", "query-sorted" -> new int[] {8, 32, 128, 256, 512, 1024};
                default -> new int[] {8, 16, 24, 32, 48, 64, 96, 128, 256};
            };
        for (int width : widths) {
            if (width < 2) throw new IllegalArgumentException("Width must be at least 2");
            switch (family) {
                case "geometry" -> {
                    measure(new Section(width, 3, width, true), "aabb-cached-filtered", width, 3, reverse);
                    measure(new Section(width, width, width, false), "aabb-cached", width, width, reverse);
                    measure(new Tracking(width), "tracking", width, width, reverse);
                }
                case "aabb" -> {
                    for (int stride : new int[] {width, Integer.highestOneBit(width) << 1}) {
                        measure(new Section(width, width, stride, false), "aabb-cached-stride-" + stride,
                            width, width, reverse);
                    }
                }
                case "tracking" -> measure(new Tracking(width), "tracking", width, width, reverse);
                case "query", "query-unsorted", "query-sorted" -> {
                    for (boolean sorted : new boolean[] {false, true}) {
                        if (family.equals("query-unsorted") && sorted || family.equals("query-sorted") && !sorted) continue;
                        for (int cap : new int[] {1, width}) {
                            measure(new CountedQuery(width, cap, sorted),
                                sorted ? "query-columns-sorted" : "query-columns-unsorted", width, cap, reverse);
                        }
                    }
                }
                case "collision" -> {
                    measure(new Offset(width), "collision-prepared-axis", width, 1, reverse);
                    for (int mode = 0; mode < 3; ++mode) {
                        final String shape = switch (mode) {
                            case 0 -> "collision-packed-axis";
                            case 1 -> "collision-packed-production-axes";
                            default -> "collision-packed-full-sweep";
                        };
                        measure(new Collision(width, mode), shape, width, mode == 0 ? 1 : 3, reverse);
                    }
                }
                case "los" -> {
                    if (width < 31 || width > 33) throw new IllegalArgumentException("LOS visit bound must be 31, 32 or 33");
                    measure(new Ray(width, 0), "los-prepared-boundary-mixed", width, 1, reverse);
                }
                default -> throw new IllegalArgumentException("Unknown entity benchmark family: " + family);
            }
        }
        if (family.equals("los")) {
            for (int distance : new int[] {2, 4, 8, 12}) {
                measure(new Ray(0, distance), "los-prepared-short-dx-" + distance, distance + 10, 1, reverse);
            }
        }
        System.out.println("checksum=" + checksum);
    }

    private static void measure(Probe probe, String shape, int width, int cap, boolean reverse) {
        long parityChecksum = 0;
        for (int i = 0; i < 64; ++i) {
            final int expectedCount = probe.run(Backend.JAVA, i);
            final int[] expected = Arrays.copyOf(probe.results(), expectedCount);
            final long expectedChecksum = probe.consume(expectedCount);
            parityChecksum = parityChecksum * 31 + expectedChecksum;
            for (Backend backend : new Backend[] {Backend.JNI, Backend.FFM}) {
                final int count = probe.run(backend, i);
                if (count != expectedCount || !Arrays.equals(expected, 0, count, probe.results(), 0, count)
                    || probe.consume(count) != expectedChecksum) {
                    throw new AssertionError(shape + " width=" + width + " cap=" + cap + " backend=" + backend + " sample=" + i);
                }
            }
        }
        final int iterations = calibrate(probe, shape, width, reverse);
        final double[][] nanos = new double[BACKENDS.length][MEASURE_ROUNDS];
        final double[][] cpu = new double[BACKENDS.length][MEASURE_ROUNDS];
        final double[][] bytes = new double[BACKENDS.length][MEASURE_ROUNDS];
        final long[] checksums = new long[BACKENDS.length];
        for (int round = -WARMUP_ROUNDS; round < MEASURE_ROUNDS; ++round) {
            long expectedChecksum = 0;
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                final int forward = Math.floorMod(round + WARMUP_ROUNDS + slot, BACKENDS.length);
                final int index = reverse ? BACKENDS.length - 1 - forward : forward;
                final Sample sample = sample(probe, BACKENDS[index], iterations);
                if (slot == 0) expectedChecksum = sample.consumed;
                else if (sample.consumed != expectedChecksum) {
                    throw new AssertionError(shape + " timed checksum mismatch: " + BACKENDS[index] + " round=" + round);
                }
                checksum += sample.consumed;
                checksums[index] = sample.consumed;
                if (round >= 0) {
                    if (sample.cpuNanos < MIN_SAMPLE_CPU_NS) {
                        throw new IllegalStateException(shape + " " + BACKENDS[index] + " CPU sample too short: "
                            + sample.cpuNanos + "ns; no CPU result accepted (iterations=" + iterations + ")");
                    }
                    nanos[index][round] = (double) sample.nanos / iterations;
                    cpu[index][round] = (double) sample.cpuNanos / iterations;
                    bytes[index][round] = (double) sample.bytes / iterations;
                }
            }
        }
        for (Backend backend : BACKENDS) {
            final int index = backend.ordinal();
            Arrays.sort(nanos[index]);
            Arrays.sort(cpu[index]);
            Arrays.sort(bytes[index]);
            System.out.printf(Locale.ROOT, "%s,%d,%d,%s,%d,%.2f,%.2f,%.2f,%.2f,%.1f,%d,%d%n",
                shape, width, cap, backend, iterations,
                nanos[index][MEASURE_ROUNDS / 2], nanos[index][(int) Math.ceil(MEASURE_ROUNDS * 0.9) - 1],
                cpu[index][MEASURE_ROUNDS / 2], cpu[index][(int) Math.ceil(MEASURE_ROUNDS * 0.9) - 1],
                bytes[index][MEASURE_ROUNDS / 2], checksums[index], parityChecksum);
        }
    }

    private static int calibrate(Probe probe, String shape, int width, boolean reverse) {
        int iterations = Math.max(1_000, 50_000 / width);
        for (int round = 0; round < 8; ++round) {
            long minimumCpu = Long.MAX_VALUE;
            long expectedChecksum = 0;
            double factor = 2.0;
            for (int slot = 0; slot < BACKENDS.length; ++slot) {
                final Backend backend = BACKENDS[reverse ? BACKENDS.length - 1 - slot : slot];
                final Sample sample = sample(probe, backend, iterations);
                if (slot == 0) expectedChecksum = sample.consumed;
                else if (sample.consumed != expectedChecksum) throw new AssertionError(shape + " calibration checksum " + backend);
                checksum += sample.consumed;
                minimumCpu = Math.min(minimumCpu, sample.cpuNanos);
                // A zero CPU tick is only a calibration hint, never a measured 0 ns/op.
                final double estimate = sample.cpuNanos > 0
                    ? (double) TARGET_SAMPLE_CPU_NS / sample.cpuNanos
                    : 2.0 * TARGET_SAMPLE_CPU_NS / Math.max(1L, sample.nanos);
                factor = Math.max(factor, estimate * 1.25);
            }
            if (minimumCpu >= TARGET_SAMPLE_CPU_NS) {
                System.out.printf(Locale.ROOT, "calibration shape=%s width=%d iterations=%d min-cpu-ms=%.2f%n",
                    shape, width, iterations, minimumCpu / 1_000_000.0);
                return iterations;
            }
            final int next = (int) Math.min(MAX_ITERATIONS, Math.ceil(iterations * Math.min(16.0, factor)));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException(shape + " CPU calibration failed within 8 rounds / " + MAX_ITERATIONS
            + " iterations; no CPU result accepted");
    }

    private static Sample sample(Probe probe, Backend backend, int iterations) {
        final long thread = Thread.currentThread().threadId();
        final long beforeBytes = ALLOCATION.getThreadAllocatedBytes(thread);
        final long beforeCpu = ALLOCATION.getCurrentThreadCpuTime();
        final long start = System.nanoTime();
        long consumed = 0;
        for (int base = 0; base < iterations; base += 16_384) {
            final int end = Math.min(iterations, base + 16_384);
            for (int i = base; i < end; ++i) {
                consumed = consumed * 31 + probe.consume(probe.run(backend, i));
            }
            if (System.nanoTime() - start > MAX_SAMPLE_WALL_NS) {
                throw new IllegalStateException("Sample exceeded 5s for " + backend + "; reduce the selected workload");
            }
        }
        final long elapsed = System.nanoTime() - start;
        final long cpuElapsed = ALLOCATION.getCurrentThreadCpuTime() - beforeCpu;
        final long allocated = ALLOCATION.getThreadAllocatedBytes(thread) - beforeBytes;
        return new Sample(elapsed, cpuElapsed, allocated, consumed);
    }

    private record Sample(long nanos, long cpuNanos, long bytes, long consumed) {}

    private enum Backend { JAVA, JNI, FFM }

    private interface Probe {
        int run(Backend backend, int sample);
        int[] results();

        default long consume(int count) {
            long value = count;
            for (int i = 0; i < count; ++i) value = value * 31 + results()[i];
            return value;
        }
    }

    private static final class Section implements Probe {
        private final AABB[] boxes;
        private final List<AABB> selected;
        private final double[] planes;
        private final double[] query = new double[6];
        private final long[] hits;
        private final int[] results;
        private final int stride;
        private final int cap;
        private final boolean filtered;

        Section(int width, int cap, int stride, boolean filtered) {
            this.cap = cap;
            this.filtered = filtered;
            this.boxes = new AABB[width];
            this.selected = new ArrayList<>(cap);
            this.stride = stride;
            this.planes = new double[this.stride * 6];
            this.hits = new long[NativeAabbQuery.rowLongs(width)];
            this.results = new int[cap];
            final Random random = new Random(9281);
            for (int i = 0; i < width; ++i) {
                final double x = random.nextDouble(16.0);
                final double z = random.nextDouble(16.0);
                this.boxes[i] = new AABB(x, 0, z, x + 0.6, 1.95, z + 0.6);
                this.planes[i] = x;
                this.planes[this.stride * 2 + i] = z;
                this.planes[this.stride * 3 + i] = x + 0.6;
                this.planes[this.stride * 4 + i] = 1.95;
                this.planes[this.stride * 5 + i] = z + 0.6;
            }
        }

        @Override
        public int[] results() { return this.results; }

        @Override
        public long consume(int count) {
            long value = Probe.super.consume(count);
            for (int i = 0; i < this.selected.size(); ++i) {
                value = value * 31 + Double.doubleToRawLongBits(this.selected.get(i).maxX);
            }
            return value;
        }

        @Override
        public int run(Backend backend, int sample) {
            this.selected.clear();
            final AABB origin = this.boxes[(sample & 0x7fff) % this.boxes.length];
            final double bound = (sample & 3) == 0 ? 3.0 : 0.7;
            final double minX = origin.minX - bound;
            final double maxX = origin.maxX + bound;
            final double minZ = origin.minZ - bound;
            final double maxZ = origin.maxZ + bound;
            int count = 0;
            if (backend == Backend.JAVA) {
                for (int i = 0; i < this.boxes.length; ++i) {
                    if (this.boxes[i].intersects(minX, 0, minZ, maxX, 2.0, maxZ) && (!this.filtered || (i & 3) != 0)) {
                        this.results[count++] = i;
                        this.selected.add(this.boxes[i]);
                        if (count == this.cap) break;
                    }
                }
                return count;
            }
            this.query[0] = minX;
            this.query[2] = minZ;
            this.query[3] = maxX;
            this.query[4] = 2.0;
            this.query[5] = maxZ;
            if (backend == Backend.JNI) {
                NativeAabbQuery.nativeScanIntersect(this.query, 1, this.planes, this.boxes.length, this.stride, this.hits, true);
            } else if (!NativeAabbQuery.tryFfmScan(this.query, 1, this.planes, this.boxes.length, this.stride, this.hits, true)) {
                throw new IllegalStateException("AABB FFM binding unavailable");
            }
            for (int word = 0; word < this.hits.length; ++word) {
                for (long bits = this.hits[word]; bits != 0; bits &= bits - 1) {
                    final int i = (word << 6) + Long.numberOfTrailingZeros(bits);
                    if (!this.filtered || (i & 3) != 0) {
                        this.results[count++] = i;
                        this.selected.add(this.boxes[i]);
                        if (count == this.cap) return count;
                    }
                }
            }
            return count;
        }
    }

    private static final class Tracking implements Probe {
        private final double[] x;
        private final double[] z;
        private final double[] playerXyz;
        private final double[] entityXyz = new double[3];
        private final double[] rangeSquared = {32.0 * 32.0};
        private final long[] hits;
        private final int[] results;

        Tracking(int players) {
            this.x = new double[players];
            this.z = new double[players];
            this.playerXyz = new double[players * 3];
            this.hits = new long[NativeEntityVisibility.rowLongs(players)];
            this.results = new int[players];
            final Random random = new Random(2832);
            for (int i = 0; i < players; ++i) {
                this.x[i] = random.nextDouble(-48.0, 48.0);
                this.z[i] = random.nextDouble(-48.0, 48.0);
            }
        }

        @Override
        public int[] results() { return this.results; }

        @Override
        public int run(Backend backend, int sample) {
            final double entityX = (sample % 25) - 12.0;
            final double entityZ = (sample % 11) - 5.0;
            int count = 0;
            if (backend == Backend.JAVA) {
                for (int i = 0; i < this.x.length; ++i) {
                    final double dx = this.x[i] - entityX;
                    final double dz = this.z[i] - entityZ;
                    if (dx * dx + dz * dz <= this.rangeSquared[0] && (i & 3) != 0) {
                        this.results[count++] = i;
                    }
                }
                return count;
            }
            this.entityXyz[0] = entityX;
            this.entityXyz[2] = entityZ;
            for (int i = 0; i < this.x.length; ++i) {
                this.playerXyz[i * 3] = this.x[i];
                this.playerXyz[i * 3 + 2] = this.z[i];
            }
            if (backend == Backend.JNI) {
                NativeEntityVisibility.nativeScanVisibility(this.entityXyz, this.rangeSquared, 1, this.playerXyz, this.x.length, this.hits);
            } else if (!NativeEntityVisibility.tryFfmScan(this.entityXyz, this.rangeSquared, 1, this.playerXyz, this.x.length, this.hits)) {
                throw new IllegalStateException("Tracking FFM binding unavailable");
            }
            for (int i = 0; i < this.x.length; ++i) {
                if ((this.hits[i >>> 6] & (1L << (i & 63))) != 0 && (i & 3) != 0) {
                    this.results[count++] = i;
                }
            }
            return count;
        }
    }

    private static final class CountedQuery implements Probe {
        private final int width;
        private final int cap;
        private final boolean sorted;
        private final int[] ids;
        private final int[] types;
        private final double[] positions;
        private final double[] bounds;
        private final boolean[] alive;
        private final boolean[] spectators;
        private final int[] results;
        private final double[] distances;

        CountedQuery(int width, int cap, boolean sorted) {
            this.width = width;
            this.cap = cap;
            this.sorted = sorted;
            this.ids = new int[width];
            this.types = new int[width];
            this.positions = new double[width * 3];
            this.bounds = new double[width * 6];
            this.alive = new boolean[width];
            this.spectators = new boolean[width];
            this.results = new int[cap];
            this.distances = sorted ? new double[cap * 2] : null;
            final Random random = new Random(2833);
            for (int i = 0; i < width; ++i) {
                final double x = random.nextDouble(-24.0, 24.0);
                final double z = random.nextDouble(-24.0, 24.0);
                this.ids[i] = i;
                this.positions[i * 3] = x;
                this.positions[i * 3 + 2] = z;
                setBounds(this.bounds, i, x, 0.0, z, 0.6);
                this.alive[i] = (i & 15) != 0;
                this.spectators[i] = (i & 31) == 1;
            }
        }

        @Override
        public int[] results() { return this.results; }

        @Override
        public long consume(int count) {
            long value = Probe.super.consume(count);
            if (this.sorted) {
                for (int i = 0; i < count; ++i) {
                    value = value * 31 + Double.doubleToRawLongBits(this.distances[i]);
                }
            }
            return value;
        }

        @Override
        public int run(Backend backend, int sample) {
            final double x = (sample % 17) - 8.0;
            final double z = (sample % 23) - 11.0;
            final int count = switch (backend) {
                case JAVA -> NativeEntityQuery.javaQuery(x - 16, -1, z - 16, x + 16, 2, z + 16,
                    this.ids, this.types, this.positions, this.bounds, this.alive, this.spectators,
                    null, NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC, -1, this.sorted, this.cap, x, 0, z,
                    this.results, this.distances);
                case JNI -> NativeEntityQuery.queryJniCounted(x - 16, -1, z - 16, x + 16, 2, z + 16,
                    this.ids, this.types, this.positions, this.bounds, this.alive, this.spectators, this.width,
                    null, 3, -1, this.sorted, this.cap, x, 0, z, this.results, this.distances);
                case FFM -> NativeEntityQuery.queryFfmCounted(x - 16, -1, z - 16, x + 16, 2, z + 16,
                    this.ids, this.types, this.positions, this.bounds, this.alive, this.spectators, this.width,
                    null, 3, -1, this.sorted, this.cap, x, 0, z, this.results, this.distances);
            };
            if (count < 0) throw new IllegalStateException("Query " + backend + " binding unavailable");
            return count;
        }
    }

    private static final class Offset implements Probe {
        private final int width;
        private final double[] moving = {-0.3, 0, -0.3, 0.3, 1.95, 0.3};
        private final double[] bounds;
        private final int[] result = new int[2];

        Offset(int width) {
            this.width = width;
            this.bounds = new double[6 * width];
            final Random random = new Random(2780);
            for (int i = 0; i < width; ++i) {
                setBounds(this.bounds, i, random.nextDouble(-2, 3), random.nextDouble(-1, 2),
                    random.nextDouble(-2, 3), 0.3);
            }
        }

        @Override
        public int[] results() { return this.result; }

        @Override
        public int run(Backend backend, int sample) {
            final int axis = sample % 3;
            final double desired = (sample % 17 - 8.5) / 50.0;
            final double value = switch (backend) {
                case JAVA -> NativeCollisionSweep.javaCalcMaxOffset(axis, this.moving, desired, this.bounds, this.width);
                case JNI -> NativeCollisionSweep.calcMaxOffsetJni(axis, this.moving, desired, this.bounds, this.width);
                case FFM -> NativeCollisionSweep.calcMaxOffsetFfm(axis, this.moving, desired, this.bounds, this.width);
            };
            writeBits(this.result, 0, value);
            return 2;
        }
    }

    private static final class Collision implements Probe {
        private static final AABB MOVING = new AABB(-0.3, 0, -0.3, 0.3, 1.95, 0.3);
        private final List<AABB> obstacles;
        private final int mode;
        private final int[] result;

        Collision(int width, int mode) {
            this.mode = mode;
            this.result = new int[mode == 0 ? 2 : 6];
            this.obstacles = new ArrayList<>(width);
            final List<AABB> fixtures = List.of(
                new AABB(0.8, -2, -2, 2, 4, 2), new AABB(-2, -1, -2, 2, -0.25, 2),
                new AABB(-2, -2, 0.9, 2, 4, 2), new AABB(-2, 2.4, -2, 2, 4, 2),
                new AABB(-2, -2, -2, -0.8, 4, 2), new AABB(-2, -2, -2, 2, 4, -0.9));
            for (int i = 0; i < width; ++i) {
                this.obstacles.add(i < fixtures.size() ? fixtures.get(i) : new AABB(20 + i, 0, 0, 21 + i, 1, 1));
            }
        }

        @Override
        public int[] results() { return this.result; }

        @Override
        public int run(Backend backend, int sample) {
            // Pack once per movement, as the production context does across eligible axes.
            final double[] packed = backend == Backend.JAVA ? null : NativeCollisionSweep.flattenAabbs(this.obstacles);
            final double scale = (sample % 4 + 1) * 0.3;
            double x = (sample & 1) == 0 ? scale : -scale;
            double y = (sample & 2) == 0 ? scale * 0.5 : -scale * 0.5;
            double z = (sample & 4) == 0 ? scale * 0.75 : -scale * 1.25;
            if (this.mode == 0) {
                final int axis = sample % 3;
                writeBits(this.result, 0, axis(backend, axis, MOVING, axis == 0 ? x : axis == 1 ? y : z, packed));
                return 2;
            }
            final boolean yzx = Math.abs(x) < Math.abs(z);
            final Vec3 adjusted;
            if (this.mode == 2 && backend != Backend.JAVA) {
                final double[] movement = {x, y, z};
                final boolean success = backend == Backend.JNI
                    ? NativeCollisionSweep.adjustMovementJni(NativeCollisionSweep.SweepKind.AOS,
                        encode(MOVING), movement, packed, this.obstacles.size(), yzx)
                    : NativeCollisionSweep.adjustMovementFfm(NativeCollisionSweep.SweepKind.AOS,
                        encode(MOVING), movement, packed, this.obstacles.size(), yzx);
                if (!success) throw new IllegalStateException("Collision sweep " + backend + " unavailable");
                adjusted = new Vec3(movement[0], movement[1], movement[2]);
            } else {
                AABB current = MOVING;
                y = axis(backend, 1, current, y, packed);
                if (y != 0.0) current = CollisionUtil.offsetY(current, y);
                if (yzx) {
                    z = axis(backend, 2, current, z, packed);
                    if (z != 0.0) current = CollisionUtil.offsetZ(current, z);
                }
                x = axis(backend, 0, current, x, packed);
                if (!yzx) {
                    if (x != 0.0) current = CollisionUtil.offsetX(current, x);
                    z = axis(backend, 2, current, z, packed);
                }
                adjusted = new Vec3(x, y, z);
            }
            writeBits(this.result, 0, adjusted.x);
            writeBits(this.result, 2, adjusted.y);
            writeBits(this.result, 4, adjusted.z);
            return 6;
        }

        private double axis(Backend backend, int axis, AABB current, double value, double[] packed) {
            if (backend == Backend.JAVA) {
                for (int i = 0; i < this.obstacles.size(); ++i) {
                    final AABB target = this.obstacles.get(i);
                    value = switch (axis) {
                        case 0 -> CollisionUtil.collideX(target, current, value);
                        case 1 -> CollisionUtil.collideY(target, current, value);
                        default -> CollisionUtil.collideZ(target, current, value);
                    };
                }
                return value;
            }
            return backend == Backend.JNI
                ? NativeCollisionSweep.calcMaxOffsetJni(axis, encode(current), value, packed, this.obstacles.size())
                : NativeCollisionSweep.calcMaxOffsetFfm(axis, encode(current), value, packed, this.obstacles.size());
        }

        private static double[] encode(AABB box) {
            return new double[] {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ};
        }
    }

    private static final class Ray implements Probe {
        private final NativeLineOfSight.SolidMask[] masks = new NativeLineOfSight.SolidMask[4];
        private final double toX;
        private final double toY;
        private final double toZ;
        private final int[] result = new int[1];

        Ray(int visits, int distance) {
            final int dx = visits > 0 ? visits - 23 : distance;
            final double dy = visits > 0 ? 6 : 0.25;
            final double dz = visits > 0 ? 7 : 0.25;
            this.toX = 1.5 + dx;
            this.toY = 1.5 + dy;
            this.toZ = 1.5 + dz;
            // Match computeRaySolidMask's one-block padding around both endpoints.
            final int sizeX = dx + 3;
            final int sizeY = (int) dy + 3;
            final int sizeZ = (int) dz + 3;
            for (int lane = 0; lane < this.masks.length; ++lane) {
                final byte[] cells = new byte[sizeX * sizeY * sizeZ];
                if (lane != 0) {
                    final double t = lane == 1 ? 0.23 : lane == 2 ? 0.53 : 0.83;
                    final int x = (int) (1.5 + dx * t);
                    final int y = (int) (1.5 + dy * t);
                    final int z = (int) (1.5 + dz * t);
                    cells[(y * sizeZ + z) * sizeX + x] = 1;
                }
                this.masks[lane] = new NativeLineOfSight.SolidMask(cells, 0, 0, 0, sizeX, sizeY, sizeZ);
                final long expectedVisits = visits > 0 ? visits : distance + 10L;
                if (NativeLineOfSight.maxMaskVisits(this.masks[lane]) != expectedVisits) throw new AssertionError("LOS visit bound");
            }
        }

        @Override
        public int[] results() { return this.result; }

        @Override
        public int run(Backend backend, int sample) {
            final NativeLineOfSight.SolidMask mask = this.masks[sample & 3];
            final boolean reverse = (sample & 4) != 0;
            final double fromX = reverse ? this.toX : 1.5;
            final double fromY = reverse ? this.toY : 1.5;
            final double fromZ = reverse ? this.toZ : 1.5;
            final double toX = reverse ? 1.5 : this.toX;
            final double toY = reverse ? 1.5 : this.toY;
            final double toZ = reverse ? 1.5 : this.toZ;
            final boolean visible = switch (backend) {
                case JAVA -> NativeLineOfSight.hasLineOfSightJava(fromX, fromY, fromZ, toX, toY, toZ, mask);
                case JNI -> NativeLineOfSight.hasLineOfSightJni(fromX, fromY, fromZ, toX, toY, toZ, mask);
                case FFM -> NativeLineOfSight.hasLineOfSightFfm(fromX, fromY, fromZ, toX, toY, toZ, mask);
            };
            this.result[0] = visible ? 1 : 0;
            if (visible != ((sample & 3) == 0)) throw new AssertionError("LOS fixture " + backend + " sample=" + sample);
            return 1;
        }
    }

    private static void writeBits(int[] result, int offset, double value) {
        final long bits = Double.doubleToRawLongBits(value);
        result[offset] = (int) (bits >>> 32);
        result[offset + 1] = (int) bits;
    }

    private static void setBounds(double[] bounds, int index, double x, double y, double z, double size) {
        final int base = index * 6;
        bounds[base] = x;
        bounds[base + 1] = y;
        bounds[base + 2] = z;
        bounds[base + 3] = x + size;
        bounds[base + 4] = y + size;
        bounds[base + 5] = z + size;
    }
}
