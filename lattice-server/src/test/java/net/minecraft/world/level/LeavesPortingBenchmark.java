package net.minecraft.world.level;

import com.sun.management.ThreadMXBean;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Optional;
import java.util.function.IntFunction;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagLoader;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.block.state.pattern.BlockPattern;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.dimension.end.EndDragonFight;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.shapes.CubePointRange;
import sun.misc.Unsafe;

/**
 * 直接测生产方法；原实现由独立 JVM 的前置 baseline jar 提供。
 * 每个 op 的含义写在 case 名中；生命周期 case 的 op 包括构造和固定数量操作。
 * 结果写入全局可达的环形数组，保留真实对象分配，数组写入本身也计入耗时。
 * warmup 是最少批次数；未显式设置时还保证每个 case 至少预热 750ms。
 */
public final class LeavesPortingBenchmark {
    private static final PrintStream OUTPUT = System.out;
    private static final PrintStream ERROR = System.err;
    private static final int ESCAPE_MASK = 1023;
    private static final Object[] ESCAPES = new Object[ESCAPE_MASK + 1];
    private static volatile long sink;
    private static final MobCategory[] CATEGORIES = MobCategory.values();

    private LeavesPortingBenchmark() {
    }

    @FunctionalInterface
    private interface Batch {
        long run();
    }

    private record Case(String name, int scale, IntFunction<Batch> prepare) {
    }

