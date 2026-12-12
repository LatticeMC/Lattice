package net.minecraft.world.entity.ai;

import com.google.common.collect.ImmutableList;
import com.latticemc.lattice.util.collection.BehaviorControlArraySet;
import com.mojang.datafixers.util.Pair;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.schedule.Activity;
import sun.misc.Unsafe;

/**
 * Compares the same Brain.tick entry point in two server runtime jars.
 *
 * <p>The 25 x 80 adult villagers from the frozen POI fixture use CORE and WORK
 * and barrel job sites. Use the actual fisherman packages to obtain priority
 * keys, activity insertion order, group widths and one-shot vs. timed slots.
 * Stub world time and behavior effects. The fixture records the activity census,
 * so exercise three deterministic occupancies of the same groups.
 */
public final class BrainRunningGroupsBenchmark {
    private static final int VILLAGERS = 25 * 80;
    private static final int PARITY_TICKS = 96;

    private BrainRunningGroupsBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || Runtime.version().feature() != 25) {
            throw new IllegalArgumentException("Java 25 arguments: label expected-server-jar warmup samples ticks-per-sample");
        }
        Path expected = Path.of(args[1]).toRealPath();
        checkOrigin(Brain.class, expected);
        checkOrigin(BehaviorControlArraySet.class, expected);
        int warmup = positive(args[2]);
        int samples = positive(args[3]);
        int ticks = positive(args[4]);
        ThreadMXBean thread = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!thread.isCurrentThreadCpuTimeSupported() || !thread.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Current thread CPU time and allocated bytes are required");
        }
        thread.setThreadCpuTimeEnabled(true);
        thread.setThreadAllocatedMemoryEnabled(true);

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Unsafe allocator = allocator();
        Villager owner = (Villager) allocator.allocateInstance(Villager.class);
        List<ActivityTasks> tasks = adultFishermanTasks();
        print("BRAIN_RUNNING_ORIGIN label=%s brain=%s", args[0], expected);
        for (Occupancy occupancy : Occupancy.values()) {
            checkParityInputs(allocator, owner, tasks, occupancy);
            measure(allocator, owner, tasks, occupancy, thread, warmup, samples, ticks);
        }
    }

    private static void print(String format, Object... values) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, values));
    }

    private static int positive(String argument) {
        int value = Integer.parseInt(argument);
        if (value < 1) {
            throw new IllegalArgumentException("Expected a positive number: " + argument);
        }
        return value;
    }

    private static void checkOrigin(Class<?> type, Path expected) throws Exception {
        Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(expected)) {
            throw new IllegalStateException(type.getName() + " loaded from " + actual + ", expected " + expected);
        }
    }

    private static Unsafe allocator() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static List<ActivityTasks> adultFishermanTasks() {
        Holder<VillagerProfession> profession = BuiltInRegistries.VILLAGER_PROFESSION.getOrThrow(VillagerProfession.FISHERMAN);
        return List.of(
            new ActivityTasks(Activity.WORK, VillagerGoalPackages.getWorkPackage(profession, 0.5F, false)),
            new ActivityTasks(Activity.CORE, VillagerGoalPackages.getCorePackage(profession, 0.5F)),
            new ActivityTasks(Activity.MEET, VillagerGoalPackages.getMeetPackage(profession, 0.5F)),
            new ActivityTasks(Activity.REST, VillagerGoalPackages.getRestPackage(profession, 0.5F)),
            new ActivityTasks(Activity.IDLE, VillagerGoalPackages.getIdlePackage(profession, 0.5F)),
            new ActivityTasks(Activity.PANIC, VillagerGoalPackages.getPanicPackage(profession, 0.5F)),
            new ActivityTasks(Activity.PRE_RAID, VillagerGoalPackages.getPreRaidPackage(profession, 0.5F)),
            new ActivityTasks(Activity.RAID, VillagerGoalPackages.getRaidPackage(profession, 0.5F)),
            new ActivityTasks(Activity.HIDE, VillagerGoalPackages.getHidePackage(profession, 0.5F))
        );
    }

    private static void checkParityInputs(Unsafe allocator, Villager owner, List<ActivityTasks> tasks, Occupancy occupancy)
            throws InstantiationException {
        Trace trace = new Trace();
        Population parity = new Population(allocator, owner, tasks, occupancy, trace);
        parity.tick(PARITY_TICKS);
        if (trace.statusReads == 0 || trace.starts == 0 || trace.ticks == 0 || trace.stops == 0) {
            throw new IllegalStateException("Missing running behavior work in " + occupancy);
        }
        print(
            "BRAIN_RUNNING_PARITY case=%s villagers=%d ticks=%d status=%d attempts=%d starts=%d visits=%d stops=%d hash=%016x",
            occupancy, VILLAGERS, PARITY_TICKS, trace.statusReads, trace.attempts, trace.starts, trace.ticks, trace.stops, trace.hash);
    }

    private static void measure(
        Unsafe allocator, Villager owner, List<ActivityTasks> tasks, Occupancy occupancy,
        ThreadMXBean thread, int warmup, int samples, int ticks
    ) throws InstantiationException {
        long beforeSetup = thread.getCurrentThreadAllocatedBytes();
        Population population = new Population(allocator, owner, tasks, occupancy, null);
        double setupBytesPerBrain = (thread.getCurrentThreadAllocatedBytes() - beforeSetup) / (double) VILLAGERS;
        for (int round = 0; round < warmup; round++) {
            population.tick(ticks);
        }

        double operations = (double) ticks * VILLAGERS;
        double[] cpuPerBrainTick = new double[samples];
        double[] wallPerBrainTick = new double[samples];
        double[] bytesPerBrainTick = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            long bytesStart = thread.getCurrentThreadAllocatedBytes();
            long wallStart = System.nanoTime();
            long cpuStart = thread.getCurrentThreadCpuTime();
            population.tick(ticks);
            long cpu = thread.getCurrentThreadCpuTime() - cpuStart;
            long wall = System.nanoTime() - wallStart;
            long bytes = thread.getCurrentThreadAllocatedBytes() - bytesStart;
            if (cpu <= 0 || bytes < 0) {
                throw new IllegalStateException("Invalid CPU/allocation sample for " + occupancy + "; increase ticks per sample");
            }
            cpuPerBrainTick[sample] = cpu / operations;
            wallPerBrainTick[sample] = wall / operations;
            bytesPerBrainTick[sample] = bytes / operations;
            print(
                "BRAIN_RUNNING_SAMPLE case=%s index=%d cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f bytesPerBrainTick=%.4f",
                occupancy, sample + 1, cpuPerBrainTick[sample], wallPerBrainTick[sample], bytesPerBrainTick[sample]);
        }

        double medianCpu = median(cpuPerBrainTick);
        print("BRAIN_RUNNING_MEDIAN case=%s cpuNsPerBrainTick=%.3f wallNsPerBrainTick=%.3f "
                + "bytesPerBrainTick=%.4f cpuMsPer2000BrainTicks=%.6f setupBytesPerBrain=%.2f",
            occupancy, medianCpu, median(wallPerBrainTick), median(bytesPerBrainTick), medianCpu * VILLAGERS / 1_000_000.0, setupBytesPerBrain);
    }

    private static double median(double[] samples) {
        Arrays.sort(samples);
        return (samples[(samples.length - 1) / 2] + samples[samples.length / 2]) / 2.0;
    }

    private record ActivityTasks(Activity activity, ImmutableList<Pair<Integer, ? extends BehaviorControl<? super Villager>>> tasks) {
    }

    private enum Occupancy {
        SPARSE(8, 80, 12),
        MIXED(3, 48, 20),
        DENSE(1, 32, 24);

        private final int oneShotPeriod;
        private final int timedPeriod;
        private final int timedDuration;

        Occupancy(int oneShotPeriod, int timedPeriod, int timedDuration) {
            this.oneShotPeriod = oneShotPeriod;
            this.timedPeriod = timedPeriod;
            this.timedDuration = timedDuration;
        }
    }

    private static final class Population {
        private final ClockLevel level;
        private final Villager owner;
        private final List<Brain<Villager>> brains = new ArrayList<>(VILLAGERS);

        Population(Unsafe allocator, Villager owner, List<ActivityTasks> tasks, Occupancy occupancy, Trace trace)
                throws InstantiationException {
            this.level = (ClockLevel) allocator.allocateInstance(ClockLevel.class);
            this.owner = owner;
            int id = 0;
            for (int villager = 0; villager < VILLAGERS; villager++) {
                Brain<Villager> brain = new Brain<>(List.of(), List.of(), ImmutableList.of(), () -> null);
                for (ActivityTasks pack : tasks) {
                    ImmutableList.Builder<Pair<Integer, ? extends BehaviorControl<? super Villager>>> controls = ImmutableList.builder();
                    for (Pair<Integer, ? extends BehaviorControl<? super Villager>> task : pack.tasks()) {
                        int phase = Integer.rotateLeft(++id * 0x9e3779b9, 13);
                        boolean oneShot = task.getSecond() instanceof OneShot<?>;
                        int period = oneShot ? occupancy.oneShotPeriod : occupancy.timedPeriod;
                        int duration = oneShot ? 0 : occupancy.timedDuration + (phase & 7);
                        controls.add(Pair.of(task.getFirst(), new ScheduledControl(id, phase, period, duration, trace)));
                    }
                    brain.addActivity(pack.activity(), controls.build());
                }
                brain.setCoreActivities(Set.of(Activity.CORE));
                brain.setDefaultActivity(Activity.WORK);
                brain.useDefaultActivity();
                this.brains.add(brain);
            }
        }

        void tick(int ticks) {
            for (int tick = 0; tick < ticks; tick++) {
                this.level.time++;
                for (int villager = 0; villager < VILLAGERS; villager++) {
                    this.brains.get(villager).tick(this.level, this.owner);
                }
            }
        }
    }

    private static final class ClockLevel extends ServerLevel {
        private long time;

        private ClockLevel() {
            // The scheduling fixture only needs the clock. Allocation bypasses the world constructor.
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("ClockLevel must be allocated without constructing a server");
        }

        @Override
        public long getGameTime() {
            return this.time;
        }
    }

    private static final class ScheduledControl implements BehaviorControl<Villager> {
        private final int id;
        private final int period;
        private final int duration;
        private final Trace trace;
        private long nextStart;
        private long endTick;
        private Behavior.Status status = Behavior.Status.STOPPED;

        ScheduledControl(int id, int phase, int period, int duration, Trace trace) {
            this.id = id;
            this.period = period;
            this.duration = duration;
            this.trace = trace;
            this.nextStart = 1 + Math.floorMod(phase, period);
        }

        @Override
        public Behavior.Status getStatus() {
            if (this.trace != null) {
                this.trace.statusReads++;
                this.trace.record(this.id, this.status == Behavior.Status.RUNNING ? 2 : 1);
            }
            return this.status;
        }

        @Override
        public boolean tryStart(ServerLevel level, Villager entity, long gameTime) {
            boolean started = gameTime >= this.nextStart;
            if (this.trace != null) {
                this.trace.attempts++;
                this.trace.record(this.id, started ? 4 : 3);
            }
            if (started) {
                this.nextStart = gameTime + this.period;
                this.endTick = gameTime + this.duration;
                this.status = Behavior.Status.RUNNING;
                if (this.trace != null) {
                    this.trace.starts++;
                }
            }
            return started;
        }

        @Override
        public void tickOrStop(ServerLevel level, Villager entity, long gameTime) {
            if (this.trace != null) {
                this.trace.ticks++;
                this.trace.record(this.id, 5);
            }
            if (gameTime >= this.endTick) {
                this.doStop(level, entity, gameTime);
            }
        }

        @Override
        public void doStop(ServerLevel level, Villager entity, long gameTime) {
            this.status = Behavior.Status.STOPPED;
            if (this.trace != null) {
                this.trace.stops++;
                this.trace.record(this.id, 6);
            }
        }

        @Override
        public String debugString() {
            return "scheduled control " + this.id;
        }
    }

    private static final class Trace {
        private long hash = 0xcbf29ce484222325L;
        private long statusReads;
        private long attempts;
        private long starts;
        private long ticks;
        private long stops;

        void record(int behavior, int action) {
            this.hash = (this.hash ^ ((long) behavior << 3 | action)) * 0x100000001b3L;
        }
    }
}
