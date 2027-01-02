package com.latticemc.lattice.nativelib;

import com.latticemc.lattice.bootstrap.LatticeNativeLoader;
import com.sun.management.ThreadMXBean;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.net.JarURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * 真实 maxResults 的 columns 微基准，用于 query scratch 候选与门禁取证。
 * 参数为 [sorted|unsorted|both] [256,257,642,643] [1,16,17,0] [false|true]；
 * 可另选 32、384、512、1024 和 limit 32，可只选一个 group/width/limit。reverse 必须另起独立 JVM。
 *
 * <p>每次计时操作从固定的 64-phase 快照完整更新重用 columns，随后执行显式 Java/JNI/FFM
 * counted 接口（包含其打包、native 调用及 copyback），消费全部有效 ID、raw distance 和 ordinal。
 * 快照创建和 parity 在计时外。没有真实 entity getter、world collection、ID map、Java 后置
 * predicate 或整服负载，因此不能单独替代 EntityQueryProductionBenchmark 或整服验收。
 * 后者查询 maxResults=0 后消费 cap=1，不能证明真实 top-k。
 *
 * <p>输出 capacity 始终为 width，独立于 maxResults；sorted distances 为 2*capacity。
 * 无 alias、allowed types 为 null，sorted/full 的 FFM scratch 为 102*width 字节，
 * 642/643 跨过 64 KiB。其他形状打印各自布局，不能把有限 limit 称为同一 scratch 边界。
 *
 * <p>启动前必须指定 -Dlattice.entityQueryLimitBenchmark.productionJar=实际生产jar绝对路径。
 * 启动时打印 harness-sha256；首次取指纹的运行若未指定
 * -Dlattice.entityQueryLimitBenchmark.harnessSha256=该指纹，会在加载 native 和计时前失败。
 * before/after 使用同一已编译 harness 及依赖、相同 JDK/VM 参数，仅替换生产 jar，固定该指纹；
 * 各关键生产类必须来自指定 jar，harness 必须来自独立 origin。不得把两次不同 harness 的结果配对。
 * native 必须取自该 jar 的当前平台资源，拒绝 lattice.native.path 外部覆盖；核验资源来源并打印
 * SHA-256，避免 before/after 误用同一外部旧库。native access 由调用方预先配置，后端缺失即失败。
 *
 * <p>每 case 三后端使用共同 iterations。校准要求连续三窗各后端 CPU >=300ms，且各后端
 * 三窗 CPU/op 的 max/min <=1.20；五轮 warmup 后再次校准，随后九轮正式样本 CPU >=100ms。
 * 可选 -Dlattice.entityQueryLimitBenchmark.fixedIterations=N，默认 0 使用上述校准；正值要求
 * 单 group（不能 both）、单 width、单 limit，跳过两次校准，固定 N 执行五轮 warmup、九轮正式。
 * runner 可由独立校准日志选取共同 N 后强制 ABBA；固定模式不调整 N，不选窗、不补采。
 * 两个 jar 独立校准的结果不构成 strict paired scratch B/A。
 * 所有窗 wall <=5s，包含超时窗的原始 counter/checksum 均打印；失败立即终止，整个运行无 summary。
 * 此类只提供 main；构建、独立 JVM 调度及 before/after 配对由调用方负责。
 */
public final class EntityQueryLimitBenchmark {
    private static final String PROPERTY = "lattice.entityQueryLimitBenchmark.";
    private static final Backend[] BACKENDS = Backend.values();
    private static final int PHASES = 64;
    private static final int WARMUPS = 5;
    private static final int SAMPLES = 9;
    private static final int STEADY_WINDOWS = 3;
    private static final double STEADY_RATIO = 1.20;
    private static final long CALIBRATION_CPU_NS = 300_000_000L;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static final int ID_SENTINEL = Integer.MIN_VALUE;
    private static final double DISTANCE_SENTINEL = -0x1.abcdefp90;
    private static final NativeEntityQuery.PredicateKind PREDICATE =
        NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC;
    private static volatile long blackhole;
    private static boolean started;

    private EntityQueryLimitBenchmark() {}

