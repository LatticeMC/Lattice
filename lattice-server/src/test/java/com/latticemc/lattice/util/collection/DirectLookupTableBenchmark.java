package com.latticemc.lattice.util.collection;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Table;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Standalone configuration-get workload; no Minecraft bootstrap, entities, ticks or JMH.
 * Each iteration replays 2000 independent EntityInput objects, each with queriesPerEntity gets.
 * Default inputs all share the same VILLAGER type row, not independent entity-ID rows.
 *
 * <p>Options: --case=all (or comma-separated case names), --warmup=5, --samples=9,
 * --iterations=0, --max-iterations=10000000, --min-cpu-ms=100,
 * --queries-per-entity=16, --reverse-first=false. Iterations count complete input replays;
 * a positive requested value is a calibration floor, not a promise to use short windows.
 *
 * <p>Both implementations and the HashBasedTable self-control run in this JVM with the same
 * immutable, pre-generated input array. Both measurement orders always run. PASS only means
 * checksum parity and sufficiently long measured CPU windows, not a performance improvement.
 * Cases have no production weights; an equal-weight composite would not estimate server gains.
 */
public final class DirectLookupTableBenchmark {
    private static final int ENTITIES = 2000;
    private static final int MISS_VALUE = -257;
    private static final RowKey VILLAGER = new RowKey(0);
    private static final RowKey OTHER_TYPE = new RowKey(1000);
    private static final String[] LABELS = {"hash", "direct", "hash-control"};
    private static volatile long blackhole;

    private DirectLookupTableBenchmark() {}

    public static void main(String[] args) {
        if (Arrays.asList(args).contains("--help")) {
            System.out.println("DirectLookupTableBenchmark --case=all|default-sensor,"
                + "default-behavior,default-column-miss,default-row-miss,dense-hit,mixed-shape"
                + " --warmup=5 --samples=9 --iterations=0 --max-iterations=10000000"
                + " --min-cpu-ms=100 --queries-per-entity=16 --reverse-first=false");
            System.out.println("--iterations is a floor; calibration may increase it for all arms.");
            return;
        }
        Options options = Options.parse(args);
        ThreadMXBean bean = measurementBean();
        long threadId = Thread.currentThread().threadId();
        print("DLT_CONFIG java=%s vm=%s os=%s arch=%s warmup=%d samples=%d"
                + " requestedIterations=%d maxIterations=%d minCpuNs=%d"
                + " entities=%d queriesPerEntity=%d reverseFirst=%s"
                + " baseline=HashBasedTable candidate=DirectLookupTable control=HashBasedTable",
            System.getProperty("java.version"), System.getProperty("java.vm.name"),
            System.getProperty("os.name"), System.getProperty("os.arch"), options.warmup,
            options.samples, options.iterations, options.maxIterations, options.minCpuNs,
            ENTITIES, options.queriesPerEntity, options.reverseFirst);
        System.out.println("DLT_SCOPE workload=configuration-get cpuMsPer2000=one-input-replay"
            + " minecraftEntityTicks=false constructionMeasured=false"
            + " equalWeightCompositeIsProductionGain=false aggregation=none"
            + " passMeaning=checksum-and-minimum-measured-cpu-only");

        boolean valid = true;
        for (Scenario scenario : options.scenarios) {
            valid &= runCase(Fixture.create(scenario, options.queriesPerEntity),
                options, bean, threadId);
        }
        print("DLT_STATUS status=%s checksumSink=%d", valid ? "PASS" : "INVALID", blackhole);
        if (!valid) {
            throw new IllegalStateException("Measured CPU window below minimum; no performance PASS");
        }
    }

