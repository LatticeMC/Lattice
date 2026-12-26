package net.minecraft.world.entity.ai.behavior.declarative;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.kinds.Const;
import com.mojang.datafixers.util.Unit;
import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.level.Level;

/**
 * Standalone Java 25 comparison for the absent-memory lookup only.
 *
 * <p>The real path calls {@link Brain#getMemoryInternal(MemoryModuleType)}. The
 * direct path reads the exact Brain memories map, obtained once before timing
 * through read-only reflection. Both paths consume only a boolean. A missing
 * registration fails; a registered empty slot or a getter returning null passes.
 * Even JOB_SITE uses the live map, not the separate present-memory cache.
 *
 * <p>Cases cover an ordinary registered key, JOB_SITE, empty success, non-empty
 * failure, an unregistered key, and a mixed sequence. CPU time, wall time, and
 * current-thread allocation are reported with checksums and fixed iteration
 * counts. Run four fresh processes (real, direct, direct, real) using identical
 * fixture classes, frozen server jar, JVM flags, case and N. With all cases use
 * --reverse=false,false,true,true respectively to balance case order. The
 * prefetched map makes this a lookup-only simulated upper bound, not a patch
 * comparison. It excludes accessor construction, Brain ticking,
 * behavior scheduling, expiry scans, sensors, callbacks, and world work, so its
 * result must not be reported as a whole-server gain.
 *
 * <p>Options use --key=value: --label=before,
 * --expected-server-jar=/absolute/path/to/server.jar,
 * --path=real|direct, --mode=calibrate|measure, --case=all or a prefix
 * (ordinary- or job-site-) plus empty, present, unregistered or mixed.
 * Mixed repeats empty, present, unregistered, present across independent Brains.
 * Calibration doubles --iterations (default 1) until CPU reaches 200 ms. Use at
 * least the largest suggestion across matched processes. Measurement requires
 * a parent-selected fixed --iterations=N (prefer one case per process),
 * then runs five warmups, one qualification window, five post-warmups,
 * and nine samples (CPU minimum 100 ms, wall maximum 5 s). No retries.
 */
public final class AbsentLookupBenchmark {
    private static final int ENTITIES = 2_000;
    private static final int WARMUPS = 5;
    private static final int SAMPLES = 9;
    private static final long QUALIFICATION_CPU_NS = 200_000_000L;
    private static final long SAMPLE_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final long HASH_PRIME = 0x100000001b3L;
    private static final long SUCCESS_TOKEN = 0x51f15e5dL;
    private static final long FAILURE_TOKEN = 0x9e3779b9L;
    private static volatile long blackhole;

