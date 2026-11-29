package net.minecraft.world.level.block;

import com.sun.management.ThreadMXBean;
import io.papermc.paper.configuration.WorldConfiguration;
import java.io.BufferedWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarFile;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.Difficulty;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import sun.misc.Unsafe;

/**
 * 对同一真实 FireBlock.tick 使用独立 JVM / 前置 baseline jar 做 A/B。
 * 计时区没有 Mockito；最小 Level 只以数组和真实 BlockState 提供世界依赖。
 * 数组读取不包含生产 chunk 查询成本；事件域由正确性测试覆盖，不在此伪造事件开销。
 */
public final class LeavesFireIgniteOddsBenchmark {
    private static final Unsafe UNSAFE = unsafe();
    private static volatile long sink;

    private LeavesFireIgniteOddsBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            throw new IllegalArgumentException("Use -DleavesFireBench.rounds/samples/warmup/case/output/baselineJar");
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
        int rounds = Integer.getInteger("leavesFireBench.rounds", 10_000);
        int samples = Integer.getInteger("leavesFireBench.samples", 9);
        int warmup = Integer.getInteger("leavesFireBench.warmup", 10);
        long minimumWarmupNanos = System.getProperty("leavesFireBench.warmup") == null ? 750_000_000L : 0L;
        if (rounds <= 0 || samples <= 0 || warmup <= 0) {
            throw new IllegalArgumentException("rounds, samples and warmup must be positive");
        }
        System.err.println("FIRE_SOURCE " + FireBlock.class.getProtectionDomain().getCodeSource().getLocation());
        System.err.println("FIRE_LIMITS real tick, real states, array-backed Level; no chunk engine, callbacks or Mockito in timed work");
        String filter = System.getProperty("leavesFireBench.case", "all");
        String output = System.getProperty("leavesFireBench.output");
        List<String> names = List.of("air", "sparse-fuel", "dense-fuel", "waterlogged", "chunk-boundary", "capture", "unloaded");
        if (!filter.equals("all") && !names.contains(filter)) {
            throw new IllegalArgumentException("Unknown case: " + filter);
        }

