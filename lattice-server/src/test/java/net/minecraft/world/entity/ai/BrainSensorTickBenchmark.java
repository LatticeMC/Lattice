package net.minecraft.world.entity.ai;

import com.google.common.collect.ImmutableList;
import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.ThreadMXBean;
import io.papermc.paper.configuration.WorldConfiguration;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.sensing.SensorType;
import net.minecraft.world.entity.npc.villager.Villager;
import sun.misc.Unsafe;

/** Runs the production Brain sensor pass from a before or after runtime jar. */
public final class BrainSensorTickBenchmark {
    private static final int BRAINS = 2_000;
    // Villager.SENSOR_TYPES order and the corresponding default scan rates.
    private static final int[] SCAN_RATES = {20, 20, 20, 20, 20, 20, 20, 40, 200};

    private BrainSensorTickBenchmark() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length != 5 || Runtime.version().feature() != 25) {
            throw new IllegalArgumentException("Java 25 arguments: label expected-server-jar warmup samples ticks-per-sample");
        }
        Path expectedJar = Path.of(args[1]).toRealPath();
        requireOrigin(Brain.class, expectedJar);
        requireOrigin(Sensor.class, expectedJar);
        int warmup = positive(args[2]);
        int samples = positive(args[3]);
        int ticks = positive(args[4]);
        ThreadMXBean thread = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!thread.isCurrentThreadCpuTimeSupported() || !thread.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU and allocated-byte counters are required");
        }
        thread.setThreadCpuTimeEnabled(true);
        thread.setThreadAllocatedMemoryEnabled(true);

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Access access = new Access();
        Unsafe allocator = allocator();
        ProbeLevel level = (ProbeLevel) allocator.allocateInstance(ProbeLevel.class);
        level.config = (WorldConfiguration) allocator.allocateInstance(WorldConfiguration.class);
        level.config.tickRates = level.config.new TickRates();
        ProbeVillager owner = (ProbeVillager) allocator.allocateInstance(ProbeVillager.class);

        print("BRAIN_SENSOR_ORIGIN label=%s jar=%s", args[0], expectedJar);
        verifyRegistrationAndCopy(access, level, owner);
        reportRetainedLayout(allocator);
        measure("not-due", population(access, false), access, level, owner, thread, warmup, samples, ticks);
        measure("periodic", population(access, true), access, level, owner, thread, warmup, samples, ticks);
    }

    private static void requireOrigin(Class<?> type, Path expected) throws Exception {
        Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(expected)) {
            throw new IllegalStateException(type.getName() + " loaded from " + actual + ", expected " + expected);
        }
    }

    private static int positive(String argument) {
        int value = Integer.parseInt(argument);
        if (value < 1) {
            throw new IllegalArgumentException("Expected a positive number: " + argument);
        }
        return value;
    }

    private static Unsafe allocator() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static void reportRetainedLayout(Unsafe allocator) {
        int alignment = Integer.parseInt(ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
            .getVMOption("ObjectAlignmentInBytes").getValue());
        int referenceBytes = allocator.arrayIndexScale(Object[].class);
        long fieldEnd = allocator.arrayBaseOffset(byte[].class) - Integer.BYTES;
        boolean hasSnapshot = false;
        for (Field field : Brain.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            Class<?> type = field.getType();
            int width = !type.isPrimitive() ? referenceBytes
                : type == long.class || type == double.class ? Long.BYTES
                : type == int.class || type == float.class ? Integer.BYTES
                : type == char.class || type == short.class ? Short.BYTES : Byte.BYTES;
            fieldEnd = Math.max(fieldEnd, allocator.objectFieldOffset(field) + width);
            hasSnapshot |= field.getName().equals("sensorTickOrder");
        }
        long brainBytes = (fieldEnd + alignment - 1) / alignment * alignment;
        long snapshotBytes = hasSnapshot
            ? ((long) allocator.arrayBaseOffset(Object[].class) + (long) referenceBytes * SCAN_RATES.length
                + alignment - 1) / alignment * alignment
            : 0;
        print("BRAIN_SENSOR_LAYOUT_ESTIMATE alignment=%d referenceBytes=%d brainShallowBytes=%d "
                + "snapshotBytesPerBrain=%d snapshotBytesPer2000Brains=%d",
            alignment, referenceBytes, brainBytes, snapshotBytes, snapshotBytes * BRAINS);
    }

    private static Brain<ProbeVillager> brain(List<SensorType<ProbeSensor>> types) {
        return new Brain<>(List.of(), types, ImmutableList.of(), () -> null);
    }

    private static void verifyRegistrationAndCopy(Access access, ServerLevel level, LivingEntity owner) throws Throwable {
        List<String> trace = new ArrayList<>();
        int[] nextId = {0};
        SensorType<ProbeSensor> a = access.type(() -> new ProbeSensor(access.countdown, 20, 1, "A" + ++nextId[0], trace));
        SensorType<ProbeSensor> b = access.type(() -> new ProbeSensor(access.countdown, 20, 1, "B" + ++nextId[0], trace));
        Brain<ProbeVillager> original = brain(List.of(b, a, b));
        access.tick(original, level, owner);
        Brain<ProbeVillager> copied = original.copyWithoutBehaviors();
        access.tick(copied, level, owner);
        access.tick(original, level, owner);

        List<String> expected = List.of(
            "create:B1", "create:A2", "create:B3", "requires:B3", "requires:A2", "due:B3", "due:A2",
            "create:B4", "create:A5", "requires:B4", "requires:A5", "due:B4", "due:A5"
        );
        if (!trace.equals(expected)) {
            throw new IllegalStateException("Unexpected registration, copy or due order: " + trace);
        }
        print("BRAIN_SENSOR_PARITY order=%s", String.join(",", trace));
    }

    private static Population population(Access access, boolean periodic) throws ReflectiveOperationException {
        List<ProbeSensor> sensors = new ArrayList<>(BRAINS * SCAN_RATES.length);
        List<SensorType<ProbeSensor>> types = new ArrayList<>(SCAN_RATES.length);
        for (int i = 0; i < SCAN_RATES.length; i++) {
            int slot = i;
            int rate = SCAN_RATES[i];
            types.add(access.type(() -> {
                int brain = sensors.size() / SCAN_RATES.length;
                long firstTick = periodic ? 1 + Math.floorMod(31 * brain + 7 * slot, rate) : Long.MAX_VALUE;
                ProbeSensor sensor = new ProbeSensor(access.countdown, rate, firstTick, "", null);
                sensors.add(sensor);
                return sensor;
            }));
        }

        List<Brain<ProbeVillager>> brains = new ArrayList<>(BRAINS);
        for (int i = 0; i < BRAINS; i++) {
            brains.add(brain(types));
        }
        if (sensors.size() != BRAINS * SCAN_RATES.length) {
            throw new IllegalStateException("Unexpected number of sensors in the population");
        }
        return new Population(brains, sensors);
    }

    private static void measure(
        String label, Population population, Access access, ServerLevel level, LivingEntity owner,
        ThreadMXBean thread, int warmup, int samples, int ticks
    ) throws Throwable {
        for (int i = 0; i < warmup; i++) {
            population.tick(access, level, owner, ticks);
        }
        double operations = (double) ticks * BRAINS;
        double[] cpuSamples = new double[samples];
        double[] allocSamples = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            long startBytes = thread.getCurrentThreadAllocatedBytes();
            long startCpu = thread.getCurrentThreadCpuTime();
            population.tick(access, level, owner, ticks);
            long cpu = thread.getCurrentThreadCpuTime() - startCpu;
            long bytes = thread.getCurrentThreadAllocatedBytes() - startBytes;
            if (cpu <= 0 || bytes < 0) {
                throw new IllegalStateException("Invalid CPU/allocation sample in " + label + "; increase ticks per sample");
            }
            cpuSamples[sample] = cpu / operations;
            allocSamples[sample] = bytes / operations;
            print("BRAIN_SENSOR_SAMPLE case=%s index=%d cpuNsPerBrainTick=%.3f bytesPerBrainTick=%.4f",
                label, sample + 1, cpuSamples[sample], allocSamples[sample]);
        }
        long due = population.verifyCountdowns(access.countdown, ((long) warmup + samples) * ticks);
        print("BRAIN_SENSOR_PARITY case=%s brains=%d sensors=%d due=%d", label, BRAINS, population.sensors.size(), due);
        double cpu = median(cpuSamples);
        print("BRAIN_SENSOR_MEDIAN case=%s cpuNsPerBrainTick=%.3f cpuMsPer2000BrainTicks=%.6f bytesPerBrainTick=%.4f",
            label, cpu, cpu * BRAINS / 1_000_000.0, median(allocSamples));
    }

    private static double median(double[] samples) {
        Arrays.sort(samples);
        return (samples[(samples.length - 1) / 2] + samples[samples.length / 2]) / 2.0;
    }

    private static void print(String format, Object... values) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, values));
    }

    private record Population(List<Brain<ProbeVillager>> brains, List<ProbeSensor> sensors) {
        void tick(Access access, ServerLevel level, LivingEntity owner, int ticks) throws Throwable {
            for (int tick = 0; tick < ticks; tick++) {
                for (int index = 0; index < this.brains.size(); index++) {
                    access.tick(this.brains.get(index), level, owner);
                }
            }
        }

        long verifyCountdowns(VarHandle countdown, long ticks) {
            long due = 0;
            for (ProbeSensor sensor : this.sensors) {
                long elapsedSinceFirst = ticks - sensor.firstTick;
                long expectedCalls = elapsedSinceFirst < 0 ? 0 : elapsedSinceFirst / sensor.period + 1;
                long expectedCountdown = elapsedSinceFirst < 0 ? -elapsedSinceFirst : sensor.period - elapsedSinceFirst % sensor.period;
                if (sensor.dueCalls != expectedCalls || (long) countdown.get(sensor) != expectedCountdown) {
                    throw new IllegalStateException("Sensor work or countdown differs from its schedule");
                }
                due += sensor.dueCalls;
            }
            return due;
        }
    }

    private static final class Access {
        private static final MethodHandle TICK_SENSORS = tickSensorsHandle();
        private final Constructor<?> sensorType;
        private final VarHandle countdown;

        Access() throws ReflectiveOperationException {
            this.sensorType = SensorType.class.getDeclaredConstructor(Supplier.class);
            this.sensorType.setAccessible(true);
            this.countdown = MethodHandles.privateLookupIn(Sensor.class, MethodHandles.lookup())
                .findVarHandle(Sensor.class, "timeToTick", long.class);
        }

        private static MethodHandle tickSensorsHandle() {
            try {
                return MethodHandles.privateLookupIn(Brain.class, MethodHandles.lookup())
                    .findVirtual(Brain.class, "tickSensors", MethodType.methodType(void.class, ServerLevel.class, LivingEntity.class));
            } catch (ReflectiveOperationException exception) {
                throw new ExceptionInInitializerError(exception);
            }
        }

        @SuppressWarnings("unchecked")
        SensorType<ProbeSensor> type(Supplier<ProbeSensor> factory) throws ReflectiveOperationException {
            return (SensorType<ProbeSensor>) this.sensorType.newInstance(factory);
        }

        void tick(Brain<ProbeVillager> brain, ServerLevel level, LivingEntity owner) throws Throwable {
            TICK_SENSORS.invokeExact(brain, level, owner);
        }
    }

    private static final class ProbeSensor extends Sensor<ProbeVillager> {
        private final int period;
        private final long firstTick;
        private final String id;
        private final List<String> trace;
        private long dueCalls;

        ProbeSensor(VarHandle countdown, int period, long firstTick, String id, List<String> trace) {
            super(period);
            this.period = period;
            this.firstTick = firstTick;
            this.id = id;
            this.trace = trace;
            // Seed only the fixture's initial phase. Sensor.tick owns subsequent decrements and resets.
            countdown.set(this, firstTick);
            this.record("create:");
        }

        @Override
        public Set<MemoryModuleType<?>> requires() {
            this.record("requires:");
            return Set.of();
        }

        @Override
        protected void doTick(ServerLevel level, ProbeVillager owner) {
            this.dueCalls++;
            this.record("due:");
        }

        private void record(String event) {
            if (this.trace != null) {
                this.trace.add(event + this.id);
            }
        }
    }

    private static final class ProbeLevel extends ServerLevel {
        private WorldConfiguration config;

        private ProbeLevel() {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Fixture uses only paperConfig()");
        }

        @Override
        public WorldConfiguration paperConfig() {
            return this.config;
        }
    }

    private static final class ProbeVillager extends Villager {
        private ProbeVillager() {
            super(EntityType.VILLAGER, null);
            throw new AssertionError("Fixture uses only entity type and follow range");
        }

        @Override
        public EntityType<?> getType() {
            return EntityType.VILLAGER;
        }

        @Override
        public double getAttributeValue(Holder<Attribute> attribute) {
            return 16.0;
        }
    }
}