    public static synchronized void main(String[] args) throws Throwable {
        if (started) throw new IllegalStateException("Each invocation, including reverse, requires a fresh JVM");
        started = true;
        if (args.length > 4) throw new IllegalArgumentException("Expected group widths limits reverse");
        final String group = args.length > 0 ? args[0] : "both";
        if (!List.of("sorted", "unsorted", "both").contains(group)) {
            throw new IllegalArgumentException("group must be sorted, unsorted or both");
        }
        final int[] widths = options(args.length > 1 ? args[1] : "256,257,642,643",
            new int[] {32, 256, 257, 384, 512, 642, 643, 1024});
        final int[] limits = options(args.length > 2 ? args[2] : "1,16,17,0", new int[] {1, 16, 17, 32, 0});
        final String reverseOption = args.length > 3 ? args[3] : "false";
        if (!reverseOption.equals("true") && !reverseOption.equals("false")) {
            throw new IllegalArgumentException("reverse must be false or true");
        }
        final boolean reverse = Boolean.parseBoolean(reverseOption);
        final int fixedIterations = Integer.parseInt(System.getProperty(PROPERTY + "fixedIterations", "0"));
        if (fixedIterations < 0) throw new IllegalArgumentException("fixedIterations must be >=0");
        if (fixedIterations > 0 && (group.equals("both") || widths.length != 1 || limits.length != 1)) {
            throw new IllegalArgumentException("fixedIterations requires one group, one width and one limit");
        }
        verifyOrigins();
        LatticeNative.ensureLoaded();
        if (!NativeEntityQuery.isAvailable() || !LatticeNative.isLoaded()) {
            throw new IllegalStateException("JNI library required: " + LatticeNative.failureReason());
        }
        if (LatticeNative.VERIFY) throw new IllegalStateException("Disable lattice.verify for timing");
        final MethodHandle javaQuery = javaCountedHandle();
        final ThreadMXBean bean = measurementBean();
        emit("run,pid=%d,java=%s,cpu=%s,group=%s,widths=%s,limits=%s,reverse=%b,warmups=%d,samples=%d,fixed=%b,fixed-iterations=%d",
            ProcessHandle.current().pid(), Runtime.version(), LatticeNative.cpuSummary(), group,
            Arrays.toString(widths), Arrays.toString(limits), reverse, WARMUPS, SAMPLES,
            fixedIterations > 0, fixedIterations);
        emit("boundary=snapshot-update+columns-packing+explicit-counted-backend+backend-copyback+all-valid-result-consumption");
        emit("excluded=real-entity-getters+entity-construction+world+id-map+post-predicate+whole-server;selector-policy=not-measured");
        emit("calibration,target-cpu-ns=%d,consecutive-windows=%d,max-min-cpu-op-ratio=%.2f,min-sample-cpu-ns=%d,max-wall-ns=%d",
            CALIBRATION_CPU_NS, STEADY_WINDOWS, STEADY_RATIO, MIN_CPU_NS, MAX_WALL_NS);
        emit("sample,group,width,max-results,capacity,stage,round,slot,backend,requested-iterations,completed-iterations,seed,wall-start,wall-end,cpu-start,cpu-end,bytes-start,bytes-end,wall-ns,cpu-ns,allocated-bytes,checksum,expected-checksum");
        final List<Result> results = new ArrayList<>();
        for (int width : widths) {
            for (boolean sorted : new boolean[] {true, false}) {
                if (sorted && group.equals("unsorted") || !sorted && group.equals("sorted")) continue;
                for (int limit : limits) {
                    final Probe probe = new Probe(width, limit, sorted, javaQuery);
                    final long parity = probe.verify();
                    int iterations = fixedIterations > 0 ? fixedIterations
                        : calibrate(probe, bean, reverse, 64, "calibrate-before");
                    for (int round = 0; round < WARMUPS; ++round) {
                        runRound(probe, bean, reverse, iterations, "warmup", round, MIN_CPU_NS);
                    }
                    if (fixedIterations == 0) {
                        iterations = calibrate(probe, bean, reverse, iterations, "calibrate-after");
                    }
                    final Sample[][] samples = new Sample[BACKENDS.length][SAMPLES];
                    for (int round = 0; round < SAMPLES; ++round) {
                        final Sample[] window = runRound(probe, bean, reverse, iterations, "measure", round, MIN_CPU_NS);
                        for (Backend backend : BACKENDS) samples[backend.ordinal()][round] = window[backend.ordinal()];
                    }
                    results.add(new Result(probe.group(), width, limit, iterations, parity, samples));
                }
            }
        }
        // Defer every summary until every requested case has passed.
        emit("summary,group,width,max-results,capacity,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,cpu-p50-ns/op,cpu-p90-ns/op,bytes-p50/op,parity-checksum");
        for (Result result : results) result.print();
        emit("complete,blackhole=%d", blackhole);
    }

