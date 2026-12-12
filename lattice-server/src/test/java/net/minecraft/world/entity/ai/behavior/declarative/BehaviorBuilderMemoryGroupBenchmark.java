package net.minecraft.world.entity.ai.behavior.declarative;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.kinds.App;
import com.mojang.datafixers.kinds.Const;
import com.mojang.datafixers.kinds.IdF;
import com.mojang.datafixers.kinds.OptionalBox;
import com.mojang.datafixers.util.Unit;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import sun.misc.Unsafe;

/**
 * Runs the production BehaviorBuilder memory groups against one frozen runtime.
 *
 * <p>Compile this fixture once, then put the same fixture classes and the selected
 * server jar plus its dependencies on each before/after classpath. Do not put
 * locally compiled Minecraft classes on that classpath. Required argument:
 * {@code --expected-server-jar=/absolute/path/to/server.jar}.
 *
 * <p>Options (all use {@code --key=value}): {@code --label=before},
 * {@code --warmup=5}, {@code --samples=7}, {@code --iterations=100},
 * {@code --entities=2000}, {@code --pattern=all|RAP...},
 * {@code --failure=all|success|1|2|3|4},
 * {@code --mode=pure|wrapped-control|both}. R/A/P mean registered/absent/present.
 * The default matrix contains all 117 patterns of arity 2/3/4 and 540 cases:
 * all-success and each individual failure position. An explicit pattern selects
 * its arity. Failure positions are one-based; subsequent conditions still pass.
 *
 * <p>Each operation calls OneShot.trigger once, without scheduler status changes.
 * Every entity owns a normally constructed, exact Brain instance. Only entity
 * construction is bypassed; its sole override bridges getBrain(). The world is
 * null because these memory conditions and the checksum callback never use it.
 * Registered conditions see alternating empty/present memories across entities.
 * R fails through missing registration, A through a present value, P through an
 * empty registered memory. Memory writes, bootstrap and fixture setup are untimed.
 *
 * <p>One fixed iterations-by-entities loop supplies both current-thread CPU time
 * and allocated bytes. Each window checks its success count, callback count and
 * value checksum after both counters stop. Result arrays are allocated before
 * warmup; the measured path allocates no measurement containers. Accessors,
 * functor wrappers and callback closures created by production code remain part
 * of the result, subject to normal JIT escape analysis. Counter boundary overhead
 * is included. There is no adaptive iteration count or baseline subtraction.
 *
 * <p>The optional wrapped-control applies an identity map to each real condition,
 * retaining generic applicative dispatch. It is an attribution control with its
 * own overhead, not a replacement before runtime. These are isolated group costs,
 * including checksum work, not Brain.tick, whole-server CPU or MSPT. Compare the
 * same matrix, order, iterations, population and JVM flags in separate processes;
 * exhaustive runs share JIT profiles between cases.
 */
public final class BehaviorBuilderMemoryGroupBenchmark {
    private static final int NORMALIZED_ENTITIES = 2_000;
    private static volatile long blackhole;

    private BehaviorBuilderMemoryGroupBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        requireOrigin(Brain.class, options.expectedJar());
        requireOrigin(BehaviorBuilder.class, options.expectedJar());
        requireOrigin(MemoryCondition.class, options.expectedJar());
        requireOrigin(MemoryAccessor.class, options.expectedJar());
        requireOrigin(OneShot.class, options.expectedJar());