    private static boolean runCase(Fixture fixture, Options options, ThreadMXBean bean,
                                   long threadId) {
        fixture.verify();
        print("DLT_CASE case=%s entities=%d queriesPerEntity=%d getsPer2000=%d"
                + " hits=%d misses=%d rowHitColumnMisses=%d rowMisses=%d cells=%d"
                + " inputRows=%s expectedChecksumPer2000=%d",
            fixture.scenario.id, ENTITIES, options.queriesPerEntity, fixture.getsPerReplay(),
            fixture.hits, fixture.columnMisses + fixture.rowMisses, fixture.columnMisses,
            fixture.rowMisses, fixture.tables.get(0).size(), fixture.scenario.rowDescription,
            fixture.expectedChecksum);

        int iterations = calibrate(fixture, options, bean, threadId,
            Math.max(1, options.iterations), "initial");
        for (int warmup = 0; warmup < options.warmup; warmup++) {
            for (int position = 0; position < fixture.tables.size(); position++) {
                int arm = (warmup & 1) == 0 ? position : fixture.tables.size() - 1 - position;
                Measurement result = measure(fixture, arm, iterations, bean, threadId);
                logWindow("warmup", fixture, LABELS[arm], "alternating", warmup, arm,
                    iterations, result, options.minCpuNs);
            }
        }
        // JIT may accelerate the loop during warmup. Freeze one common count only afterwards.
        iterations = calibrate(fixture, options, bean, threadId, iterations, "post-warmup");
        print("DLT_FROZEN case=%s iterations=%d getsPerWindow=%d",
            fixture.scenario.id, iterations, fixture.getsPerReplay() * iterations);
        boolean valid = compare(fixture, options, bean, threadId, iterations, 1, "hash-vs-direct");
        valid &= compare(fixture, options, bean, threadId, iterations, 2, "hash-vs-hash-control");
        return valid;
    }

    private static int calibrate(Fixture fixture, Options options, ThreadMXBean bean,
                                 long threadId, int initialIterations, String stage) {
        int iterations = initialIterations;
        long target = Math.multiplyExact(options.minCpuNs, 2L);
        // Bounded attempts, with headroom; actual measurement windows remain authoritative.
        for (int attempt = 0; attempt < 16; attempt++) {
            long fastestCpuNs = Long.MAX_VALUE;
            for (int order = 0; order < 2; order++) {
                for (int position = 0; position < fixture.tables.size(); position++) {
                    int arm = order == 0 ? position : fixture.tables.size() - 1 - position;
                    Measurement result = measure(fixture, arm, iterations, bean, threadId);
                    fastestCpuNs = Math.min(fastestCpuNs, result.cpuNs);
                    logWindow("calibrate-" + stage, fixture, LABELS[arm],
                        order == 0 ? "forward" : "reverse", attempt, position,
                        iterations, result, options.minCpuNs);
                }
            }
            if (fastestCpuNs >= target) {
                return iterations;
            }
            if (iterations == options.maxIterations) {
                break;
            }
            double growth = Math.min(8.0, Math.max(1.25, target / (double) fastestCpuNs * 1.1));
            iterations = (int) Math.min(options.maxIterations,
                Math.max(iterations + 1L, (long) Math.ceil(iterations * growth)));
        }
        print("DLT_STATUS status=INVALID case=%s reason=calibration-limit iterations=%d",
            fixture.scenario.id, iterations);
        throw new IllegalStateException("Cannot calibrate every arm to target CPU window");
    }

    private static boolean compare(Fixture fixture, Options options, ThreadMXBean bean,
                                   long threadId, int iterations, int right, String comparison) {
        boolean valid = true;
        for (int pass = 0; pass < 2; pass++) {
            boolean reverse = (pass == 1) ^ options.reverseFirst;
            String order = reverse ? "reverse" : "forward";
            double[][] cpuPerGet = new double[2][options.samples];
            double[][] bytesPerGet = new double[2][options.samples];
            long[] minimumCpuNs = {Long.MAX_VALUE, Long.MAX_VALUE};
            boolean orderValid = true;
            for (int sample = 0; sample < options.samples; sample++) {
                for (int position = 0; position < 2; position++) {
                    int side = reverse ? 1 - position : position;
                    int arm = side == 0 ? 0 : right;
                    Measurement result = measure(fixture, arm, iterations, bean, threadId);
                    double gets = fixture.getsPerReplay() * (double) iterations;
                    cpuPerGet[side][sample] = result.cpuNs / gets;
                    bytesPerGet[side][sample] = result.bytes / gets;
                    minimumCpuNs[side] = Math.min(minimumCpuNs[side], result.cpuNs);
                    orderValid &= result.cpuNs >= options.minCpuNs;
                    logWindow(comparison, fixture, LABELS[arm], order, sample, position,
                        iterations, result, options.minCpuNs);
                }
            }
            double leftCpu = median(cpuPerGet[0]);
            double rightCpu = median(cpuPerGet[1]);
            for (int side = 0; side < 2; side++) {
                double cpu = side == 0 ? leftCpu : rightCpu;
                double bytes = median(bytesPerGet[side]);
                print("DLT_SUMMARY case=%s comparison=%s order=%s arm=%s"
                        + " iterations=%d samples=%d cpuNsPerGet=%.6f cpuMsPer2000=%.6f"
                        + " bytesPerGet=%.6f bytesPer2000=%.3f minActualCpuNs=%d valid=%s",
                    fixture.scenario.id, comparison, order, LABELS[side == 0 ? 0 : right],
                    iterations, options.samples, cpu, cpu * fixture.getsPerReplay() / 1_000_000.0,
                    bytes, bytes * fixture.getsPerReplay(), minimumCpuNs[side], orderValid);
            }
            print("DLT_DELTA case=%s comparison=%s order=%s"
                    + " cpuSavedMsPer2000=%.6f rightOverLeft=%.6f valid=%s",
                fixture.scenario.id, comparison, order,
                (leftCpu - rightCpu) * fixture.getsPerReplay() / 1_000_000.0,
                rightCpu / leftCpu, orderValid);
            valid &= orderValid;
        }
        return valid;
    }