    private AbsentLookupBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        for (Class<?> type : List.of(Brain.class, MemoryModuleType.class, ExpirableValue.class,
                MemoryCondition.class, MemoryCondition.Absent.class, MemoryAccessor.class)) {
            requireOrigin(type, options.expectedServerJar());
        }
        ThreadMXBean thread = threadBean();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Field memoriesField = Brain.class.getDeclaredField("memories");
        if (!memoriesField.trySetAccessible()) {
            throw new IllegalStateException("Brain.memories is not reflectively readable");
        }
        MemoryModuleType<Integer> ordinary = MemoryModuleType.PLAY_DEAD_TICKS;
        MemoryModuleType<GlobalPos> jobSite = MemoryModuleType.JOB_SITE;
        selfCheck(memoriesField, ordinary, 42);
        selfCheck(memoriesField, jobSite, GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO));
        print("ABSENT_LOOKUP_SELF_CHECK status=passed keys=PLAY_DEAD_TICKS,JOB_SITE "
            + "cases=empty,present,unregistered,dynamic-null,escaped-map,custom-brain");

        List<Scenario> scenarios = new ArrayList<>(List.of(Scenario.values()));
        if (!options.selectedCase().equals("all")) {
            scenarios.removeIf(scenario -> !scenario.label.equals(options.selectedCase()));
        }
        if (scenarios.isEmpty()) {
            throw new IllegalArgumentException("No cases matched --case=" + options.selectedCase());
        }
        if (options.reverse()) {
            Collections.reverse(scenarios);
        }

        print("ABSENT_LOOKUP_CONFIG label=%s jar=%s java=%s vm=%s mode=%s case=%s iterations=%d "
                + "entities=%d warmups=%d samples=%d reverse=%s path=%s directSource=readonly-reflection "
                + "booleanConsumer=true simulationUpperBound=true wholeServerEvidence=false",
            options.label(), options.expectedServerJar(), System.getProperty("java.version"),
            System.getProperty("java.vm.name"), options.mode(), options.selectedCase(), options.iterations(),
            ENTITIES, WARMUPS, SAMPLES, options.reverse(), options.path());

        for (Scenario scenario : scenarios) {
            Population population = new Population(scenario, ordinary, jobSite, memoriesField);
            if (options.mode().equals("calibrate")) {
                calibrate(options, population, thread);
            } else {
                measure(options, population, thread);
            }
        }
        print("ABSENT_LOOKUP_DONE label=%s path=%s mode=%s cases=%d sink=%016x",
            options.label(), options.path(), options.mode(), scenarios.size(), blackhole);
    }

    private static ThreadMXBean threadBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
                || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Current-thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        if (bean.getCurrentThreadCpuTime() < 0 || bean.getCurrentThreadAllocatedBytes() < 0) {
            throw new IllegalStateException("CPU or allocation counters are unavailable");
        }
        return bean;
    }

    @SuppressWarnings("deprecation")
    private static <T> void selfCheck(Field field, MemoryModuleType<T> type, T value) throws IllegalAccessException {
        Brain<LivingEntity> brain = new Brain<>(List.of(type), List.of(), ImmutableList.of(), () -> null);
        Lookup lookup = new Lookup(brain, readMemories(field, brain), type);
        verifyPair("empty", lookup, true);
        brain.setMemory(type, value);
        verifyPair("present", lookup, false);
        brain.eraseMemory(type);
        verifyPair("erased", lookup, true);

        // Only this disposable Brain exposes its map via the public debug API.
        var escaped = brain.getMemories();
        class DynamicValue extends ExpirableValue<T> {
            int reads;
            boolean returnNull = true;

            DynamicValue(T initial) {
                super(initial, Long.MAX_VALUE);
            }

            @Override
            public T getValue() {
                this.reads++;
                return this.returnNull ? null : super.getValue();
            }
        }
        DynamicValue dynamic = new DynamicValue(value);
        escaped.put(type, Optional.of(dynamic));
        verifyPair("dynamic null", lookup, true);
        if (dynamic.reads != 3) {
            throw new IllegalStateException("Expected one getter call per path and accessor: " + dynamic.reads);
        }
        dynamic.returnNull = false;
        verifyPair("dynamic present", lookup, false);
        if (dynamic.reads != 6) {
            throw new IllegalStateException("Unexpected repeated getter count: " + dynamic.reads);
        }
        escaped.remove(type);
        verifyPair("unregistered", lookup, false);

        Brain<LivingEntity> custom = new Brain<>(List.of(), List.of(), ImmutableList.of(), () -> null) {
            @Override
            public <U> Optional<U> getMemoryInternal(MemoryModuleType<U> key) {
                return (MemoryModuleType<?>) key == type ? Optional.empty() : super.getMemoryInternal(key);
            }
        };
        verifyPair("custom Brain", new Lookup(custom, readMemories(field, custom), type), true);
    }

    private static void verifyPair(String label, Lookup lookup, boolean expected) {
        boolean real = realAbsent(lookup);
        boolean direct = directAbsent(lookup);
        var accessor = new MemoryCondition.Absent<>(lookup.type()).lattice$createAccessor(lookup.brain());
        if (real != expected || direct != expected || (accessor != null) != expected
                || accessor != null && Const.unbox(accessor.value()) != Unit.INSTANCE) {
            throw new IllegalStateException("Absent mismatch: " + label + " key=" + lookup.type()
                + " real=" + real + " direct=" + direct + " accessor=" + (accessor != null) + " expected=" + expected);
        }
    }

    private static void calibrate(Options options, Population population, ThreadMXBean thread) {
        int iterations = options.iterations();
        boolean direct = options.path().equals("direct");
        warmup(population, iterations, thread, direct);
        for (int round = 1; ; round++) {
            Window candidate = window(population, direct, iterations, thread);
            report("CALIBRATION", options, population, iterations, round, candidate);
            if (candidate.cpuNs() >= QUALIFICATION_CPU_NS) {
                print("ABSENT_LOOKUP_SUGGEST label=%s case=%s path=%s iterations=%d parentMustFixCommonIterations=true",
                    options.label(), population.scenario.label, options.path(), iterations);
                return;
            }
            if (iterations > Integer.MAX_VALUE / 2) {
                throw new IllegalStateException("Calibration iterations overflow");
            }
            iterations *= 2;
        }
    }

    private static void measure(Options options, Population population, ThreadMXBean thread) {
        String path = options.path();
        boolean direct = path.equals("direct");
        warmup(population, options.iterations(), thread, direct);
        Window qualification = window(population, direct, options.iterations(), thread);
        report("QUALIFICATION", options, population, options.iterations(), 0, qualification);
        requireCpu(qualification, QUALIFICATION_CPU_NS, "qualification " + path);
        warmup(population, options.iterations(), thread, direct);

        long[] cpu = new long[SAMPLES];
        long[] wall = new long[SAMPLES];
        long[] allocated = new long[SAMPLES];
        for (int sample = 0; sample < SAMPLES; sample++) {
            Window window = window(population, direct, options.iterations(), thread);
            report("SAMPLE", options, population, options.iterations(), sample + 1, window);
            requireCpu(window, SAMPLE_CPU_NS, "sample " + path + "/" + (sample + 1));
            cpu[sample] = window.cpuNs();
            wall[sample] = window.wallNs();
            allocated[sample] = window.allocatedBytes();
        }
        long operations = (long) options.iterations() * population.lookupCount();
        print("ABSENT_LOOKUP_MEDIAN label=%s case=%s path=%s iterations=%d operations=%d "
                + "cpuNsPerLookup=%.3f wallNsPerLookup=%.3f bytesPerLookup=%.4f",
            options.label(), population.scenario.label, path, options.iterations(), operations,
            median(cpu) / (double) operations, median(wall) / (double) operations,
            median(allocated) / (double) operations);
    }

    private static void warmup(Population population, int iterations, ThreadMXBean thread, boolean direct) {
        for (int round = 0; round < WARMUPS; round++) {
            window(population, direct, iterations, thread);
        }
    }

    private static Window window(Population population, boolean direct, int iterations, ThreadMXBean thread) {
        population.reset();
        long allocatedStart = thread.getCurrentThreadAllocatedBytes();
        long wallStart = System.nanoTime();
        long cpuStart = thread.getCurrentThreadCpuTime();
        population.run(direct, iterations);
        long cpuNs = thread.getCurrentThreadCpuTime() - cpuStart;
        long wallNs = System.nanoTime() - wallStart;
        long allocatedBytes = thread.getCurrentThreadAllocatedBytes() - allocatedStart;
        population.verify(iterations);
        if (cpuNs < 0 || wallNs <= 0 || wallNs > MAX_WALL_NS || allocatedBytes < 0) {
            throw new IllegalStateException("Rejected window: cpuNs=" + cpuNs + ", wallNs=" + wallNs
                + ", allocatedBytes=" + allocatedBytes + ", iterations=" + iterations);
        }
        blackhole = population.checksum ^ population.successes;
        return new Window(cpuNs, wallNs, allocatedBytes, population.successes, population.checksum);
    }

    private static void report(String kind, Options options, Population population, int iterations, int round, Window window) {
        print("ABSENT_LOOKUP_%s label=%s case=%s path=%s round=%d iterations=%d operations=%d "
                + "cpuNs=%d wallNs=%d allocatedBytes=%d successes=%d checksum=%016x",
            kind, options.label(), population.scenario.label, options.path(), round, iterations,
            (long) iterations * population.lookupCount(), window.cpuNs(), window.wallNs(), window.allocatedBytes(),
            window.successes(), window.checksum());
    }

    private static void requireCpu(Window window, long minimum, String stage) {
        if (window.cpuNs() < minimum) {
            throw new IllegalStateException("Rejected " + stage + ": cpuNs=" + window.cpuNs()
                + ", required=" + minimum + "; increase common iterations for both paths, no retry");
        }
    }

    private static boolean realAbsent(Lookup lookup) {
        Optional<?> memory = lookup.brain().getMemoryInternal(lookup.type());
        return memory != null && memory.isEmpty();
    }

    private static boolean directAbsent(Lookup lookup) {
        if (lookup.brain().getClass() != Brain.class) {
            return realAbsent(lookup);
        }
        Optional<? extends ExpirableValue<?>> memory = lookup.memories().get(lookup.type());
        return memory != null && (memory.isEmpty() || memory.get().getValue() == null);
    }

    @SuppressWarnings("unchecked")
    private static Reference2ReferenceOpenHashMap<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>> readMemories(
        Field memoriesField, Brain<?> brain
    ) throws IllegalAccessException {
        return (Reference2ReferenceOpenHashMap<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>>) memoriesField.get(brain);
    }

    private static double median(long[] values) {
        Arrays.sort(values);
        return values[(values.length - 1) / 2] / 2.0 + values[values.length / 2] / 2.0;
    }

    private static void requireOrigin(Class<?> type, Path expected) throws Exception {
        Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(expected)) {
            throw new IllegalStateException(type.getName() + " loaded from " + actual + ", expected " + expected);
        }
    }

    private static void print(String format, Object... values) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, values));
    }

    private enum State {
        EMPTY, PRESENT, UNREGISTERED, MIXED
    }

    private enum Scenario {
        ORDINARY_EMPTY(false, State.EMPTY),
        ORDINARY_PRESENT(false, State.PRESENT),
        ORDINARY_UNREGISTERED(false, State.UNREGISTERED),
        ORDINARY_MIXED(false, State.MIXED),
        JOB_SITE_EMPTY(true, State.EMPTY),
        JOB_SITE_PRESENT(true, State.PRESENT),
        JOB_SITE_UNREGISTERED(true, State.UNREGISTERED),
        JOB_SITE_MIXED(true, State.MIXED);

        private final String label;
        private final boolean jobSite;
        private final State state;

        Scenario(boolean jobSite, State state) {
            this.label = this.name().toLowerCase(Locale.ROOT).replace('_', '-');
            this.jobSite = jobSite;
            this.state = state;
        }

        State stateAt(int index) {
            if (this.state != State.MIXED) {
                return this.state;
            }
            return switch (index & 3) {
                case 0 -> State.EMPTY;
                case 2 -> State.UNREGISTERED;
                default -> State.PRESENT;
            };
        }
    }

    private record Lookup(
        Brain<?> brain,
        Reference2ReferenceOpenHashMap<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>> memories,
        MemoryModuleType<?> type
    ) {
    }

    private static final class Population {
        private final Scenario scenario;
        private final Lookup[] lookups;
        private final long expectedSuccessesPerPass;
        private final long expectedChecksumPerPass;
        private long successes;
        private long checksum;

        Population(Scenario scenario, MemoryModuleType<Integer> ordinary, MemoryModuleType<GlobalPos> jobSite,
                   Field memoriesField) throws IllegalAccessException {
            this.scenario = scenario;
            this.lookups = new Lookup[ENTITIES];
            MemoryModuleType<?> type = scenario.jobSite ? jobSite : ordinary;
            List<MemoryModuleType<?>> registered = List.of(type);
            List<MemoryModuleType<?>> other = List.of(MemoryModuleType.HOME);
            long expectedSuccesses = 0;
            long expectedChecksum = 0;
            for (int entity = 0; entity < ENTITIES; entity++) {
                State state = scenario.stateAt(entity);
                Brain<LivingEntity> brain = new Brain<>(state == State.UNREGISTERED ? other : registered,
                    List.of(), ImmutableList.of(), () -> null);
                if (state == State.PRESENT) {
                    if (scenario.jobSite) {
                        brain.setMemory(jobSite, GlobalPos.of(Level.OVERWORLD, new BlockPos(entity, 64, -entity)));
                    } else {
                        brain.setMemory(ordinary, 1_000 + entity);
                    }
                }
                Lookup lookup = new Lookup(brain, readMemories(memoriesField, brain), type);
                if (!brain.latticeMemoryConditionCacheable() || lookup.memories().containsKey(type) != (state != State.UNREGISTERED)) {
                    throw new IllegalStateException("Unexpected map state: " + scenario.label + " index=" + entity);
                }
                this.lookups[entity] = lookup;
                boolean expected = state == State.EMPTY;
                verifyPair(scenario.label, lookup, expected);
                expectedSuccesses += expected ? 1 : 0;
                expectedChecksum = expectedChecksum * HASH_PRIME + (expected ? SUCCESS_TOKEN : FAILURE_TOKEN);
            }
            this.expectedSuccessesPerPass = expectedSuccesses;
            this.expectedChecksumPerPass = expectedChecksum;
        }

        int lookupCount() {
            return this.lookups.length;
        }

        void reset() {
            this.successes = 0;
            this.checksum = 0;
        }

        void run(boolean direct, int iterations) {
            for (int iteration = 0; iteration < iterations; iteration++) {
                long hash = 0;
                int passed = 0;
                for (Lookup lookup : this.lookups) {
                    boolean absent = direct ? directAbsent(lookup) : realAbsent(lookup);
                    passed += absent ? 1 : 0;
                    hash = hash * HASH_PRIME + (absent ? SUCCESS_TOKEN : FAILURE_TOKEN);
                }
                this.successes += passed;
                this.checksum += hash;
            }
        }

        void verify(int iterations) {
            long expectedSuccesses = this.expectedSuccessesPerPass * iterations;
            long expectedChecksum = this.expectedChecksumPerPass * iterations;
            if (this.successes != expectedSuccesses || this.checksum != expectedChecksum) {
                throw new IllegalStateException("Window mismatch for " + this.scenario.label
                    + ": successes=" + this.successes + ", expectedSuccesses=" + expectedSuccesses
                    + ", checksum=" + Long.toHexString(this.checksum)
                    + ", expectedChecksum=" + Long.toHexString(expectedChecksum));
            }
        }
    }

    private record Window(long cpuNs, long wallNs, long allocatedBytes, long successes, long checksum) {
    }

    private record Options(String label, Path expectedServerJar, String mode, String selectedCase, String path,
                           int iterations, boolean reverse) {
        static Options parse(String[] args) throws Exception {
            String label = "unlabeled";
            Path expectedServerJar = null;
            String mode = "measure";
            String selectedCase = "all";
            String path = "";
            int iterations = 1;
            boolean reverse = false;
            boolean fixedIterations = false;
            for (String argument : args) {
                int separator = argument.indexOf('=');
                if (!argument.startsWith("--") || separator < 3 || separator == argument.length() - 1) {
                    throw new IllegalArgumentException("Expected --key=value: " + argument);
                }
                String key = argument.substring(2, separator);
                String value = argument.substring(separator + 1);
                switch (key) {
                    case "label" -> {
                        if (value.chars().anyMatch(Character::isWhitespace)) {
                            throw new IllegalArgumentException("--label cannot contain whitespace");
                        }
                        label = value;
                    }
                    case "expected-server-jar" -> expectedServerJar = Path.of(value).toRealPath();
                    case "mode" -> mode = value;
                    case "case" -> selectedCase = value;
                    case "path" -> path = value;
                    case "iterations" -> {
                        iterations = positive(key, value);
                        fixedIterations = true;
                    }
                    case "reverse" -> {
                        if (!Set.of("true", "false").contains(value)) {
                            throw new IllegalArgumentException("--reverse requires true or false");
                        }
                        reverse = Boolean.parseBoolean(value);
                    }
                    default -> throw new IllegalArgumentException("Unknown option: --" + key);
                }
            }
            if (Runtime.version().feature() != 25 || expectedServerJar == null
                    || !Set.of("calibrate", "measure").contains(mode) || !Set.of("real", "direct").contains(path)
                    || iterations <= 0 || mode.equals("measure") && !fixedIterations) {
                throw new IllegalArgumentException("Java25, expected-server-jar, --path=real|direct, valid mode, and "
                    + "positive fixed iterations for measure are required");
            }
            return new Options(label, expectedServerJar, mode, selectedCase, path, iterations, reverse);
        }

        private static int positive(String key, String value) {
            int parsed = Integer.parseInt(value);
            if (parsed <= 0) {
                throw new IllegalArgumentException("--" + key + " must be positive");
            }
            return parsed;
        }
    }
}