        java.lang.management.ThreadMXBean platformThread = ManagementFactory.getThreadMXBean();
        if (!(platformThread instanceof ThreadMXBean thread)
            || !thread.isCurrentThreadCpuTimeSupported() || !thread.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Current-thread CPU time and allocated-byte counters are required");
        }
        thread.setThreadCpuTimeEnabled(true);
        thread.setThreadAllocatedMemoryEnabled(true);
        // Initialize the counter entry points before any measured window.
        thread.getCurrentThreadCpuTime();
        thread.getCurrentThreadAllocatedBytes();

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Unsafe allocator = allocator();
        List<MemoryModuleType<Integer>> memoryTypes = List.of(
            MemoryModuleType.PLAY_DEAD_TICKS,
            MemoryModuleType.TEMPTATION_COOLDOWN_TICKS,
            MemoryModuleType.GAZE_COOLDOWN_TICKS,
            MemoryModuleType.LONG_JUMP_COOLDOWN_TICKS
        );
        print("MEMORY_GROUP_CONFIG label=%s jar=%s java=%s vm=%s warmup=%d samples=%d iterations=%d "
                + "entities=%d pattern=%s failure=%s mode=%s op=OneShot.trigger",
            options.label(), options.expectedJar(), System.getProperty("java.version"), System.getProperty("java.vm.name"),
            options.warmup(), options.samples(), options.iterations(), options.entities(),
            options.pattern(), options.failure(), options.mode());

