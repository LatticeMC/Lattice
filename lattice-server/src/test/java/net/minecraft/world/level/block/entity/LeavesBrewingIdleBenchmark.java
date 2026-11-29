package net.minecraft.world.level.block.entity;

import com.sun.management.ThreadMXBean;
import java.io.BufferedWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarFile;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import sun.misc.Unsafe;

/**
 * 直接调用生产 serverTick；用独立 JVM 和前置 baseline jar 比较同一 driver。
 * Level 只提供真实 PotionBrewing；不使用 Mockito，也不把插件事件 Mock 计入性能结果。
 * 每 op 包含一次 tick、最少状态准备和一次结果观察，不代表完整世界 tick 的开销。
 */
public final class LeavesBrewingIdleBenchmark {
    private static final BlockPos POS = new BlockPos(1, 64, 2);
    private static final Unsafe UNSAFE = unsafe();
    private static volatile Object escape;
    private static volatile long sink;

    private LeavesBrewingIdleBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            throw new IllegalArgumentException("Use -DleavesBrewingBench.rounds/samples/warmup/case/output/baselineJar");
        }
        verifySource();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        ThreadMXBean bean = (ThreadMXBean)ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported() || !bean.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread allocation and CPU measurements are required");
        }
        bean.setThreadAllocatedMemoryEnabled(true);
        bean.setThreadCpuTimeEnabled(true);
        int rounds = Integer.getInteger("leavesBrewingBench.rounds", 200_000);
        int samples = Integer.getInteger("leavesBrewingBench.samples", 9);
        int warmup = Integer.getInteger("leavesBrewingBench.warmup", 20);
        long minimumWarmupNanos = System.getProperty("leavesBrewingBench.warmup") == null ? 750_000_000L : 0L;
        if (rounds <= 0 || samples <= 0 || warmup <= 0) {
            throw new IllegalArgumentException("rounds, samples, and warmup must be positive");
        }
        System.err.println("BREWING_SOURCE " + BrewingStandBlockEntity.class.getProtectionDomain().getCodeSource().getLocation());
        System.err.println("BREWING_LIMITS production method; no chunk/world ticking; no event mocks or event timing");
        System.err.println("BREWING_LIMITS fuel-event case requires real Bukkit/plugin context and is covered only by correctness tests");
        String filter = System.getProperty("leavesBrewingBench.case", "all");
        String output = System.getProperty("leavesBrewingBench.output");
        List<String> names = List.of("empty", "bottles-only", "ingredient-no-mix", "active-brew", "bottle-change", "ingredient-wakeup");
        if (!filter.equals("all") && !names.contains(filter)) {
            throw new IllegalArgumentException("Unknown case: " + filter);
        }
        try (BufferedWriter csv = output == null ? null : Files.newBufferedWriter(Path.of(output), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            emit(csv, "case,sample,ns_op,cpu_ns_op,bytes_op,checksum");
            for (String name : names) {
                if (!filter.equals("all") && !filter.equals(name)) {
                    continue;
                }
                Fixture fixture = new Fixture(name);
                long warmupStarted = System.nanoTime();
                for (int i = 0; i < warmup || System.nanoTime() - warmupStarted < minimumWarmupNanos; i++) {
                    fixture.reset();
                    sink = fixture.run(rounds);
                }
                double[] nanos = new double[samples];
                double[] cpuNanos = new double[samples];
                double[] bytes = new double[samples];
                Long expectedChecksum = null;
                for (int i = 0; i < samples; i++) {
                    fixture.reset();
                    long allocatedBefore = bean.getThreadAllocatedBytes(Thread.currentThread().threadId());
                    long cpuBefore = bean.getCurrentThreadCpuTime();
                    long before = System.nanoTime();
                    long checksum = fixture.run(rounds);
                    nanos[i] = (double)(System.nanoTime() - before) / rounds;
                    cpuNanos[i] = (double)(bean.getCurrentThreadCpuTime() - cpuBefore) / rounds;
                    bytes[i] = (double)(bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - allocatedBefore) / rounds;
                    if (expectedChecksum != null && expectedChecksum.longValue() != checksum) {
                        throw new IllegalStateException("Unstable checksum for " + name + ": " + expectedChecksum + " vs " + checksum);
                    }
                    expectedChecksum = checksum;
                    sink = checksum;
                    emit(csv, String.format(Locale.ROOT, "%s,%d,%.3f,%.3f,%.3f,%d", name, i, nanos[i], cpuNanos[i], bytes[i], checksum));
                }
                emit(csv, String.format(Locale.ROOT, "%s,median,%.3f,%.3f,%.3f,%d", name,
                    median(nanos), median(cpuNanos), median(bytes), expectedChecksum));
            }
        }
    }

    private static final class Fixture {
        final String name;
        final MinimalLevel level;
        final BrewingStandBlockEntity stand = new BrewingStandBlockEntity(POS, Blocks.BREWING_STAND.defaultBlockState());
        final ItemStack bottle = new ItemStack(Items.POTION);
        final ItemStack ingredient = new ItemStack(Items.NETHER_WART);

        Fixture(String name) throws Exception {
            this.name = name;
            this.level = (MinimalLevel)UNSAFE.allocateInstance(MinimalLevel.class);
            this.level.brewing = PotionBrewing.bootstrap(FeatureFlags.DEFAULT_FLAGS);
            this.level.state = Blocks.BREWING_STAND.defaultBlockState();
            this.bottle.set(DataComponents.POTION_CONTENTS, new PotionContents(name.equals("ingredient-no-mix") ? Potions.AWKWARD : Potions.WATER));
            this.stand.setLevel(this.level);
            field(BrewingStandBlockEntity.class, "ingredient").set(this.stand, Items.NETHER_WART);
            this.verifyCaseInputs();
            this.reset();
        }

        void verifyCaseInputs() {
            if (this.name.equals("ingredient-no-mix") || this.name.equals("active-brew") || this.name.equals("ingredient-wakeup")) {
                boolean isIngredient = this.level.brewing.isIngredient(this.ingredient);
                boolean hasMix = this.level.brewing.hasMix(this.bottle, this.ingredient);
                boolean expectedMix = !this.name.equals("ingredient-no-mix");
                if (!isIngredient || hasMix != expectedMix) {
                    throw new IllegalStateException("Invalid inputs for " + this.name + ": isIngredient=" + isIngredient
                        + ", hasMix=" + hasMix + ", expectedMix=" + expectedMix);
                }
            }
        }

        void reset() {
            this.stand.getItems().set(0, this.name.equals("empty") ? ItemStack.EMPTY : this.bottle);
            this.stand.getItems().set(3, this.name.equals("ingredient-no-mix") || this.name.equals("active-brew")
                || this.name.equals("ingredient-wakeup") ? this.ingredient : ItemStack.EMPTY);
            this.stand.fuel = 1;
            this.stand.brewTime = this.name.equals("active-brew") || this.name.equals("ingredient-wakeup") ? 200 : 0;
            BrewingStandBlockEntity.serverTick(this.level, POS, this.level.state, this.stand);
            this.level.changes = 0;
        }

        long run(int rounds) {
            long checksum = 0;
            for (int i = 0; i < rounds; i++) {
                if (this.name.equals("active-brew")) {
                    this.stand.brewTime = 200;
                } else if (this.name.equals("bottle-change")) {
                    this.stand.getItems().set(0, (i & 1) == 0 ? ItemStack.EMPTY : this.bottle);
                } else if (this.name.equals("ingredient-wakeup")) {
                    this.stand.getItems().set(3, (i & 1) == 0 ? ItemStack.EMPTY : this.ingredient);
                    this.stand.brewTime = (i & 1) == 0 ? 0 : 200;
                }
                BrewingStandBlockEntity.serverTick(this.level, POS, this.level.state, this.stand);
                checksum += this.stand.brewTime + this.stand.fuel;
            }
            escape = this.stand;
            return checksum + this.level.changes;
        }
    }

    /** Constructor is deliberately bypassed: these overrides are the entire external dependency boundary. */
    private static final class MinimalLevel extends ServerLevel {
        PotionBrewing brewing;
        BlockState state;
        long changes;

        private MinimalLevel() {
            super((MinecraftServer)null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Use allocateInstance");
        }

        @Override
        public PotionBrewing potionBrewing() {
            return this.brewing;
        }

        @Override
        public boolean setBlock(BlockPos pos, BlockState state, int flags) {
            this.state = state;
            ++this.changes;
            return true;
        }

        @Override
        public void blockEntityChanged(BlockPos pos) {
            ++this.changes;
        }

        @Override
        public void updateNeighbourForOutputSignal(BlockPos pos, Block block) {
            ++this.changes;
        }
    }

    private static double median(double[] values) {
        Arrays.sort(values);
        return values[values.length / 2];
    }

    private static void emit(BufferedWriter csv, String row) throws java.io.IOException {
        System.out.println(row);
        if (csv != null) {
            csv.write(row);
            csv.newLine();
        }
    }

    private static void verifySource() throws Exception {
        String expected = System.getProperty("leavesBrewingBench.baselineJar");
        if (expected == null) {
            return;
        }
        Path baseline = Path.of(expected).toRealPath();
        try (JarFile jar = new JarFile(baseline.toFile())) {
            if (jar.getJarEntry("net/minecraft/world/level/block/entity/BrewingStandBlockEntity.class") == null) {
                throw new IllegalArgumentException("Baseline jar lacks BrewingStandBlockEntity: " + baseline);
            }
        }
        Path actual = Path.of(BrewingStandBlockEntity.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(baseline)) {
            throw new IllegalStateException("Expected BrewingStandBlockEntity from " + baseline + ", loaded " + actual);
        }
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Unsafe unsafe() {
        try {
            return (Unsafe)field(Unsafe.class, "theUnsafe").get(null);
        } catch (IllegalAccessException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