    private static Measurement measure(Fixture fixture, int arm, int iterations,
                                       ThreadMXBean bean, long threadId) {
        Table<RowKey, String, Integer> table = fixture.tables.get(arm);
        long expected = Math.multiplyExact(fixture.expectedChecksum, iterations);
        long allocationBefore = bean.getThreadAllocatedBytes(threadId);
        long cpuBefore = bean.getCurrentThreadCpuTime();
        long wallBefore = System.nanoTime();
        long checksum = replay(table, fixture.entities, iterations);
        long wallNs = System.nanoTime() - wallBefore;
        long cpuAfter = bean.getCurrentThreadCpuTime();
        long allocationAfter = bean.getThreadAllocatedBytes(threadId);
        blackhole = checksum;
        if (cpuBefore < 0 || cpuAfter < cpuBefore || allocationBefore < 0
            || allocationAfter < allocationBefore) {
            throw new IllegalStateException("Invalid ThreadMXBean counters: cpuBefore=" + cpuBefore
                + " cpuAfter=" + cpuAfter + " bytesBefore=" + allocationBefore
                + " bytesAfter=" + allocationAfter);
        }
        if (checksum != expected) {
            throw new AssertionError("Checksum mismatch: case=" + fixture.scenario.id
                + " arm=" + LABELS[arm] + " expected=" + expected + " actual=" + checksum);
        }
        return new Measurement(cpuAfter - cpuBefore, wallNs,
            allocationAfter - allocationBefore, checksum);
    }

    private static long replay(Table<RowKey, String, Integer> table, EntityInput[] entities,
                               int iterations) {
        long checksum = 0;
        for (int iteration = 0; iteration < iterations; iteration++) {
            for (EntityInput entity : entities) {
                for (Query query : entity.queries) {
                    Integer value = table.get(entity.type, query.column);
                    // Consume the complete get result, including negative configuration values.
                    checksum += value == null ? MISS_VALUE : value.intValue();
                }
            }
        }
        return checksum;
    }