        int cases = 0;
        for (String pattern : patterns(options.pattern())) {
            Kind[] kinds = new Kind[pattern.length()];
            for (int slot = 0; slot < kinds.length; slot++) {
                kinds[slot] = Kind.from(pattern.charAt(slot));
            }
            for (int failure = 0; failure <= kinds.length; failure++) {
                if (!options.acceptsFailure(failure)) {
                    continue;
                }
                for (Mode mode : Mode.values()) {
                    if (!options.mode().equals("both") && !options.mode().equals(mode.label)) {
                        continue;
                    }
                    Population population = new Population(allocator, memoryTypes, kinds, failure, options.entities(), mode);
                    measure(options, pattern, failure, mode, population, thread);
                    cases++;
                }
            }
        }
        if (cases == 0) {
            throw new IllegalArgumentException("No cases matched the selected pattern and failure position");
        }
        print("MEMORY_GROUP_DONE label=%s cases=%d blackhole=%016x", options.label(), cases, blackhole);
    }

    private static void measure(
        Options options, String pattern, int failure, Mode mode, Population population, ThreadMXBean thread
    ) {
        long operations = (long) options.iterations() * options.entities();
        long[] cpuSamples = new long[options.samples()];
        long[] byteSamples = new long[options.samples()];
        long[] successSamples = new long[options.samples()];
        long[] checksumSamples = new long[options.samples()];
        for (int round = 0; round < options.warmup(); round++) {
            population.reset();
            long successes = population.run(options.iterations());
            population.verify(options.iterations(), successes);
        }

        for (int sample = 0; sample < options.samples(); sample++) {
            population.reset();
            long bytesStart = thread.getCurrentThreadAllocatedBytes();
            long cpuStart = thread.getCurrentThreadCpuTime();
            long successes = population.run(options.iterations());
            long cpu = thread.getCurrentThreadCpuTime() - cpuStart;
            long bytes = thread.getCurrentThreadAllocatedBytes() - bytesStart;
            population.verify(options.iterations(), successes);
            if (cpu <= 0 || bytes < 0) {
                throw new IllegalStateException("Invalid CPU/allocation sample for " + pattern + "/" + failure
                    + "/" + mode.label + "; increase --iterations equally for before and after");
            }
            cpuSamples[sample] = cpu;
            byteSamples[sample] = bytes;
            successSamples[sample] = successes;
            checksumSamples[sample] = population.counters.checksum;
        }

        // Formatting and varargs allocation occur after all measured windows.
        for (int sample = 0; sample < options.samples(); sample++) {
            double cpuPerOp = cpuSamples[sample] / (double) operations;
            double bytesPerOp = byteSamples[sample] / (double) operations;
            print("MEMORY_GROUP_SAMPLE label=%s arity=%d pattern=%s failure=%d mode=%s sample=%d "
                    + "iterations=%d entities=%d operations=%d successes=%d checksum=%016x cpuNs=%d allocatedBytes=%d "
                    + "cpuNsPerOp=%.3f bytesPerOp=%.4f cpuMsPer2000=%.6f bytesPer2000=%.3f",
                options.label(), pattern.length(), pattern, failure, mode.label, sample + 1,
                options.iterations(), options.entities(), operations, successSamples[sample], checksumSamples[sample],
                cpuSamples[sample], byteSamples[sample], cpuPerOp, bytesPerOp,
                cpuPerOp * NORMALIZED_ENTITIES / 1_000_000.0, bytesPerOp * NORMALIZED_ENTITIES);
        }
        double cpuPerOp = median(cpuSamples) / operations;
        double bytesPerOp = median(byteSamples) / operations;
        print("MEMORY_GROUP_MEDIAN label=%s arity=%d pattern=%s failure=%d mode=%s "
                + "iterations=%d entities=%d operations=%d cpuNsPerOp=%.3f bytesPerOp=%.4f "
                + "cpuMsPer2000=%.6f bytesPer2000=%.3f",
            options.label(), pattern.length(), pattern, failure, mode.label,
            options.iterations(), options.entities(), operations, cpuPerOp, bytesPerOp,
            cpuPerOp * NORMALIZED_ENTITIES / 1_000_000.0, bytesPerOp * NORMALIZED_ENTITIES);
    }

    private static OneShot<ProbeVillager> behavior(
        List<MemoryModuleType<Integer>> memoryTypes, Kind[] kinds, Mode mode, Counters counters
    ) {
        return BehaviorBuilder.<ProbeVillager>create(instance -> {
            var first = condition(instance, memoryTypes.get(0), kinds[0], mode);
            var second = condition(instance, memoryTypes.get(1), kinds[1], mode);
            if (kinds.length == 2) {
                return instance.group(first, second).apply(instance, (a, b) ->
                    (level, entity, time) -> counters.accept(
                        3L * read(kinds[0], a) + 5L * read(kinds[1], b), time));
            }
            var third = condition(instance, memoryTypes.get(2), kinds[2], mode);
            if (kinds.length == 3) {
                return instance.group(first, second, third).apply(instance, (a, b, c) ->
                    (level, entity, time) -> counters.accept(
                        3L * read(kinds[0], a) + 5L * read(kinds[1], b) + 7L * read(kinds[2], c), time));
            }
            var fourth = condition(instance, memoryTypes.get(3), kinds[3], mode);
            return instance.group(first, second, third, fourth).apply(instance, (a, b, c, d) ->
                (level, entity, time) -> counters.accept(
                    3L * read(kinds[0], a) + 5L * read(kinds[1], b) + 7L * read(kinds[2], c)
                        + 11L * read(kinds[3], d), time));
        });
    }

    private static BehaviorBuilder<ProbeVillager, ? extends MemoryAccessor<?, Integer>> condition(
        BehaviorBuilder.Instance<ProbeVillager> instance, MemoryModuleType<Integer> type, Kind kind, Mode mode
    ) {
        BehaviorBuilder<ProbeVillager, ? extends MemoryAccessor<?, Integer>> condition = switch (kind) {
            case REGISTERED -> instance.registered(type);
            case ABSENT -> instance.absent(type);
            case PRESENT -> instance.present(type);
        };
        return mode == Mode.PURE ? condition : instance.map(Function.identity(), condition);
    }

    @SuppressWarnings("unchecked")
    private static long read(Kind kind, MemoryAccessor<?, Integer> accessor) {
        return switch (kind) {
            case REGISTERED -> OptionalBox.unbox((App<OptionalBox.Mu, Integer>) accessor.value()).orElse(0);
            case PRESENT -> IdF.get((App<IdF.Mu, Integer>) accessor.value());
            case ABSENT -> {
                Unit unit = Const.unbox((App<Const.Mu<Unit>, Integer>) accessor.value());
                if (unit != Unit.INSTANCE) {
                    throw new IllegalStateException("Absent accessor did not contain Unit.INSTANCE");
                }
                yield 1L;
            }
        };
    }

    private static int value(int entity, int slot) {
        return 1_000 + (entity % 1_024) * 4 + slot;
    }

    private static List<String> patterns(String selected) {
        if (!selected.equals("all")) {
            return List.of(selected);
        }
        List<String> patterns = new ArrayList<>(117);
        char[] alphabet = {'R', 'A', 'P'};
        for (int arity = 2; arity <= 4; arity++) {
            int combinations = arity == 2 ? 9 : arity == 3 ? 27 : 81;
            for (int combination = 0; combination < combinations; combination++) {
                char[] pattern = new char[arity];
                int remaining = combination;
                for (int slot = arity - 1; slot >= 0; slot--) {
                    pattern[slot] = alphabet[remaining % 3];
                    remaining /= 3;
                }
                patterns.add(new String(pattern));
            }
        }
        return patterns;
    }

    private static double median(long[] samples) {
        Arrays.sort(samples);
        return samples[(samples.length - 1) / 2] / 2.0 + samples[samples.length / 2] / 2.0;
    }

    private static Unsafe allocator() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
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

    private enum Kind {
        REGISTERED, ABSENT, PRESENT;

        static Kind from(char kind) {
            return switch (kind) {
                case 'R' -> REGISTERED;
                case 'A' -> ABSENT;
                case 'P' -> PRESENT;
                default -> throw new IllegalArgumentException("Memory patterns only accept R, A and P: " + kind);
            };
        }
    }

    private enum Mode {
        PURE("pure"),
        WRAPPED_CONTROL("wrapped-control");

        private final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    private static final class Counters {
        private long calls;
        private long checksum;

        boolean accept(long value, long time) {
            this.calls++;
            this.checksum += value + time;
            return true;
        }
    }

    private static final class Population {
        private final ProbeVillager[] entities;
        private final Counters counters = new Counters();
        private final OneShot<ProbeVillager> behavior;
        private final boolean allSuccess;
        private final long expectedValuePerPass;

        Population(
            Unsafe allocator, List<MemoryModuleType<Integer>> memoryTypes, Kind[] kinds, int failure, int size, Mode mode
        ) throws InstantiationException {
            this.entities = new ProbeVillager[size];
            this.allSuccess = failure == 0;
            List<MemoryModuleType<?>> registered = new ArrayList<>(kinds.length);
            for (int slot = 0; slot < kinds.length; slot++) {
                if (failure != slot + 1 || kinds[slot] != Kind.REGISTERED) {
                    registered.add(memoryTypes.get(slot));
                }
            }
            int[] weights = {3, 5, 7, 11};
            long expectedValues = 0;
            for (int index = 0; index < size; index++) {
                ProbeVillager entity = (ProbeVillager) allocator.allocateInstance(ProbeVillager.class);
                Brain<Villager> brain = new Brain<>(registered, List.of(), ImmutableList.of(), () -> null);
                entity.fixtureBrain = brain;
                this.entities[index] = entity;
                long expectedValue = 0;
                for (int slot = 0; slot < kinds.length; slot++) {
                    Kind kind = kinds[slot];
                    boolean failing = failure == slot + 1;
                    boolean present = switch (kind) {
                        case REGISTERED -> !failing && (index & 1) == 0;
                        case ABSENT -> failing;
                        case PRESENT -> !failing;
                    };
                    if (present) {
                        brain.setMemory(memoryTypes.get(slot), Integer.valueOf(value(index, slot)));
                    }
                    expectedValue += (long) weights[slot] * (kind == Kind.ABSENT ? 1 : present ? value(index, slot) : 0);
                }
                expectedValues += expectedValue;
            }
            this.expectedValuePerPass = expectedValues;
            this.behavior = behavior(memoryTypes, kinds, mode, this.counters);
        }

        void reset() {
            this.counters.calls = 0;
            this.counters.checksum = 0;
        }

        long run(int iterations) {
            long successes = 0;
            for (int iteration = 0; iteration < iterations; iteration++) {
                long time = (long) iteration + 1;
                for (int index = 0; index < this.entities.length; index++) {
                    if (this.behavior.trigger(null, this.entities[index], time)) {
                        successes++;
                    }
                }
            }
            return successes;
        }

        void verify(int iterations, long successes) {
            long operations = (long) iterations * this.entities.length;
            long expectedSuccesses = this.allSuccess ? operations : 0;
            long timeSum = (long) iterations * (iterations + 1L) / 2;
            long expectedChecksum = this.allSuccess
                ? this.expectedValuePerPass * iterations + this.entities.length * timeSum : 0;
            if (successes != expectedSuccesses || this.counters.calls != expectedSuccesses
                || this.counters.checksum != expectedChecksum) {
                throw new IllegalStateException("Window mismatch: successes=" + successes + ", callbacks=" + this.counters.calls
                    + ", expectedSuccesses=" + expectedSuccesses + ", checksum=" + this.counters.checksum
                    + ", expectedChecksum=" + expectedChecksum);
            }
            blackhole = successes ^ this.counters.checksum ^ operations;
        }
    }

    private static final class ProbeVillager extends Villager {
        private Brain<Villager> fixtureBrain;

        private ProbeVillager() {
            super(EntityType.VILLAGER, null);
            throw new AssertionError("Allocate without a world; only getBrain() is used");
        }

        @Override
        public Brain<Villager> getBrain() {
            return this.fixtureBrain;
        }
    }

    private record Options(
        String label, Path expectedJar, int warmup, int samples, int iterations, int entities,
        String pattern, String failure, String mode
    ) {
        static Options parse(String[] args) throws Exception {
            String label = "unlabeled";
            Path expectedJar = null;
            int warmup = 5;
            int samples = 7;
            int iterations = 100;
            int entities = NORMALIZED_ENTITIES;
            String pattern = "all";
            String failure = "all";
            String mode = "pure";
            for (String argument : args) {
                int separator = argument.indexOf('=');
                if (!argument.startsWith("--") || separator < 3 || separator == argument.length() - 1) {
                    throw new IllegalArgumentException("Expected --key=value; see class documentation: " + argument);
                }
                String key = argument.substring(2, separator);
                String value = argument.substring(separator + 1);
                switch (key) {
                    case "label" -> {
                        if (value.chars().anyMatch(Character::isWhitespace)) {
                            throw new IllegalArgumentException("--label must not contain whitespace");
                        }
                        label = value;
                    }
                    case "expected-server-jar" -> expectedJar = Path.of(value).toRealPath();
                    case "warmup" -> warmup = nonNegative(key, value);
                    case "samples" -> samples = positive(key, value);
                    case "iterations" -> iterations = positive(key, value);
                    case "entities" -> entities = positive(key, value);
                    case "pattern" -> pattern = value;
                    case "failure" -> failure = value;
                    case "mode" -> mode = value;
                    default -> throw new IllegalArgumentException("Unknown option: --" + key);
                }
            }
            if (expectedJar == null) {
                throw new IllegalArgumentException("--expected-server-jar=/absolute/path/to/server.jar is required");
            }
            if (!pattern.equals("all")) {
                if (pattern.length() < 2 || pattern.length() > 4) {
                    throw new IllegalArgumentException("--pattern requires 2, 3 or 4 characters");
                }
                for (int slot = 0; slot < pattern.length(); slot++) {
                    Kind.from(pattern.charAt(slot));
                }
            }
            if (!failure.equals("all") && !failure.equals("success")) {
                int position = positive("failure", failure);
                if (position > 4 || !pattern.equals("all") && position > pattern.length()) {
                    throw new IllegalArgumentException("--failure exceeds the selected arity");
                }
            }
            if (!mode.equals("pure") && !mode.equals("wrapped-control") && !mode.equals("both")) {
                throw new IllegalArgumentException("--mode requires pure, wrapped-control or both");
            }
            return new Options(label, expectedJar, warmup, samples, iterations, entities, pattern, failure, mode);
        }

        boolean acceptsFailure(int position) {
            return this.failure.equals("all")
                || (this.failure.equals("success") ? position == 0 : position == Integer.parseInt(this.failure));
        }

        private static int nonNegative(String key, String value) {
            int parsed = Integer.parseInt(value);
            if (parsed < 0) {
                throw new IllegalArgumentException("--" + key + " must be non-negative: " + value);
            }
            return parsed;
        }

        private static int positive(String key, String value) {
            int parsed = nonNegative(key, value);
            if (parsed == 0) {
                throw new IllegalArgumentException("--" + key + " must be positive");
            }
            return parsed;
        }
    }
}