    private record Measurement(double ns, double cpuNs, double bytes, long checksum) {
    }

    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (Exception | Error failure) {
            // Bootstrap 会重定向 stderr 到异步日志；保留完整原始失败，不能在 JVM 退出时丢栈。
            failure.printStackTrace(ERROR);
            throw failure;
        } finally {
            org.apache.logging.log4j.LogManager.shutdown();
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length != 0) {
            throw new IllegalArgumentException("Use -DleavesBench.case/warmup/samples/rounds/output");
        }
        int warmup = positiveProperty("warmup", 20);
        int samples = positiveProperty("samples", 9);
        int rounds = positiveProperty("rounds", 100_000);
        long warmupNanos = System.getProperty("leavesBench.warmup") == null ? 750_000_000L : 0L;
        ThreadMXBean bean = measurementBean();
        printSources();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // Bootstrap 不加载数据包；独立基准 JVM 显式绑定夹具依赖的原版流体标签。
        BuiltInRegistries.FLUID.prepareTagReload(new TagLoader.LoadResult<>(Registries.FLUID, Map.of(
            FluidTags.WATER, List.of(Fluids.WATER.builtInRegistryHolder(), Fluids.FLOWING_WATER.builtInRegistryHolder()),
            FluidTags.LAVA, List.of(Fluids.LAVA.builtInRegistryHolder(), Fluids.FLOWING_LAVA.builtInRegistryHolder())
        ))).apply();
        List<Case> cases = new ArrayList<>();
        attributeCases(cases);
        mobCountCases(cases);
        explosionCases(cases);
        classMapCases(cases);
        cubeCases(cases);
        enderCases(cases);
        dragonCases(cases);
        String filter = System.getProperty("leavesBench.case", "all");
        List<Case> selected = cases.stream().filter(test -> selected(test.name(), filter)).toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("No cases match leavesBench.case=" + filter);
        }
        ERROR.printf(Locale.ROOT, "LEAVES_CONFIG warmup_batches=%d default_min_warmup_ms=%d samples=%d rounds=%d cases=%d%n",
            warmup, warmupNanos / 1_000_000, samples, rounds, selected.size());
        ERROR.println("LEAVES_LIMITS isolated microbenchmarks; preparation excluded; escape-array stores included; no server workload weighting");
        ERROR.println("LEAVES_LIMITS ender uses real Level/ServerChunkCache/LevelChunk lookups; unavailable loaded API is simulated, no chunk loading or I/O");
        ERROR.println("LEAVES_LIMITS dragon replays only the EndDragonFight descending-Y loop; real BlockPattern plus JDK Proxy LevelReader costs, no 17x17 chunk scan");
        String output = System.getProperty("leavesBench.output");
        // 拒绝覆盖既有输出，避免误写时丢失其他运行的证据。
        try (BufferedWriter csv = output == null ? null : Files.newBufferedWriter(Path.of(output), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            write(csv, "case,sample,ns_op,cpu_ns_op,bytes_op,checksum");
            for (Case test : selected) {
                benchmark(bean, test, Math.max(1, rounds / test.scale()), warmup, warmupNanos, samples, csv);
            }
        }
        ERROR.println("LEAVES_SINK " + sink);
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is required for allocation measurement");
        }
        if (!bean.isThreadAllocatedMemorySupported() || !bean.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread allocation and current-thread CPU measurements must both be supported");
        }
        bean.setThreadAllocatedMemoryEnabled(true);
        bean.setThreadCpuTimeEnabled(true);
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled()
            || bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) < 0 || bean.getCurrentThreadCpuTime() < 0) {
            throw new IllegalStateException("Thread allocation or CPU measurement could not be enabled");
        }
        return bean;
    }

    private static void printSources() throws Exception {
        String baseline = System.getProperty("leavesBench.baselineJar");
        Path expected = baseline == null ? null : Path.of(baseline).toRealPath();
        for (Class<?> type : List.of(AttributeMap.class, LocalMobCapCalculator.MobCounts.class,
            EntityBasedExplosionDamageCalculator.class, ClassInstanceMultiMap.class, CubePointRange.class,
            EnderMan.class, BlockPattern.class, EndDragonFight.class)) {
            var location = type.getProtectionDomain().getCodeSource().getLocation();
            ERROR.println("LEAVES_SOURCE " + type.getName() + " " + location);
            if (expected != null && !expected.equals(Path.of(location.toURI()).toRealPath())) {
                throw new IllegalStateException("Baseline class not loaded from " + expected + ": " + type.getName());
            }
        }
    }

    private static int positiveProperty(String key, int fallback) {
        int value = Integer.parseInt(System.getProperty("leavesBench." + key, Integer.toString(fallback)));
        if (value <= 0) {
            throw new IllegalArgumentException("leavesBench." + key + " must be positive");
        }
        return value;
    }

    private static boolean selected(String name, String filter) {
        for (String prefix : filter.split(",")) {
            if (prefix.equals("all") || name.startsWith(prefix.trim())) {
                return true;
            }
        }
        return false;
    }

    private static void benchmark(ThreadMXBean bean, Case test, int operations, int warmup, long warmupNanos,
                                  int samples, BufferedWriter csv) throws IOException {
        long warmupStart = System.nanoTime();
        int warmed = 0;
        do {
            sink = test.prepare().apply(operations).run();
            warmed++;
        } while (warmed < warmup || System.nanoTime() - warmupStart < warmupNanos);
        ERROR.printf(Locale.ROOT, "LEAVES_CASE %s operations=%d warmup_batches=%d%n", test.name(), operations, warmed);
        double[] ns = new double[samples];
        double[] cpu = new double[samples];
        double[] bytes = new double[samples];
        Long expectedChecksum = null;
        for (int sample = 0; sample < samples; sample++) {
            Batch batch = test.prepare().apply(operations);
            Measurement result = measure(bean, batch, operations);
            if (expectedChecksum != null && expectedChecksum.longValue() != result.checksum()) {
                throw new IllegalStateException("Unstable checksum for " + test.name() + ": " + expectedChecksum + " != " + result.checksum());
            }
            expectedChecksum = result.checksum();
            ns[sample] = result.ns();
            cpu[sample] = result.cpuNs();
            bytes[sample] = result.bytes();
            write(csv, row(test.name(), Integer.toString(sample), result));
            if (batch instanceof PortalBatch portal) {
                ERROR.printf(Locale.ROOT, "LEAVES_DRAGON case=%s sample=%d block_reads=%d block_reads_op=%.6f match_checksum=%d%n",
                    test.name(), sample, portal.blockReads(), portal.blockReads() / (double)operations, result.checksum());
            }
        }
        write(csv, row(test.name(), "median", new Measurement(median(ns), median(cpu), median(bytes), expectedChecksum)));
    }

    private static Measurement measure(ThreadMXBean bean, Batch batch, int operations) {
        long thread = Thread.currentThread().threadId();
        long startBytes = bean.getThreadAllocatedBytes(thread);
        long startCpu = bean.getCurrentThreadCpuTime();
        long start = System.nanoTime();
        long checksum = batch.run();
        long elapsed = System.nanoTime() - start;
        long cpu = bean.getCurrentThreadCpuTime() - startCpu;
        long bytes = bean.getThreadAllocatedBytes(thread) - startBytes;
        sink = checksum;
        if (elapsed <= 0 || cpu < 0 || bytes < 0) {
            throw new IllegalStateException("Invalid measurement: elapsed=" + elapsed + " cpu=" + cpu + " bytes=" + bytes);
        }
        return new Measurement(elapsed / (double)operations, cpu / (double)operations, bytes / (double)operations, checksum);
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return (sorted.length & 1) == 0 ? (sorted[middle - 1] + sorted[middle]) / 2.0 : sorted[middle];
    }

    private static String row(String name, String sample, Measurement value) {
        return String.format(Locale.ROOT, "%s,%s,%.6f,%.6f,%.6f,%d", name, sample,
            value.ns(), value.cpuNs(), value.bytes(), value.checksum());
    }

    private static void write(BufferedWriter csv, String line) throws IOException {
        OUTPUT.println(line);
        if (csv != null) {
            csv.write(line);
            csv.newLine();
            csv.flush();
        }
    }

    private static void attributeCases(List<Case> cases) {
        List<Holder<Attribute>> supported = List.of(Attributes.MAX_HEALTH, Attributes.MOVEMENT_SPEED,
            Attributes.FOLLOW_RANGE, Attributes.ATTACK_DAMAGE);
        AttributeSupplier.Builder builder = AttributeSupplier.builder();
        supported.forEach(builder::add);
        AttributeSupplier supplier = builder.build();
        cases.add(new Case("attribute/ctor-only", 1, operations -> () -> {
            long sum = 0;
            for (int i = 0; i < operations; i++) {
                AttributeMap map = new AttributeMap(supplier);
                ESCAPES[i & ESCAPE_MASK] = map;
                sum += map.getAttributesToUpdate().size();
            }
            return sum;
        }));
        cases.add(new Case("attribute/cached-hit", 1, operations -> {
            AttributeMap[] maps = new AttributeMap[256];
            for (int i = 0; i < maps.length; i++) {
                maps[i] = new AttributeMap(supplier);
                supported.forEach(maps[i]::getInstance);
            }
            return () -> {
                long sum = 0;
                for (int i = 0; i < operations; i++) {
                    AttributeInstance instance = maps[i & 255].getInstance(supported.get((i >>> 8) & 3));
                    ESCAPES[i & ESCAPE_MASK] = instance;
                    sum += Double.doubleToRawLongBits(instance.getBaseValue());
                }
                return sum;
            };
        }));
        cases.add(new Case("attribute/unsupported-absent", 1, operations -> {
            AttributeMap map = new AttributeMap(supplier);
            if (map.getInstance(Attributes.ARMOR) != null) {
                throw new IllegalStateException("Unsupported attribute fixture unexpectedly exists");
            }
            return () -> {
                long sum = 0;
                for (int i = 0; i < operations; i++) {
                    AttributeInstance instance = map.getInstance(Attributes.ARMOR);
                    ESCAPES[i & ESCAPE_MASK] = instance;
                    sum += instance == null ? 1 : 0;
                }
                return sum;
            };
        }));
        for (int count : new int[] {1, 4}) {
            cases.add(new Case("attribute/first-miss-lifecycle/attributes-" + count, count, operations -> () -> {
                long sum = 0;
                for (int i = 0; i < operations; i++) {
                    AttributeMap map = new AttributeMap(supplier);
                    ESCAPES[i & ESCAPE_MASK] = map;
                    for (int attribute = 0; attribute < count; attribute++) {
                        AttributeInstance instance = map.getInstance(supported.get(attribute));
                        sum += Double.doubleToRawLongBits(instance.getBaseValue());
                    }
                    sum += map.getAttributesToUpdate().size();
                }
                return sum;
            }));
        }
    }

    private static void mobCountCases(List<Case> cases) {
        cases.add(new Case("mob-counts/ctor-only", 1, operations -> () -> {
            for (int i = 0; i < operations; i++) {
                ESCAPES[i & ESCAPE_MASK] = new LocalMobCapCalculator.MobCounts();
            }
            return operations;
        }));
        for (int count : new int[] {1, 10, 70, 128, 256}) {
            int[] counts = new int[CATEGORIES.length];
            counts[MobCategory.MONSTER.ordinal()] = count;
            addMobLifecycle(cases, "one-category/count-" + count, counts);
        }
        int[] naturalCaps = Arrays.stream(CATEGORIES).mapToInt(category -> Math.max(0, category.getMaxInstancesPerChunk())).toArray();
        addMobLifecycle(cases, "all-categories/natural-caps-0-to-70", naturalCaps);
        int[] aboveBoxCache = new int[CATEGORIES.length];
        Arrays.fill(aboveBoxCache, 256);
        addMobLifecycle(cases, "all-categories/count-256", aboveBoxCache);
        for (int count : new int[] {0, 1, 5, 10, 15, 20, 69, 70, 127, 128, 256}) {
            cases.add(new Case("mob-counts/can-spawn/fixed-count-" + count, 1, operations -> {
                LocalMobCapCalculator.MobCounts counts = new LocalMobCapCalculator.MobCounts();
                for (MobCategory category : CATEGORIES) {
                    for (int i = 0; i < count; i++) {
                        counts.add(category);
                    }
                }
                ESCAPES[0] = counts;
                return () -> {
                    long sum = 0;
                    for (int i = 0; i < operations; i++) {
                        sum += counts.canSpawn(CATEGORIES[i % CATEGORIES.length]) ? 1 : 0;
                    }
                    return sum;
                };
            }));
        }
    }

    private static void addMobLifecycle(List<Case> cases, String name, int[] targetCounts) {
        int additions = Arrays.stream(targetCounts).sum();
        cases.add(new Case("mob-counts/lifecycle/" + name, Math.max(1, additions / 4), operations -> () -> {
            long sum = 0;
            for (int i = 0; i < operations; i++) {
                LocalMobCapCalculator.MobCounts counts = new LocalMobCapCalculator.MobCounts();
                ESCAPES[i & ESCAPE_MASK] = counts;
                for (int category = 0; category < CATEGORIES.length; category++) {
                    for (int add = 0; add < targetCounts[category]; add++) {
                        counts.add(CATEGORIES[category]);
                    }
                    sum += counts.canSpawn(CATEGORIES[category]) ? 1 : 0;
                }
            }
            return sum;
        }));
    }

    private static void explosionCases(List<Case> cases) throws ReflectiveOperationException {
        FluidState empty = Fluids.EMPTY.defaultFluidState();
        addExplosion(cases, "empty", 0.0F, new BlockState[] {Blocks.AIR.defaultBlockState()}, new FluidState[] {empty});
        addExplosion(cases, "identity/block", 0.0F, new BlockState[] {Blocks.STONE.defaultBlockState()}, new FluidState[] {empty});
        addExplosion(cases, "identity/fluid", 0.0F, new BlockState[] {Blocks.AIR.defaultBlockState()},
            new FluidState[] {Fluids.WATER.defaultFluidState()});
        addExplosion(cases, "changed/block", 1.25F, new BlockState[] {Blocks.STONE.defaultBlockState()}, new FluidState[] {empty});
        addExplosion(cases, "changed/fluid", 1.25F, new BlockState[] {Blocks.AIR.defaultBlockState()},
            new FluidState[] {Fluids.WATER.defaultFluidState()});
        addExplosion(cases, "mixed-identity", 0.0F,
            new BlockState[] {Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState(), Blocks.OBSIDIAN.defaultBlockState()},
            new FluidState[] {empty, empty, Fluids.WATER.defaultFluidState(), Fluids.LAVA.defaultFluidState()});
    }

    private static void addExplosion(List<Case> cases, String name, float addition, BlockState[] blocks, FluidState[] fluids)
        throws ReflectiveOperationException {
        // Entity 构造需要世界；只覆盖无世界依赖的 resistance 回调，其余状态不被被测路径读取。
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        ResistanceEntity source = (ResistanceEntity)((Unsafe)field.get(null)).allocateInstance(ResistanceEntity.class);
        source.addition = addition;
        EntityBasedExplosionDamageCalculator calculator = new EntityBasedExplosionDamageCalculator(source);
        ExplosionDamageCalculator parent = new ExplosionDamageCalculator();
        for (int i = 0; i < blocks.length; i++) {
            Optional<Float> original = parent.getBlockExplosionResistance(null, null, BlockPos.ZERO, blocks[i], fluids[i]);
            Optional<Float> actual = calculator.getBlockExplosionResistance(null, null, BlockPos.ZERO, blocks[i], fluids[i]);
            if (original.isPresent() != actual.isPresent()
                || original.isPresent() && Float.floatToRawIntBits(original.get() + addition) != Float.floatToRawIntBits(actual.get())) {
                throw new IllegalStateException("Invalid explosion fixture: " + name);
            }
        }
        cases.add(new Case("explosion/" + name, 1, operations -> () -> {
            long sum = 0;
            for (int i = 0; i < operations; i++) {
                int index = i % blocks.length;
                Optional<Float> result = calculator.getBlockExplosionResistance(null, null, BlockPos.ZERO, blocks[index], fluids[index]);
                ESCAPES[i & ESCAPE_MASK] = result;
                sum += result.isPresent() ? Integer.toUnsignedLong(Float.floatToRawIntBits(result.get())) : 0x1_0000_0000L;
            }
            return sum;
        }));
    }

    private static final class ResistanceEntity extends Entity {
        private float addition;

        private ResistanceEntity() {
            super(EntityType.PIG, null);
        }

        @Override
        public float getBlockExplosionResistance(Explosion explosion, BlockGetter level, BlockPos pos,
                                                 BlockState state, FluidState fluid, float resistance) {
            return resistance + this.addition;
        }

        @Override protected void defineSynchedData(SynchedEntityData.Builder builder) { }
        @Override public boolean hurtServer(ServerLevel level, DamageSource source, float amount) { return false; }
        @Override protected void readAdditionalSaveData(ValueInput input) { }
        @Override protected void addAdditionalSaveData(ValueOutput output) { }
    }

    private interface Element {
    }

    private record MatchingElement(int value) implements Element {
    }

    private record OtherElement(int value) implements Element {
    }

    private static ClassInstanceMultiMap<Element> classMap(Element[] elements) {
        ClassInstanceMultiMap<Element> map = new ClassInstanceMultiMap<>(Element.class);
        for (Element element : elements) {
            map.add(element);
        }
        return map;
    }

    private static void classMapCases(List<Case> cases) {
        for (int size : new int[] {0, 8, 64, 512}) {
            Element[] elements = new Element[size];
            for (int i = 0; i < size; i++) {
                elements[i] = (i & 1) == 0 ? new MatchingElement(i) : new OtherElement(i);
            }
            cases.add(new Case("class-map/cache-hit/elements-" + size, 1, operations -> {
                ClassInstanceMultiMap<Element> map = classMap(elements);
                Collection<MatchingElement> cached = map.find(MatchingElement.class);
                if (cached.size() != size / 2) {
                    throw new IllegalStateException("Invalid matching-element count");
                }
                ESCAPES[0] = cached;
                return () -> {
                    long sum = 0;
                    for (int i = 0; i < operations; i++) {
                        Collection<MatchingElement> snapshot = map.find(MatchingElement.class);
                        ESCAPES[i & ESCAPE_MASK] = snapshot;
                        sum += snapshot.size();
                    }
                    return sum;
                };
            }));
            cases.add(new Case("class-map/cache-miss/elements-" + size, Math.max(1, size / 8), operations -> {
                // 每次 find 使用独立的真实 map，准备阶段不计时，计时期间不会将 miss 变成 hit。
                @SuppressWarnings("unchecked")
                ClassInstanceMultiMap<Element>[] maps = (ClassInstanceMultiMap<Element>[])new ClassInstanceMultiMap<?>[operations];
                for (int i = 0; i < maps.length; i++) {
                    maps[i] = classMap(elements);
                }
                return () -> {
                    long sum = 0;
                    for (int i = 0; i < operations; i++) {
                        Collection<MatchingElement> snapshot = maps[i].find(MatchingElement.class);
                        ESCAPES[i & ESCAPE_MASK] = snapshot;
                        sum += snapshot.size();
                    }
                    return sum;
                };
            }));
        }
        for (int size : new int[] {8, 64, 512}) {
            for (int percent : new int[] {0, 100}) {
                addClassMapMatchDomain(cases, size, percent);
            }
        }
    }

    private static void addClassMapMatchDomain(List<Case> cases, int size, int percent) {
        Element[] elements = new Element[size];
        for (int i = 0; i < size; i++) {
            elements[i] = percent == 100 ? new MatchingElement(i) : new OtherElement(i);
        }
        int expectedMatches = size * percent / 100;
        String domain = "/elements-" + size + "/match-percent-" + percent;
        cases.add(new Case("class-map/cache-hit" + domain, 1, operations -> {
            ClassInstanceMultiMap<Element> map = classMap(elements);
            Collection<MatchingElement> cached = map.find(MatchingElement.class);
            if (cached.size() != expectedMatches) {
                throw new IllegalStateException("Invalid matching-element count for " + domain);
            }
            ESCAPES[0] = cached;
            return () -> {
                long sum = 0;
                for (int i = 0; i < operations; i++) {
                    Collection<MatchingElement> snapshot = map.find(MatchingElement.class);
                    ESCAPES[i & ESCAPE_MASK] = snapshot;
                    sum += snapshot.size();
                }
                return sum;
            };
        }));
        cases.add(new Case("class-map/cache-miss" + domain, Math.max(1, size / 8), operations -> {
            // 每次冷查询使用独立 map，保持 0%／100% 匹配域的缓存未命中条件。
            @SuppressWarnings("unchecked")
            ClassInstanceMultiMap<Element>[] maps = (ClassInstanceMultiMap<Element>[])new ClassInstanceMultiMap<?>[operations];
            for (int i = 0; i < maps.length; i++) {
                maps[i] = classMap(elements);
            }
            return () -> {
                long sum = 0;
                for (int i = 0; i < operations; i++) {
                    Collection<MatchingElement> snapshot = maps[i].find(MatchingElement.class);
                    ESCAPES[i & ESCAPE_MASK] = snapshot;
                    sum += snapshot.size();
                }
                return sum;
            };
        }));
    }

    private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe)field.get(null)).allocateInstance(type));
    }

    private static void setField(Class<?> owner, String name, Object receiver, Object value) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(receiver, value);
    }

    private static RuntimeException invocationFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            return runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        return new IllegalStateException("Production MethodHandle invocation failed", failure);
    }

    private static void enderCases(List<Case> cases) throws ReflectiveOperationException {
        MethodHandle teleport = MethodHandles.privateLookupIn(EnderMan.class, MethodHandles.lookup())
            .findVirtual(EnderMan.class, "teleport", MethodType.methodType(boolean.class, double.class, double.class, double.class));
        for (int depth : new int[] {1, 16, 64}) {
            for (String mode : List.of("loaded", "unavailable-loaded-api", "capture")) {
                EnderFixture fixture = new EnderFixture(!mode.equals("unavailable-loaded-api"), mode.equals("capture"), true);
                addEnder(cases, mode + "/depth-" + depth, teleport, fixture, depth, "normal");
            }
            addEnder(cases, "no-solid/depth-" + depth, teleport, new EnderFixture(true, false, false), depth, "no-solid");
        }
        addEnder(cases, "outside/above-build-height", teleport, new EnderFixture(true, false, true), 320, "above");
        addEnder(cases, "outside/below-build-height", teleport, new EnderFixture(true, false, true), 1, "below");
        addEnder(cases, "outside/horizontal", teleport, new EnderFixture(true, false, true), 64, "horizontal");
    }

    private static void addEnder(List<Case> cases, String name, MethodHandle teleport, EnderFixture fixture, int depth, String coordinates) {
        double[] xs = new double[16];
        double[] ys = new double[16];
        double[] zs = new double[16];
        for (int column = 0; column < xs.length; column++) {
            xs[column] = fixture.xs[column] + 0.75;
            zs[column] = fixture.zs[column] + 0.25;
            ys[column] = switch (coordinates) {
                case "no-solid" -> -64 + depth;
                case "above" -> 322 + (column & 3);
                case "below" -> -65 - (column & 3);
                default -> fixture.floors[column] + depth + 0.5;
            };
            if (coordinates.equals("horizontal")) {
                xs[column] = ((long)ChunkPos.MAX_COORDINATE_VALUE + 1) * 16 + column;
                ys[column] = -64 + depth;
            }
            if (invokeTeleport(teleport, fixture.entity, xs[column], ys[column], zs[column])) {
                throw new IllegalStateException("Teleport fixture unexpectedly succeeded: " + name);
            }
        }
        cases.add(new Case("ender/" + name, Math.max(1, depth / 4), operations -> () -> {
            long sum = 0;
            for (int i = 0; i < operations; i++) {
                int column = i & 15;
                boolean moved = invokeTeleport(teleport, fixture.entity, xs[column], ys[column], zs[column]);
                sum = sum * 31 + Double.doubleToRawLongBits(ys[column]) + column + (moved ? 1 : 0);
            }
            return sum;
        }));
    }

    private static boolean invokeTeleport(MethodHandle teleport, EnderMan entity, double x, double y, double z) {
        try {
            return (boolean)teleport.invokeExact(entity, x, y, z);
        } catch (Throwable failure) {
            throw invocationFailure(failure);
        }
    }

    private static final class TeleportEntity extends EnderMan {
        private TeleportEntity() {
            super(EntityType.ENDERMAN, null);
        }

        @Override
        public boolean randomTeleport(double x, double y, double z, boolean broadcast) {
            throw new AssertionError("Benchmark fixture must stop before randomTeleport");
        }
    }

    private static final class FixedChunkSource extends ServerChunkCache {
        private boolean loaded;

        private FixedChunkSource() {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
        }

        @Override
        public LevelChunk getChunkAtIfLoadedImmediately(int x, int z) {
            // 只模拟 loaded API 不可用；普通 FULL 查询始终执行生产 fullChunks 哈希表路径。
            return this.loaded ? super.getChunkAtIfLoadedImmediately(x, z) : null;
        }
    }

    private static final class EnderFixture {
        private final EnderMan entity;
        private final int[] xs = new int[16];
        private final int[] zs = new int[16];
        private final int[] floors = new int[16];

        private EnderFixture(boolean loaded, boolean capture, boolean solid) throws ReflectiveOperationException {
            ServerLevel level = allocate(ServerLevel.class);
            setField(Level.class, "minY", level, -64);
            setField(Level.class, "height", level, 384);
            setField(Level.class, "maxY", level, 319);
            setField(Level.class, "minSectionY", level, -4);
            setField(Level.class, "maxSectionY", level, 19);
            setField(Level.class, "sectionsCount", level, 24);
            level.captureTreeGeneration = capture;
            level.capturedBlockStates = new LinkedHashMap<>();

            LevelChunk chunk = allocate(LevelChunk.class);
            LevelHeightAccessor heights = LevelHeightAccessor.create(-64, 384);
            setField(ChunkAccess.class, "levelHeightAccessor", chunk, heights);
            setField(ChunkAccess.class, "minSection", chunk, -4);
            setField(ChunkAccess.class, "maxSection", chunk, 19);
            setField(LevelChunk.class, "level", chunk, level);
            LevelChunkSection[] sections = new LevelChunkSection[24];
            Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            for (int i = 0; i < sections.length; i++) {
                // 该路径只读取 block states；biome 容器不被生产 getBlockState 访问。
                sections[i] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy, null), null);
            }
            BlockState support = Blocks.OAK_LEAVES.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
            if (!support.blocksMotion() || !support.getFluidState().is(FluidTags.WATER)) {
                throw new IllegalStateException("Waterlogged support must block motion and contain water");
            }
            for (int column = 0; column < this.xs.length; column++) {
                this.xs[column] = 1 + (column & 3) * 3;
                this.zs[column] = 1 + (column >>> 2) * 3;
                this.floors[column] = 32 + (column & 3) * 2;
                if (solid) {
                    int y = this.floors[column];
                    sections[(y >> 4) + 4].setBlockState(this.xs[column], y & 15, this.zs[column], support);
                }
            }
            setField(ChunkAccess.class, "sections", chunk, sections);
            FixedChunkSource source = allocate(FixedChunkSource.class);
            source.loaded = loaded;
            setField(ServerChunkCache.class, "level", source, level);
            setField(ServerChunkCache.class, "mainThread", source, Thread.currentThread());
            setField(ServerChunkCache.class, "fullChunks", source,
                new ca.spottedleaf.concurrentutil.map.ConcurrentLong2ReferenceChainedHashTable<LevelChunk>());
            source.moonrise$setFullChunk(0, 0, chunk);
            setField(ServerLevel.class, "chunkSource", level, source);
            // 显式核对真实 FULL provider 查询，防止未初始化缓存的廉价路径混入计时。
            if (source.getChunk(0, 0, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true) != chunk
                || source.getChunkAtIfLoadedImmediately(0, 0) != (loaded ? chunk : null)) {
                throw new IllegalStateException("Fixed production chunk-provider lookup was not initialized");
            }
            this.entity = allocate(TeleportEntity.class);
            this.entity.setLevel(level);
            for (int column = 0; column < this.xs.length; column++) {
                BlockState state = level.getBlockState(new BlockPos(this.xs[column], this.floors[column], this.zs[column]));
                if (state != (solid ? support : Blocks.AIR.defaultBlockState())) {
                    throw new IllegalStateException("Real Level/LevelChunk block-state fixture is inconsistent");
                }
            }
        }
    }

    private static void dragonCases(List<Case> cases) throws ReflectiveOperationException {
        // 模式直接来自真实 EndDragonFight 构造，基准不维护第二份 pattern 或候选扫描算法。
        EndDragonFight.Data data = new EndDragonFight.Data(true, true, true, false,
            Optional.empty(), Optional.empty(), Optional.of(List.of()));
        EndDragonFight fight = new EndDragonFight(allocate(ServerLevel.class), 0L, data, BlockPos.ZERO);
        Field field = EndDragonFight.class.getDeclaredField("exitPortalPattern");
        field.setAccessible(true);
        BlockPattern pattern = (BlockPattern)field.get(fight);
        MethodHandle fullFind = MethodHandles.publicLookup().findVirtual(BlockPattern.class, "find",
            MethodType.methodType(BlockPattern.BlockPatternMatch.class, LevelReader.class, BlockPos.class));
        MethodHandle fullHandle = MethodHandles.dropArguments(fullFind, 3, boolean.class);
        MethodHandle partialHandle;
        if (System.getProperty("leavesBench.baselineJar") != null) {
            // printSources 已逐个核对 jar 来源；只有明确指定且核对成功的 baseline 才调用二参 find。
            partialHandle = fullHandle;
        } else {
            // candidate 缺少新签名必须失败，不能通过探测失败静默改测旧算法。
            partialHandle = MethodHandles.publicLookup().findVirtual(BlockPattern.class, "find",
                MethodType.methodType(BlockPattern.BlockPatternMatch.class, LevelReader.class, BlockPos.class, boolean.class));
        }
        for (int height : new int[] {8, 64}) {
            for (String placement : List.of("no-portal", "portal-near-bottom", "portal-near-top")) {
                PortalFixture[] fixtures = new PortalFixture[4];
                for (int i = 0; i < fixtures.length; i++) {
                    fixtures[i] = new PortalFixture(pattern, new BlockPos(19 * i - 17, 0, 13 * i - 11), -64 + 16 * i, height);
                    if (!placement.equals("no-portal")) {
                        int anchorY = fixtures[i].minimumY + (placement.equals("portal-near-bottom") ? 6 : height - 1);
                        fixtures[i].placePortal(new BlockPos(fixtures[i].origin.getX() + 1, anchorY, fixtures[i].origin.getZ() + 1));
                    }
                    BlockPattern.BlockPatternMatch expected = scanPortal(pattern, fixtures[i], fullHandle, fullHandle);
                    BlockPattern.BlockPatternMatch actual = scanPortal(pattern, fixtures[i], fullHandle, partialHandle);
                    if ((expected != null) == placement.equals("no-portal") || matchSignature(expected) != matchSignature(actual)) {
                        throw new IllegalStateException("Portal scan fixture or production result disagrees: " + placement + "/height-" + height);
                    }
                }
                cases.add(new Case("dragon/" + placement + "/height-" + height, height * 256,
                    operations -> new PortalBatch(pattern, fixtures, fullHandle, partialHandle, operations)));
            }
        }
    }

    private static BlockPattern.BlockPatternMatch invokeFind(MethodHandle find, BlockPattern pattern,
                                                              LevelReader level, BlockPos pos, boolean partial) {
        try {
            return (BlockPattern.BlockPatternMatch)find.invokeExact(pattern, level, pos, partial);
        } catch (Throwable failure) {
            throw invocationFailure(failure);
        }
    }

    private static BlockPattern.BlockPatternMatch scanPortal(BlockPattern pattern, PortalFixture fixture,
                                                             MethodHandle fullHandle, MethodHandle partialHandle) {
        // 仅重放 EndDragonFight 的逐 Y 调用顺序；find 的完整／局部扫描均由生产 BlockPattern 实现。
        for (int y = fixture.topY; y >= fixture.minimumY; y--) {
            BlockPattern.BlockPatternMatch match = invokeFind(y == fixture.topY ? fullHandle : partialHandle, pattern, fixture.level,
                new BlockPos(fixture.origin.getX(), y, fixture.origin.getZ()), y != fixture.topY);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private static long matchSignature(BlockPattern.BlockPatternMatch match) {
        if (match == null) {
            return 0x4E4F5F504F525441L;
        }
        BlockPos anchor = match.getFrontTopLeft();
        BlockPos center = match.getBlock(3, 3, 3).getPos();
        long value = anchor.asLong();
        value = value * 31 + match.getForwards().ordinal();
        value = value * 31 + match.getUp().ordinal();
        return value * 31 + center.asLong();
    }

    private static final class PortalBatch implements Batch {
        private final BlockPattern pattern;
        private final PortalFixture[] fixtures;
        private final MethodHandle fullHandle;
        private final MethodHandle partialHandle;
        private final int operations;

        private PortalBatch(BlockPattern pattern, PortalFixture[] fixtures,
                            MethodHandle fullHandle, MethodHandle partialHandle, int operations) {
            this.pattern = pattern;
            this.fixtures = fixtures;
            this.fullHandle = fullHandle;
            this.partialHandle = partialHandle;
            this.operations = operations;
        }

        @Override
        public long run() {
            for (PortalFixture fixture : this.fixtures) {
                fixture.reads = 0;
            }
            long sum = 0;
            for (int i = 0; i < this.operations; i++) {
                BlockPattern.BlockPatternMatch match = scanPortal(this.pattern, this.fixtures[i & 3], this.fullHandle, this.partialHandle);
                ESCAPES[i & ESCAPE_MASK] = match;
                sum = sum * 31 + matchSignature(match);
            }
            return sum;
        }

        private long blockReads() {
            long count = 0;
            for (PortalFixture fixture : this.fixtures) {
                count += fixture.reads;
            }
            return count;
        }
    }

    private static final class PortalFixture {
        private static final int WIDTH = 32;
        private final BlockPattern pattern;
        private final BlockPos origin;
        private final int minimumY;
        private final int topY;
        private final int storageHeight;
        private final BlockState[] blocks;
        private final LevelReader level;
        private long reads;

        private PortalFixture(BlockPattern pattern, BlockPos origin, int minimumY, int height) {
            this.pattern = pattern;
            this.origin = origin;
            this.minimumY = minimumY;
            this.topY = minimumY + height - 1;
            this.storageHeight = height + 16;
            this.blocks = new BlockState[WIDTH * WIDTH * this.storageHeight];
            Arrays.fill(this.blocks, Blocks.AIR.defaultBlockState());
            this.level = (LevelReader)Proxy.newProxyInstance(LevelReader.class.getClassLoader(), new Class<?>[] {LevelReader.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "hasChunkAt", "hasChunk" -> true;
                    case "getBlockState" -> {
                        this.reads++;
                        yield state((BlockPos)arguments[0]);
                    }
                    case "getBlockEntity" -> null;
                    case "getMinY" -> this.minimumY;
                    case "getHeight" -> 384;
                    case "getMaxY" -> this.minimumY + 383;
                    case "isClientSide" -> false;
                    case "toString" -> "FixedPortalLevelReader";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> throw new UnsupportedOperationException("Unexpected production LevelReader access: " + method);
                });
        }

        private int index(BlockPos pos) {
            int x = pos.getX() - this.origin.getX() + 16;
            int z = pos.getZ() - this.origin.getZ() + 16;
            int y = pos.getY() - this.minimumY;
            return x < 0 || x >= WIDTH || z < 0 || z >= WIDTH || y < 0 || y >= this.storageHeight
                ? -1 : (y * WIDTH + z) * WIDTH + x;
        }

        private BlockState state(BlockPos pos) {
            if (pos.getY() < this.minimumY || pos.getY() >= this.minimumY + 384) {
                return Blocks.VOID_AIR.defaultBlockState();
            }
            int index = index(pos);
            return index < 0 ? Blocks.AIR.defaultBlockState() : this.blocks[index];
        }

        private void placePortal(BlockPos anchor) {
            BlockPattern.BlockPatternMatch coordinates = new BlockPattern.BlockPatternMatch(anchor, Direction.NORTH, Direction.UP,
                BlockPattern.createLevelCache(this.level, false), this.pattern.getWidth(), this.pattern.getHeight(), this.pattern.getDepth());
            BlockInWorld emptyBlock = new BlockInWorld(this.level,
                new BlockPos(this.origin.getX() - 16, this.minimumY, this.origin.getZ() - 16), false);
            // 只生成满足真实 pattern 的固定输入：空格谓词接受 AIR，床岩谓词拒绝 AIR。
            for (int z = 0; z < this.pattern.getDepth(); z++) {
                for (int y = 0; y < this.pattern.getHeight(); y++) {
                    for (int x = 0; x < this.pattern.getWidth(); x++) {
                        if (!this.pattern.getPattern()[z][y][x].test(emptyBlock)) {
                            BlockPos pos = coordinates.getBlock(x, y, z).getPos();
                            int index = index(pos);
                            if (index < 0) {
                                throw new IllegalStateException("Portal pattern extends outside fixed block-state storage: " + pos);
                            }
                            this.blocks[index] = Blocks.BEDROCK.defaultBlockState();
                        }
                    }
                }
            }
        }
    }

    private static void cubeCases(List<Case> cases) {
        for (int parts : new int[] {1, 2, 4, 8, 16, 3, 7, 10, 1_000_000_007, Integer.MAX_VALUE}) {
            addCubeCases(cases, Integer.toString(parts), new int[] {parts});
        }
        addCubeCases(cases, "mixed", new int[] {1, 3, 2, 7, 4, 10, 8, 1_000_000_007, 16, Integer.MAX_VALUE});
    }

    private static void addCubeCases(List<Case> cases, String name, int[] parts) {
        cases.add(new Case("cube/ctor-only/parts-" + name, 1, operations -> () -> {
            long sum = 0;
            for (int i = 0; i < operations; i++) {
                CubePointRange range = new CubePointRange(parts[i % parts.length]);
                ESCAPES[i & ESCAPE_MASK] = range;
                sum += range.size();
            }
            return sum;
        }));
        cases.add(new Case("cube/ctor-get/mixed-values/parts-" + name, 1, operations -> () -> {
            long sum = 0;
            for (int i = 0; i < operations; i++) {
                int divisions = parts[i % parts.length];
                CubePointRange range = new CubePointRange(divisions);
                ESCAPES[i & ESCAPE_MASK] = range;
                int value = switch ((i / parts.length) & 3) {
                    case 0 -> 0;
                    case 1 -> divisions / 2;
                    case 2 -> -17;
                    default -> Integer.MIN_VALUE;
                };
                sum += Double.doubleToRawLongBits(range.getDouble(value));
            }
            return sum;
        }));
        for (boolean outside : new boolean[] {false, true}) {
            cases.add(new Case("cube/hot-get/" + (outside ? "outside" : "normal") + "/parts-" + name, 1, operations -> {
                CubePointRange[] ranges = new CubePointRange[parts.length];
                int[][] values = new int[parts.length][];
                for (int i = 0; i < parts.length; i++) {
                    ranges[i] = new CubePointRange(parts[i]);
                    // 当前生产 getDouble 不检查边界；正负极值也必须保留原算术语义。
                    values[i] = outside ? new int[] {-1, -17, Integer.MIN_VALUE, Integer.MAX_VALUE}
                        : new int[] {0, 1, parts[i] / 2, parts[i]};
                }
                return () -> {
                    long sum = 0;
                    for (int i = 0; i < operations; i++) {
                        int index = i % ranges.length;
                        sum += Double.doubleToRawLongBits(ranges[index].getDouble(values[index][(i / ranges.length) & 3]));
                    }
                    return sum;
                };
            }));
        }
    }
}