    private static int[] options(String text, int[] supported) {
        final int[] values = Arrays.stream(text.split(",", -1)).mapToInt(Integer::parseInt).toArray();
        if (values.length == 0 || values.length > supported.length
            || Arrays.stream(values).distinct().count() != values.length) {
            throw new IllegalArgumentException("Expected distinct supported values: " + text);
        }
        for (int value : values) {
            if (Arrays.stream(supported).noneMatch(candidate -> candidate == value)) {
                throw new IllegalArgumentException("Unsupported value: " + value);
            }
        }
        return values;
    }

    private static int calibrate(Probe probe, ThreadMXBean bean, boolean reverse, int initial, String stage)
        throws Throwable {
        int iterations = initial;
        int consecutive = 0;
        final Sample[][] steady = new Sample[STEADY_WINDOWS][];
        for (int round = 0; round < 36; ++round) {
            final Sample[] values = runRound(probe, bean, reverse, iterations, stage, round, 0);
            long minCpu = Long.MAX_VALUE;
            double factor = 1.25;
            for (Sample value : values) {
                minCpu = Math.min(minCpu, value.cpu());
                final double estimate = value.cpu() > 0 ? (double) CALIBRATION_CPU_NS / value.cpu()
                    : 2.0 * CALIBRATION_CPU_NS / Math.max(1L, value.wall());
                factor = Math.max(factor, estimate * 1.25);
            }
            if (minCpu >= CALIBRATION_CPU_NS) {
                steady[consecutive % STEADY_WINDOWS] = values;
                ++consecutive;
                if (consecutive >= STEADY_WINDOWS && stable(steady)) {
                    emit("calibrated,%s,stage=%s,iterations=%d,min-current-cpu-ns=%d,consecutive=%d",
                        probe.description(), stage, iterations, minCpu, consecutive);
                    return iterations;
                }
                continue;
            }
            consecutive = 0;
            final int next = (int) Math.min(MAX_ITERATIONS,
                Math.ceil(iterations * Math.min(16.0, factor)));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException("Common iterations did not reach three steady CPU windows: " + probe.description());
    }

    private static boolean stable(Sample[][] windows) {
        for (Backend backend : BACKENDS) {
            long minimum = Long.MAX_VALUE;
            long maximum = 0;
            for (Sample[] window : windows) {
                minimum = Math.min(minimum, window[backend.ordinal()].cpu());
                maximum = Math.max(maximum, window[backend.ordinal()].cpu());
            }
            // Iterations are identical throughout these consecutive windows.
            if ((double) maximum / minimum > STEADY_RATIO) return false;
        }
        return true;
    }

    private static Sample[] runRound(Probe probe, ThreadMXBean bean, boolean reverse, int iterations,
                                    String stage, int round, long minimumCpu) throws Throwable {
        final int seed = (round * 11 + (stage.equals("measure") ? 29 : stage.equals("warmup") ? 7 : 43)) & 63;
        final Sample[] values = new Sample[BACKENDS.length];
        for (int slot = 0; slot < BACKENDS.length; ++slot) {
            final int forward = (round + slot) % BACKENDS.length;
            final Backend backend = BACKENDS[reverse ? BACKENDS.length - 1 - forward : forward];
            final Sample value = sample(probe, bean, backend, iterations, seed);
            final long expected = probe.expectedChecksum(value.completed, seed);
            emit("sample,%s,%d,%d,%d,%s,%d,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d",
                probe.group(), probe.width, probe.limit, probe.width, stage, round, slot, backend.label,
                iterations, value.completed, seed, value.wallStart, value.wallEnd,
                value.cpuStart, value.cpuEnd, value.bytesStart, value.bytesEnd,
                value.wall(), value.cpu(), value.bytes(), value.checksum, expected);
            if (value.failure != null) {
                emit("sample-failure,%s,stage=%s,round=%d,backend=%s,completed=%d,error=%s",
                    probe.description(), stage, round, backend.label, value.completed, value.failure);
                throw value.failure;
            }
            if (value.completed != iterations || value.wall() > MAX_WALL_NS || value.wall() <= 0
                || value.cpuStart < 0 || value.bytesStart < 0 || value.cpu() < minimumCpu
                || value.cpu() < 0 || value.bytes() < 0 || value.checksum != expected) {
                throw new IllegalStateException("Rejected sample; no summary: " + probe.description()
                    + " stage=" + stage + " round=" + round + " backend=" + backend.label);
            }
            blackhole = Long.rotateLeft(blackhole, 1) ^ value.checksum;
            values[backend.ordinal()] = value;
        }
        return values;
    }

    private static Sample sample(Probe probe, ThreadMXBean bean, Backend backend, int iterations, int seed)
        throws Throwable {
        final long threadId = Thread.currentThread().threadId();
        final long bytesStart = bean.getThreadAllocatedBytes(threadId);
        final long cpuStart = bean.getCurrentThreadCpuTime();
        final long wallStart = System.nanoTime();
        long checksum = 0;
        int completed = 0;
        Throwable failure = null;
        try {
            while (completed < iterations) {
                final int end = completed + Math.min(PHASES, iterations - completed);
                while (completed < end) {
                    final Input input = probe.inputs[(completed + seed) & 63];
                    probe.fill(input);
                    checksum = checksum * 31 + probe.consume(probe.query(backend, input));
                    ++completed;
                }
                if (System.nanoTime() - wallStart > MAX_WALL_NS) break;
            }
        } catch (Throwable error) {
            failure = error;
        }
        final long wallEnd = System.nanoTime();
        final long cpuEnd = bean.getCurrentThreadCpuTime();
        final long bytesEnd = bean.getThreadAllocatedBytes(threadId);
        return new Sample(wallStart, wallEnd, cpuStart, cpuEnd, bytesStart, bytesEnd, completed, checksum, failure);
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        if (!bean.isThreadCpuTimeEnabled() || !bean.isThreadAllocatedMemoryEnabled()) {
            throw new IllegalStateException("Thread counters could not be enabled");
        }
        return bean;
    }

    private static MethodHandle javaCountedHandle() throws ReflectiveOperationException {
        return MethodHandles.privateLookupIn(NativeEntityQuery.class, MethodHandles.lookup()).findStatic(
            NativeEntityQuery.class, "javaQueryCounted", MethodType.methodType(int.class,
                double.class, double.class, double.class, double.class, double.class, double.class,
                int[].class, int[].class, double[].class, double[].class, boolean[].class, boolean[].class,
                int.class, int[].class, NativeEntityQuery.PredicateKind.class, int.class, boolean.class,
                int.class, double.class, double.class, double.class, int[].class, double[].class));
    }

    private enum Backend {
        JAVA("JAVA_COUNTED_PRIVATE_METHOD_HANDLE"), JNI("JNI_COUNTED_FORCED"), FFM("FFM_COUNTED_FORCED");
        private final String label;
        Backend(String label) { this.label = label; }
    }

    private record Row(int id, int type, double x, double y, double z,
                       double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                       boolean alive, boolean spectator) {}

    private record Input(Row[] rows, double x, double y, double z, int excluded) {}
    private record Hit(int id, double distance, int ordinal) {}

    private static final class Probe {
        private final int width;
        private final int limit;
        private final boolean sorted;
        private final MethodHandle javaQuery;
        private final Input[] inputs = new Input[PHASES];
        private final long[] hashes = new long[PHASES];
        private final int[] ids;
        private final int[] types;
        private final double[] positions;
        private final double[] boxes;
        private final boolean[] alive;
        private final boolean[] spectators;
        private final int[] output;
        private final double[] distances;

        private Probe(int width, int limit, boolean sorted, MethodHandle javaQuery) {
            this.width = width;
            this.limit = limit;
            this.sorted = sorted;
            this.javaQuery = javaQuery;
            this.ids = new int[width];
            this.types = new int[width];
            this.positions = new double[width * 3];
            this.boxes = new double[width * 6];
            this.alive = new boolean[width];
            this.spectators = new boolean[width];
            this.output = new int[width];
            this.distances = new double[width * (sorted ? 2 : 1)];
            for (int phase = 0; phase < PHASES; ++phase) {
                final Row[] rows = new Row[width];
                for (int i = 0; i < width; ++i) {
                    final int index = phase % 2 == 0 ? (i + phase * 13) % width
                        : width - 1 - (i + phase * 13) % width;
                    final int pair = index / 2;
                    final double x = (pair * 37 % 101 - 50) * 0.375 + (phase % 5) * 0.125;
                    final double y = (pair % 7) * 0.125 + (phase % 3) * 0.25;
                    final double z = (pair * 53 % 103 - 51) * 0.375 - (phase % 11) * 0.125;
                    rows[i] = new Row(10_000 + phase * 4096 + index, (index + phase) % 3,
                        x, y, z, x - 0.3, y, z - 0.3, x + 0.3, y + 1.95, z + 0.3,
                        (index + phase) % 19 != 0, (index + phase) % 23 == 0);
                }
                this.inputs[phase] = new Input(rows, (phase % 9 - 4) * 0.25, (phase % 3) * 0.125,
                    (phase % 11 - 5) * 0.25, rows[width / 3].id);
            }
        }

        private String group() { return this.sorted ? "sorted" : "unsorted"; }
        private String description() { return this.group() + ",width=" + this.width + ",max-results=" + this.limit; }

        private void fill(Input input) {
            for (int i = 0; i < this.width; ++i) {
                final Row row = input.rows[i];
                this.ids[i] = row.id;
                this.types[i] = row.type;
                this.positions[i * 3] = row.x;
                this.positions[i * 3 + 1] = row.y;
                this.positions[i * 3 + 2] = row.z;
                this.boxes[i * 6] = row.minX;
                this.boxes[i * 6 + 1] = row.minY;
                this.boxes[i * 6 + 2] = row.minZ;
                this.boxes[i * 6 + 3] = row.maxX;
                this.boxes[i * 6 + 4] = row.maxY;
                this.boxes[i * 6 + 5] = row.maxZ;
                this.alive[i] = row.alive;
                this.spectators[i] = row.spectator;
            }
        }

        private int query(Backend backend, Input input) throws Throwable {
            final int count;
            if (backend == Backend.JAVA) {
                count = (int) this.javaQuery.invokeExact(-64.0, -8.0, -64.0, 64.0, 16.0, 64.0,
                    this.ids, this.types, this.positions, this.boxes, this.alive, this.spectators, this.width,
                    (int[]) null, PREDICATE, input.excluded, this.sorted, this.limit,
                    input.x, input.y, input.z, this.output, this.distances);
            } else if (backend == Backend.JNI) {
                count = NativeEntityQuery.queryJniCounted(-64, -8, -64, 64, 16, 64,
                    this.ids, this.types, this.positions, this.boxes, this.alive, this.spectators, this.width,
                    null, PREDICATE.ordinal(), input.excluded, this.sorted, this.limit,
                    input.x, input.y, input.z, this.output, this.distances);
            } else {
                count = NativeEntityQuery.queryFfmCounted(-64, -8, -64, 64, 16, 64,
                    this.ids, this.types, this.positions, this.boxes, this.alive, this.spectators, this.width,
                    null, PREDICATE.ordinal(), input.excluded, this.sorted, this.limit,
                    input.x, input.y, input.z, this.output, this.distances);
            }
            final int maximum = this.limit == 0 ? this.width : Math.min(this.limit, this.width);
            if (count < 0 || count > maximum) {
                throw new AssertionError("Required backend missing or invalid count=" + count
                    + " backend=" + backend.label + " " + this.description());
            }
            return count;
        }

        private long consume(int count) {
            long hash = count;
            for (int i = 0; i < count; ++i) {
                hash = hash * 31 + this.output[i];
                hash = hash * 31 + Double.doubleToRawLongBits(this.distances[i]);
                if (this.sorted) hash = hash * 31 + Double.doubleToRawLongBits(this.distances[this.width + i]);
            }
            return hash;
        }

        private long expectedChecksum(int iterations, int seed) {
            long hash = 0;
            for (int i = 0; i < iterations; ++i) hash = hash * 31 + this.hashes[(i + seed) & 63];
            return hash;
        }

        private long verify() throws Throwable {
            final int nativeCapacity = this.limit == 0 ? this.width : Math.min(this.limit, this.width);
            final long scratch = 82L * this.width + (this.sorted ? 20L : 12L) * nativeCapacity;
            if (this.sorted && this.limit == 0 && scratch != 102L * this.width) {
                throw new AssertionError("Unexpected full scratch accounting");
            }
            emit("case,%s,capacity=%d,distance-values=%d,alias=false,allowed-count=0,ffm-scratch-bytes=%d,ffm-64k-overflow=%b",
                this.description(), this.width, this.distances.length, scratch, scratch > 65536);
            long parity = 0;
            for (int phase = 0; phase < PHASES; ++phase) {
                this.hashes[phase] = this.verifyInput(this.inputs[phase], true, "phase=" + phase);
                if (phase > 0 && this.hashes[phase] == this.hashes[phase - 1]) {
                    throw new AssertionError("Fixture must expose stale input reuse");
                }
                parity = parity * 31 + this.hashes[phase];
            }
            // Duplicate IDs at equal distance require ordinals, not an ID->row map.
            for (int nanIndex : new int[] {-1, 0, 16, 17, this.width - 1}) {
                final Row[] rows = new Row[this.width];
                for (int i = 0; i < rows.length; ++i) {
                    final double x = i == nanIndex ? Double.longBitsToDouble(0x7ff800000000002aL) : (i / 2) % 9;
                    rows[i] = new Row(700 + i / 2, 1, x, 0, 0, -1, -1, -1, 1, 1, 1, true, false);
                }
                parity = parity * 31 + this.verifyInput(new Input(rows, 0, 0, 0, -1), nanIndex < 0,
                    "duplicate-tie-nan-index=" + nanIndex);
            }
            // Restore finite data after adversarial parity before any timing.
            this.fill(this.inputs[0]);
            emit("parity,%s,phases=%d,adversarial=5,ids=raw,distances=raw,ordinals=raw,tails=all,checksum=%d,JAVA=required,JNI=required,FFM=required",
                this.description(), PHASES, parity);
            return parity;
        }

        private long verifyInput(Input input, boolean finite, String context) throws Throwable {
            this.fill(input);
            this.resetOutputs();
            final int expectedCount = this.query(Backend.JAVA, input);
            final int[] expectedIds = this.output.clone();
            final double[] expectedDistances = this.distances.clone();
            if (finite) this.verifyFiniteOracle(input, expectedCount);
            this.verifyTails(expectedCount);
            this.verifyColumns(input);
            final long hash = this.consume(expectedCount);
            for (Backend backend : BACKENDS) {
                // The same arrays see changing phases; no prepared/stale native input is used.
                this.fill(input);
                this.resetOutputs();
                final int count = this.query(backend, input);
                if (count != expectedCount || !Arrays.equals(this.output, expectedIds)) {
                    throw new AssertionError("ID/count parity " + this.description() + " " + context + " " + backend.label);
                }
                for (int i = 0; i < this.distances.length; ++i) {
                    if (Double.doubleToRawLongBits(this.distances[i]) != Double.doubleToRawLongBits(expectedDistances[i])) {
                        throw new AssertionError("Raw distance/ordinal/tail parity index=" + i + " "
                            + this.description() + " " + context + " " + backend.label);
                    }
                }
                this.verifyTails(count);
                this.verifyColumns(input);
                if (this.consume(count) != hash) throw new AssertionError("Consumption parity " + backend.label);
            }
            return hash;
        }

        private void verifyFiniteOracle(Input input, int count) {
            final List<Hit> hits = new ArrayList<>();
            for (int i = 0; i < input.rows.length; ++i) {
                final Row row = input.rows[i];
                if (!row.alive || row.spectator || row.id == input.excluded
                    || row.maxX < -64 || row.minX > 64 || row.maxY < -8 || row.minY > 16
                    || row.maxZ < -64 || row.minZ > 64) continue;
                final double dx = row.x - input.x, dy = row.y - input.y, dz = row.z - input.z;
                hits.add(new Hit(row.id, this.sorted ? dx * dx + dy * dy + dz * dz : 0.0, i));
            }
            if (this.sorted) {
                hits.sort(Comparator.comparingDouble(Hit::distance)
                    .thenComparing(Comparator.comparingInt(Hit::ordinal).reversed()));
            }
            final int wanted = Math.min(hits.size(), this.limit == 0 ? this.width : Math.min(this.width, this.limit));
            if (count != wanted) throw new AssertionError("Java counted limit/count oracle " + this.description());
            for (int i = 0; i < count; ++i) {
                final Hit hit = hits.get(i);
                if (this.output[i] != hit.id
                    || Double.doubleToRawLongBits(this.distances[i]) != Double.doubleToRawLongBits(hit.distance)
                    || this.sorted && this.distances[this.width + i] != hit.ordinal) {
                    throw new AssertionError("Java counted ID/distance/ordinal oracle " + this.description() + " index=" + i);
                }
            }
        }

        private void resetOutputs() {
            Arrays.fill(this.output, ID_SENTINEL);
            Arrays.fill(this.distances, DISTANCE_SENTINEL);
        }

        private void verifyTails(int count) {
            for (int i = count; i < this.width; ++i) {
                if (this.output[i] != ID_SENTINEL || this.distances[i] != DISTANCE_SENTINEL
                    || this.sorted && this.distances[this.width + i] != DISTANCE_SENTINEL) {
                    throw new AssertionError("Output tail modified index=" + i + " " + this.description());
                }
            }
        }

        private void verifyColumns(Input input) {
            for (int i = 0; i < this.width; ++i) {
                final Row row = input.rows[i];
                if (this.ids[i] != row.id || this.types[i] != row.type
                    || this.alive[i] != row.alive || this.spectators[i] != row.spectator) {
                    throw new AssertionError("Input column modified " + this.description());
                }
                final double[] expected = {row.x, row.y, row.z, row.minX, row.minY, row.minZ, row.maxX, row.maxY, row.maxZ};
                for (int j = 0; j < expected.length; ++j) {
                    final double actual = j < 3 ? this.positions[i * 3 + j] : this.boxes[i * 6 + j - 3];
                    if (Double.doubleToRawLongBits(actual) != Double.doubleToRawLongBits(expected[j])) {
                        throw new AssertionError("Input double column modified " + this.description());
                    }
                }
            }
        }
    }

    private record Sample(long wallStart, long wallEnd, long cpuStart, long cpuEnd,
                          long bytesStart, long bytesEnd, int completed, long checksum, Throwable failure) {
        private long wall() { return this.wallEnd - this.wallStart; }
        private long cpu() { return this.cpuEnd - this.cpuStart; }
        private long bytes() { return this.bytesEnd - this.bytesStart; }
    }

    private record Result(String group, int width, int limit, int iterations, long parity, Sample[][] samples) {
        private void print() {
            for (Backend backend : BACKENDS) {
                final double[] wall = new double[SAMPLES], cpu = new double[SAMPLES], bytes = new double[SAMPLES];
                for (int i = 0; i < SAMPLES; ++i) {
                    final Sample sample = this.samples[backend.ordinal()][i];
                    wall[i] = (double) sample.wall() / this.iterations;
                    cpu[i] = (double) sample.cpu() / this.iterations;
                    bytes[i] = (double) sample.bytes() / this.iterations;
                }
                Arrays.sort(wall);
                Arrays.sort(cpu);
                Arrays.sort(bytes);
                emit("summary,%s,%d,%d,%d,%s,%d,%.2f,%.2f,%.2f,%.2f,%.2f,%d", this.group, this.width,
                    this.limit, this.width, backend.label, this.iterations, wall[4], wall[8], cpu[4], cpu[8], bytes[4], this.parity);
            }
        }
    }

    private static void verifyOrigins() throws Exception {
        final Path production = Path.of(required("productionJar")).toRealPath();
        if (!Files.isRegularFile(production) || !production.getFileName().toString().endsWith(".jar")) {
            throw new IllegalArgumentException("productionJar must be a production jar file: " + production);
        }
        final Path harness = origin(EntityQueryLimitBenchmark.class);
        if (Files.isSameFile(production, harness)) throw new IllegalStateException("Harness must have an independent origin");
        for (String name : List.of("NativeEntityQuery", "NativeEntityQuery$PredicateKind", "NativeEntityQuery$ForeignQuery",
            "LatticeNative", "EntityForeign", "QueryFfm", "EntityDowncalls")) {
            final Class<?> type = Class.forName("com.latticemc.lattice.nativelib." + name, false,
                EntityQueryLimitBenchmark.class.getClassLoader());
            final Path actual = origin(type);
            emit("origin,class=%s,path=%s", type.getName(), actual);
            if (!Files.isSameFile(production, actual)) throw new IllegalStateException("Unexpected production origin: " + type.getName());
        }
        final Class<?> loader = Class.forName("com.latticemc.lattice.bootstrap.LatticeNativeLoader", false,
            EntityQueryLimitBenchmark.class.getClassLoader());
        if (!Files.isSameFile(production, origin(loader))) throw new IllegalStateException("Unexpected native loader origin");
        final Class<?> cache = Class.forName("com.latticemc.lattice.bootstrap.NativeLibraryCache", false,
            loader.getClassLoader());
        if (!Files.isSameFile(production, origin(cache))) throw new IllegalStateException("Unexpected native cache origin");
        final List<Class<?>> classes = new ArrayList<>();
        harnessClasses(EntityQueryLimitBenchmark.class, classes);
        classes.sort(Comparator.comparing(Class::getName));
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (Class<?> type : classes) {
            if (!Files.isSameFile(harness, origin(type))) throw new IllegalStateException("Mixed harness origins: " + type.getName());
            digest.update(type.getName().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            try (InputStream stream = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                if (stream == null) throw new IllegalStateException("Missing harness bytecode: " + type.getName());
                digest.update(stream.readAllBytes());
            }
        }
        final String fingerprint = HexFormat.of().formatHex(digest.digest());
        emit("origin,harness=%s,harness-sha256=%s,production=%s,production-sha256=%s", harness,
            fingerprint, production, fileHash(production));
        emit("environment,class-path=%s,vm-arguments=%s", System.getProperty("java.class.path"),
            ManagementFactory.getRuntimeMXBean().getInputArguments());
        if (!fingerprint.equalsIgnoreCase(required("harnessSha256"))) {
            throw new IllegalStateException("Harness fingerprint mismatch; before/after must use identical compiled harness");
        }
        verifyNativeResource(production);
    }

    private static void verifyNativeResource(Path production) throws Exception {
        if (!System.getProperty("lattice.native.path", "").trim().isEmpty()) {
            throw new IllegalStateException("External lattice.native.path would invalidate production-jar-only comparison");
        }
        final LatticeNativeLoader.Platform platform = LatticeNativeLoader.detect();
        if (!platform.isSupported()) throw new IllegalStateException("Unsupported native platform: " + platform);
        final String resource = "META-INF/native/" + platform.tag() + "/"
            + platform.os().libPrefix + "lattice." + platform.os().libExt;
        final var url = LatticeNativeLoader.class.getClassLoader().getResource(resource);
        if (url == null || !(url.openConnection() instanceof JarURLConnection connection)
            || !Files.isSameFile(production, Path.of(connection.getJarFileURL().toURI()).toRealPath())
            || !resource.equals(connection.getEntryName())) {
            throw new IllegalStateException("Native resource must come directly from production jar: " + resource);
        }
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = connection.getInputStream()) {
            final byte[] buffer = new byte[65536];
            int count;
            while ((count = stream.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        emit("origin,native-source=bundled-production-jar,resource=%s,url=%s,native-sha256=%s,external-override=false",
            resource, url, HexFormat.of().formatHex(digest.digest()));
    }

    private static void harnessClasses(Class<?> type, List<Class<?>> classes) {
        classes.add(type);
        for (Class<?> nested : type.getDeclaredClasses()) harnessClasses(nested, classes);
    }

    private static Path origin(Class<?> type) throws Exception {
        if (type.getProtectionDomain().getCodeSource() == null) throw new IllegalStateException("Missing origin: " + type.getName());
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
    }

    private static String fileHash(Path path) throws Exception {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = Files.newInputStream(path)) {
            final byte[] buffer = new byte[65536];
            int count;
            while ((count = stream.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String required(String name) {
        final String value = System.getProperty(PROPERTY + name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Required -D" + PROPERTY + name);
        return value;
    }

    private static void emit(String format, Object... values) {
        System.out.println(String.format(Locale.ROOT, format, values));
    }
}