        // Bootstrap alone does not load datapack tags. Bind only the real netherrack infiniburn tag for this isolated JVM fixture.
        Holder.Reference<Block> netherrack = Blocks.NETHERRACK.builtInRegistryHolder();
        List<TagKey<Block>> savedTags = netherrack.tags().toList();
        List<TagKey<Block>> tags = new ArrayList<>(savedTags);
        if (!tags.contains(BlockTags.INFINIBURN_NETHER)) {
            tags.add(BlockTags.INFINIBURN_NETHER);
        }
        Method bindTags = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
        bindTags.setAccessible(true);
        bindTags.invoke(netherrack, tags);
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
                double[] cpu = new double[samples];
                double[] bytes = new double[samples];
                Long expectedChecksum = null;
                for (int i = 0; i < samples; i++) {
                    fixture.reset();
                    long beforeBytes = bean.getThreadAllocatedBytes(Thread.currentThread().threadId());
                    long beforeCpu = bean.getCurrentThreadCpuTime();
                    long before = System.nanoTime();
                    long checksum = fixture.run(rounds);
                    nanos[i] = (double)(System.nanoTime() - before) / rounds;
                    cpu[i] = (double)(bean.getCurrentThreadCpuTime() - beforeCpu) / rounds;
                    bytes[i] = (double)(bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - beforeBytes) / rounds;
                    if (expectedChecksum != null && expectedChecksum.longValue() != checksum) {
                        throw new IllegalStateException("Unstable checksum for " + name + ": " + expectedChecksum + " vs " + checksum);
                    }
                    expectedChecksum = checksum;
                    sink = checksum;
                    emit(csv, String.format(Locale.ROOT, "%s,%d,%.3f,%.3f,%.3f,%d", name, i, nanos[i], cpu[i], bytes[i], checksum));
                    System.err.printf(Locale.ROOT, "FIRE_READS case=%s sample=%d total=%d reads_op=%.3f%n",
                        name, i, fixture.level.reads, (double)fixture.level.reads / rounds);
                }
                emit(csv, String.format(Locale.ROOT, "%s,median,%.3f,%.3f,%.3f,%d", name,
                    median(nanos), median(cpu), median(bytes), expectedChecksum));
            }
        } finally {
            bindTags.invoke(netherrack, savedTags);
        }
    }

    private static final class Fixture {
        final MinimalLevel level;
        final FireBlock fire = (FireBlock)Blocks.FIRE;
        final NoSpreadRandom random = new NoSpreadRandom();
        final BlockState[] initialStates;

        Fixture(String name) throws Exception {
            level = (MinimalLevel)UNSAFE.allocateInstance(MinimalLevel.class);
            level.source = name.equals("chunk-boundary") ? new BlockPos(0, 64, 0) : new BlockPos(8, 64, 8);
            level.states = new BlockState[5 * 8 * 5];
            Arrays.fill(level.states, Blocks.AIR.defaultBlockState());
            level.put(level.source, Blocks.FIRE.defaultBlockState());
            level.put(level.source.below(), Blocks.NETHERRACK.defaultBlockState());
            if (!name.equals("air") && !name.equals("waterlogged")) {
                level.put(level.source.east(), Blocks.OAK_PLANKS.defaultBlockState());
            }
            if (name.equals("dense-fuel") || name.equals("waterlogged")) {
                BlockState fuel = name.equals("waterlogged")
                    ? Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true)
                    : Blocks.OAK_LEAVES.defaultBlockState();
                for (int x = -2; x <= 2; x++) {
                    for (int z = -2; z <= 2; z++) {
                        for (int y = 0; y <= 4; y++) {
                            if (((x + z + y) & 1) == 0 && (x != 0 || y != 0 || z != 0)) {
                                level.put(level.source.offset(x, y, z), fuel);
                            }
                        }
                    }
                }
            }
            level.captureTreeGeneration = name.equals("capture");
            level.loaded = !name.equals("unloaded");
            level.chunk = (LevelChunk)UNSAFE.allocateInstance(LevelChunk.class);
            level.config = (WorldConfiguration)UNSAFE.allocateInstance(WorldConfiguration.class);
            level.config.environment = level.config.new Environment();
            level.attributes = EnvironmentAttributeSystem.builder().build();
            level.dimension = new DimensionType(false, true, false, 1.0, -64, 384, 384,
                BlockTags.INFINIBURN_NETHER, 0, new DimensionType.MonsterSettings(ConstantInt.of(0), 0),
                DimensionType.Skybox.OVERWORLD, DimensionType.CardinalLightType.DEFAULT, EnvironmentAttributeMap.EMPTY, HolderSet.direct());
            field(Level.class, "random").set(level, random);
            initialStates = level.states.clone();
        }

        void reset() {
            System.arraycopy(initialStates, 0, level.states, 0, initialStates.length);
            level.reads = 0;
            random.calls = 0;
            level.attributes.invalidateTickCache();
        }

        long run(int rounds) {
            long checksum = 0;
            for (int i = 0; i < rounds; i++) {
                random.calls = 0;
                fire.tick(Blocks.FIRE.defaultBlockState(), level, level.source, random);
                checksum += random.calls;
            }
            return checksum;
        }
    }

    private static final class MinimalLevel extends ServerLevel {
        BlockPos source;
        BlockState[] states;
        LevelChunk chunk;
        WorldConfiguration config;
        EnvironmentAttributeSystem attributes;
        DimensionType dimension;
        boolean loaded;
        long reads;

        private MinimalLevel() {
            super((MinecraftServer)null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Use allocateInstance");
        }

        private int index(BlockPos pos) {
            int x = pos.getX() - source.getX() + 2;
            int y = pos.getY() - source.getY() + 2;
            int z = pos.getZ() - source.getZ() + 2;
            return x < 0 || x >= 5 || y < 0 || y >= 8 || z < 0 || z >= 5 ? -1 : (x * 5 + z) * 8 + y;
        }

        void put(BlockPos pos, BlockState state) { states[index(pos)] = state; }
        @Override public BlockState getBlockState(BlockPos pos) {
            reads++;
            int index = index(pos);
            return index < 0 ? Blocks.AIR.defaultBlockState() : states[index];
        }
        @Override public LevelChunk getChunkIfLoaded(int x, int z) { return loaded ? chunk : null; }
        @Override public WorldConfiguration paperConfig() { return config; }
        @Override public DimensionType dimensionType() { return dimension; }
        @Override public EnvironmentAttributeSystem environmentAttributes() { return attributes; }
        @Override public Difficulty getDifficulty() { return Difficulty.NORMAL; }
        @Override public boolean canSpreadFireAround(BlockPos pos) { return true; }
        @Override public boolean isRaining() { return false; }
        @Override public void scheduleTick(BlockPos pos, Block block, int delay) { }
        @Override public boolean setBlock(BlockPos pos, BlockState state, int flags) {
            throw new AssertionError("No-spread fixture unexpectedly wrote a block");
        }
    }

    private static final class NoSpreadRandom implements RandomSource {
        int calls;
        @Override public int nextInt(int bound) { return calls++ < 2 ? 0 : bound - 1; }
        @Override public RandomSource fork() { throw new UnsupportedOperationException(); }
        @Override public PositionalRandomFactory forkPositional() { throw new UnsupportedOperationException(); }
        @Override public void setSeed(long seed) { throw new UnsupportedOperationException(); }
        @Override public int nextInt() { throw new UnsupportedOperationException(); }
        @Override public long nextLong() { throw new UnsupportedOperationException(); }
        @Override public boolean nextBoolean() { throw new UnsupportedOperationException(); }
        @Override public float nextFloat() { throw new UnsupportedOperationException(); }
        @Override public double nextDouble() { throw new UnsupportedOperationException(); }
        @Override public double nextGaussian() { throw new UnsupportedOperationException(); }
    }

    private static double median(double[] values) { Arrays.sort(values); return values[values.length / 2]; }
    private static void emit(BufferedWriter csv, String line) throws Exception {
        System.out.println(line);
        if (csv != null) {
            csv.write(line);
            csv.newLine();
            csv.flush();
        }
    }
    private static void verifySource() throws Exception {
        String expected = System.getProperty("leavesFireBench.baselineJar");
        if (expected == null) {
            return;
        }
        Path baseline = Path.of(expected).toRealPath();
        try (JarFile jar = new JarFile(baseline.toFile())) {
            if (jar.getJarEntry("net/minecraft/world/level/block/FireBlock.class") == null) {
                throw new IllegalArgumentException("Baseline jar lacks FireBlock: " + baseline);
            }
        }
        Path actual = Path.of(FireBlock.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(baseline)) {
            throw new IllegalStateException("Expected FireBlock from " + baseline + ", loaded " + actual);
        }
    }
    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    private static Unsafe unsafe() {
        try {
            return (Unsafe)field(Unsafe.class, "theUnsafe").get(null);
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