    private static void logWindow(String phase, Fixture fixture, String arm, String order,
                                  int sample, int position, int iterations, Measurement result,
                                  long minimumCpuNs) {
        print("DLT_WINDOW case=%s phase=%s order=%s sample=%d position=%d arm=%s"
                + " iterations=%d gets=%d cpuNs=%d wallNs=%d allocatedBytes=%d"
                + " checksum=%d minCpuNs=%d windowValid=%s cpuMsPer2000=%.6f",
            fixture.scenario.id, phase, order, sample, position, arm, iterations,
            fixture.getsPerReplay() * iterations, result.cpuNs, result.wallNs, result.bytes,
            result.checksum, minimumCpuNs, result.cpuNs >= minimumCpuNs,
            result.cpuNs / (double) iterations / 1_000_000.0);
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU time and allocated-byte counters required");
        }
        if (!bean.isThreadCpuTimeEnabled()) bean.setThreadCpuTimeEnabled(true);
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        if (!bean.isThreadCpuTimeEnabled() || !bean.isThreadAllocatedMemoryEnabled()) {
            throw new IllegalStateException("Thread measurement counters could not be enabled");
        }
        return bean;
    }

    private static double median(double[] values) {
        Arrays.sort(values);
        return (values[(values.length - 1) / 2] + values[values.length / 2]) / 2.0;
    }

    private static void print(String format, Object... args) {
        System.out.printf(Locale.ROOT, format + "%n", args);
    }

    private enum Scenario {
        SENSOR("default-sensor", "shared-VILLAGER"),
        BEHAVIOR("default-behavior", "shared-VILLAGER"),
        COLUMN_MISS("default-column-miss", "shared-VILLAGER"),
        ROW_MISS("default-row-miss", "shared-absent-type"),
        DENSE("dense-hit", "64-shared-types"),
        MIXED("mixed-shape", "64-shared-types-and-absent-type");

        private final String id;
        private final String rowDescription;

        Scenario(String id, String rowDescription) {
            this.id = id;
            this.rowDescription = rowDescription;
        }

        private static Scenario parse(String name) {
            for (Scenario scenario : values()) {
                if (scenario.id.equals(name)) return scenario;
            }
            throw new IllegalArgumentException("Unknown case: " + name);
        }
    }

    private record RowKey(int type) {}
    private record Query(String column, Integer expected) {}
    private record EntityInput(RowKey type, Query[] queries) {}
    private record Measurement(long cpuNs, long wallNs, long bytes, long checksum) {}

    private static final class Fixture {
        private final Scenario scenario;
        private final EntityInput[] entities = new EntityInput[ENTITIES];
        private final List<Table<RowKey, String, Integer>> tables = List.of(
            HashBasedTable.<RowKey, String, Integer>create(),
            DirectLookupTable.<RowKey, String, Integer>create(),
            HashBasedTable.<RowKey, String, Integer>create());
        private long expectedChecksum;
        private int hits;
        private int columnMisses;
        private int rowMisses;

        private Fixture(Scenario scenario) {
            this.scenario = scenario;
        }

        private static Fixture create(Scenario scenario, int queriesPerEntity) {
            Fixture fixture = new Fixture(scenario);
            RowKey[] types = new RowKey[64];
            String[] columns = new String[32];
            String[] missing = new String[queriesPerEntity];
            for (int row = 0; row < types.length; row++) types[row] = new RowKey(row);
            for (int column = 0; column < columns.length; column++) {
                columns[column] = "configured_" + column;
            }
            for (int query = 0; query < missing.length; query++) {
                missing[query] = "unconfigured_" + query;
            }
            boolean shaped = scenario == Scenario.DENSE || scenario == Scenario.MIXED;
            String defaultColumn = scenario == Scenario.BEHAVIOR
                ? "validatenearbypoi" : "secondarypoisensor";
            int defaultValue = scenario == Scenario.BEHAVIOR ? -1 : 40;
            if (shaped) {
                for (int row = 0; row < types.length; row++) {
                    int width = scenario == Scenario.DENSE ? 32 : mixedWidth(row);
                    for (int column = 0; column < width; column++) {
                        fixture.put(types[row], columns[column], cellValue(row, column));
                    }
                }
            } else {
                // Equivalent to the single (VILLAGER, column, value) production defaults.
                fixture.put(VILLAGER, defaultColumn, defaultValue);
            }
            for (int entity = 0; entity < ENTITIES; entity++) {
                int row = entity % types.length;
                RowKey type = shaped ? types[row]
                    : scenario == Scenario.ROW_MISS ? OTHER_TYPE : VILLAGER;
                // Mixed inputs: one quarter use an absent type, with remaining types alternating
                // narrow/wide row shapes. Existing rows mix hits and missing columns.
                if (scenario == Scenario.MIXED && (entity & 3) == 3) type = OTHER_TYPE;
                Query[] queries = new Query[queriesPerEntity];
                for (int query = 0; query < queries.length; query++) {
                    String column;
                    Integer expected = null;
                    boolean absentRow = type == OTHER_TYPE;
                    if (!shaped) {
                        boolean hit = !absentRow && query == 0
                            && (scenario == Scenario.SENSOR || scenario == Scenario.BEHAVIOR);
                        column = hit ? defaultColumn : missing[query];
                        if (hit) expected = defaultValue;
                    } else {
                        int width = scenario == Scenario.DENSE ? 32 : mixedWidth(row);
                        int columnIndex = (entity * 7 + query * 11) % width;
                        boolean hitColumn = scenario == Scenario.DENSE || (query & 3) < 2;
                        column = hitColumn ? columns[columnIndex] : missing[query];
                        if (!absentRow && hitColumn) expected = cellValue(row, columnIndex);
                    }
                    queries[query] = new Query(column, expected);
                    fixture.expectedChecksum += expected == null ? MISS_VALUE : expected.intValue();
                    if (expected != null) fixture.hits++;
                    else if (absentRow) fixture.rowMisses++;
                    else fixture.columnMisses++;
                }
                fixture.entities[entity] = new EntityInput(type, queries);
            }
            return fixture;
        }

        private static int mixedWidth(int row) {
            return 1 << (row % 6);
        }

        private static int cellValue(int row, int column) {
            return 1000 + row * 32 + column;
        }

        private void put(RowKey row, String column, int value) {
            for (Table<RowKey, String, Integer> table : this.tables) {
                table.put(row, column, value);
            }
        }

        private long getsPerReplay() {
            return (long) ENTITIES * this.entities[0].queries.length;
        }

        private void verify() {
            for (int arm = 0; arm < this.tables.size(); arm++) {
                Table<RowKey, String, Integer> table = this.tables.get(arm);
                for (EntityInput entity : this.entities) {
                    for (Query query : entity.queries) {
                        Integer actual = table.get(entity.type, query.column);
                        if (query.expected == null ? actual != null
                            : actual == null || actual.intValue() != query.expected.intValue()) {
                            throw new AssertionError("Fixture parity failed: case=" + this.scenario.id
                                + " arm=" + LABELS[arm] + " type=" + entity.type
                                + " column=" + query.column + " expected=" + query.expected
                                + " actual=" + actual);
                        }
                    }
                }
            }
            if (this.hits + this.columnMisses + this.rowMisses != this.getsPerReplay()) {
                throw new AssertionError("Invalid hit/miss accounting");
            }
        }
    }

    private record Options(List<Scenario> scenarios, int warmup, int samples, int iterations,
                           int maxIterations, long minCpuNs, int queriesPerEntity,
                           boolean reverseFirst) {
        private static Options parse(String[] args) {
            List<Scenario> scenarios = List.of(Scenario.values());
            int warmup = 5;
            int samples = 9;
            int iterations = 0;
            int maxIterations = 10_000_000;
            long minCpuMs = 100;
            int queriesPerEntity = 16;
            boolean reverseFirst = false;
            for (String arg : args) {
                int separator = arg.indexOf('=');
                if (separator < 0) throw new IllegalArgumentException("Expected --option=value: " + arg);
                String key = arg.substring(0, separator);
                String value = arg.substring(separator + 1);
                switch (key) {
                    case "--case" -> scenarios = value.equals("all") ? List.of(Scenario.values())
                        : Arrays.stream(value.split(",", -1)).map(Scenario::parse).distinct().toList();
                    case "--warmup" -> warmup = Integer.parseInt(value);
                    case "--samples" -> samples = Integer.parseInt(value);
                    case "--iterations" -> iterations = Integer.parseInt(value);
                    case "--max-iterations" -> maxIterations = Integer.parseInt(value);
                    case "--min-cpu-ms" -> minCpuMs = Long.parseLong(value);
                    case "--queries-per-entity" -> queriesPerEntity = Integer.parseInt(value);
                    case "--reverse-first" -> {
                        if (!value.equals("true") && !value.equals("false")) {
                            throw new IllegalArgumentException("--reverse-first requires true or false");
                        }
                        reverseFirst = Boolean.parseBoolean(value);
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + key);
                }
            }
            if (warmup < 0 || warmup > 1000 || samples < 1 || samples > 1001
                || iterations < 0 || iterations > maxIterations || maxIterations < 1
                || maxIterations > 10_000_000 || minCpuMs < 100 || minCpuMs > 10_000
                || queriesPerEntity < 2 || queriesPerEntity > 128 || scenarios.isEmpty()) {
                throw new IllegalArgumentException("Require warmup=0..1000, samples=1..1001,"
                    + " 0<=iterations<=max-iterations<=10000000, max-iterations>=1,"
                    + " min-cpu-ms=100..10000, queries-per-entity=2..128 and nonempty cases");
            }
            return new Options(scenarios, warmup, samples, iterations, maxIterations,
                Math.multiplyExact(minCpuMs, 1_000_000L), queriesPerEntity, reverseFirst);
        }
    }
}
