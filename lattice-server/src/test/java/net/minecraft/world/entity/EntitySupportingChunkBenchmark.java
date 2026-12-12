package net.minecraft.world.entity;

import ca.spottedleaf.concurrentutil.map.ConcurrentLong2ReferenceChainedHashTable;
import ca.spottedleaf.moonrise.common.util.TickThread;
import com.sun.management.ThreadMXBean;
import java.io.PrintStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/**
 * 在独立 before/after JVM 中调用各自 runtime jar 的真实 Entity.getOnPos(float)。
 * 参数：label expectedJar warmup samples iterations；iterations 是每样本的 2000 村民遍历次数。
 * classpath 只包含一个 runtime jar、其依赖和本基准及嵌套类，不能混入其他生产 classes。
 *
 * 合成夹具不启动服务器；Unsafe 只分配接收者并填充读取所需字段。FULL 容器、
 * Level/ChunkAccess 状态读取、section/palette 和线程判断均执行生产实现。
 * 没有 chunk miss 的加载器、IO、光照、AI、插件或完整数据包，不能外推整服收益。
 * 查询计数及状态校验在计时外；计时内不使用 Mockito 或计数接收者。
 */
public final class EntitySupportingChunkBenchmark {
    private static final int VILLAGERS = 2_000;
    private static final int CHUNKS = 25;
    private static final int MIN_Y = -64;
    private static final int HEIGHT = 384;
    private static final int[] LOCAL = {0, 1, 14, 15};
    private static final int[] Y = {-64, -63, -1, 0, 15, 16, 63, 64, 318, 319};
    private static final PrintStream ERROR = System.err;
    private static final MethodHandle ON_POS = onPosHandle();
    private static volatile long sink;

    private EntitySupportingChunkBenchmark() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length != 5 || Runtime.version().feature() != 25) {
            throw new IllegalArgumentException("Java 25: label expectedJar warmup samples iterations");
        }
        Path jar = Path.of(args[1]).toRealPath();
        if (!Files.isRegularFile(jar)) {
            throw new IllegalArgumentException("expectedJar must be an isolated runtime jar: " + jar);
        }
        for (Class<?> type : List.of(Entity.class, Villager.class, BlockPos.class, BlockState.class, Blocks.class,
            Strategy.class, ChunkStatus.class, Level.class, ServerLevel.class,
            ServerChunkCache.class, ChunkAccess.class, LevelChunk.class, LevelChunkSection.class,
            PalettedContainer.class, MinecraftServer.class, DedicatedServer.class, TickThread.class)) {
            Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            check(actual.equals(jar), type.getName() + " loaded from " + actual + ", expected " + jar);
        }
        int warmup = positive(args[2]);
        int samples = positive(args[3]);
        int iterations = positive(args[4]);
        Throwable[] failure = new Throwable[1];
        // MinecraftServer.isSameThread() 委托 TickThread，普通 main 线程会漏测新快路径。
        TickThread worker = new TickThread(() -> {
            try {
                benchmark(args[0], jar, warmup, samples, iterations);
            } catch (Throwable throwable) {
                failure[0] = throwable;
            }
        }, "Server thread");
        worker.start();
        worker.join();
        if (failure[0] != null) {
            failure[0].printStackTrace(ERROR);
            throw failure[0];
        }
    }

    private static void benchmark(String label, Path jar, int warmup, int samples, int iterations) throws Throwable {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // Bootstrap 不加载数据包；只绑定夹具实际使用的两个原版方块标签。
        BuiltInRegistries.BLOCK.prepareTagReload(new TagLoader.LoadResult<>(Registries.BLOCK, Map.of(
            BlockTags.FENCES, List.of(Blocks.OAK_FENCE.builtInRegistryHolder()),
            BlockTags.WALLS, List.of(Blocks.COBBLESTONE_WALL.builtInRegistryHolder())
        ))).apply();
        check(Blocks.OAK_FENCE.defaultBlockState().is(BlockTags.FENCES), "Fence fixture tag missing");
        check(Blocks.COBBLESTONE_WALL.defaultBlockState().is(BlockTags.WALLS), "Wall fixture tag missing");
        ThreadMXBean bean = measurementBean();
        print("SUPPORT_ORIGIN label=%s jar=%s java=%s warmup=%d samples=%d iterations=%d",
            label, jar, Runtime.version(), warmup, samples, iterations);
        print("SUPPORT_FIXTURE syntheticWorld=true realFullMap=true realStatePath=true tags=fixture-only"
            + " unsafe=fixture-only timedMocks=false stateChecksum=outside-timing");

        Fixture fixture = new Fixture(false);
        for (boolean raised : new boolean[]{false, true}) {
            for (int phase = 0; phase < 2; phase++) {
                fixture.prepare(raised, phase);
                float offset = raised ? 0.5F : 0.500001F;
                String name = (raised ? "raised" : "aligned") + "-state-" + phase;
                Verification expected = fixture.verify(offset, raised, phase);
                print("SUPPORT_PARITY case=%s villagers=%d chunks=%d guardHits=%d coordinateChecksum=%d stateChecksum=%d",
                    name, VILLAGERS, CHUNKS, expected.guards, expected.coordinates, expected.states);
                measure(label, name, fixture, offset, expected, bean, warmup, samples, iterations);
                check(fixture.verify(offset, raised, phase).equals(expected), "State changed during " + name);
            }
        }
        // 单独的计数接收者只验证真实 super 调用，放在测量之后避免污染计时的接收者类型。
        audit();
    }

    private static void measure(String label, String name, Fixture fixture, float offset, Verification expected,
                                ThreadMXBean bean, int warmup, int samples, int iterations) throws Throwable {
        long checksum = expected.coordinates * iterations;
        long operations = (long) VILLAGERS * iterations;
        for (int i = 0; i < warmup; i++) {
            check(run(fixture, offset, iterations) == checksum, "Warmup coordinate mismatch in " + name);
        }
        double[] cpu = new double[samples];
        double[] bytes = new double[samples];
        for (int sample = 0; sample < samples; sample++) {
            long startBytes = bean.getCurrentThreadAllocatedBytes();
            long startCpu = bean.getCurrentThreadCpuTime();
            long observed = run(fixture, offset, iterations);
            long elapsedCpu = bean.getCurrentThreadCpuTime() - startCpu;
            long allocated = bean.getCurrentThreadAllocatedBytes() - startBytes;
            check(observed == checksum, "Sample coordinate mismatch in " + name);
            check(elapsedCpu > 0 && allocated >= 0, "Invalid counters; increase iterations");
            cpu[sample] = (double) elapsedCpu / operations;
            bytes[sample] = (double) allocated / operations;
            print("SUPPORT_SAMPLE label=%s case=%s sample=%d ops=%d cpuNsPerOp=%.3f bytesPerOp=%.4f"
                    + " coordinateChecksum=%d stateChecksum=%d guardHitsPerSweep=%d",
                label, name, sample + 1, operations, cpu[sample], bytes[sample], observed, expected.states, expected.guards);
        }
        print("SUPPORT_MEDIAN label=%s case=%s cpuNsPerOp=%.3f bytesPerOp=%.4f",
            label, name, median(cpu), median(bytes));
    }

    private static long run(Fixture fixture, float offset, int iterations) throws Throwable {
        long checksum = 0;
        for (int iteration = 0; iteration < iterations; iteration++) {
            for (int index = 0; index < VILLAGERS; index++) {
                Entity entity = fixture.entities[index];
                BlockPos result = (BlockPos) ON_POS.invokeExact(entity, offset);
                checksum += coordinate(result, index);
            }
        }
        sink = checksum;
        return checksum;
    }

    private static void audit() throws Throwable {
        Fixture fixture = new Fixture(true);
        fixture.prepare(true, 0);
        fixture.verify(0.5F, true, 0);
        CountingSource source = (CountingSource) fixture.source;
        source.reset();
        run(fixture, 0.5F, 1);
        check(source.loaded == VILLAGERS, "Expected one loaded FULL lookup per invocation");
        check(source.full == 0 || source.full == VILLAGERS, "Mixed or unexpected FULL-query route");
        check(fixture.stateReads() == VILLAGERS, "Expected exactly one real int state read per invocation");
        long fullPerOp = source.full / VILLAGERS;
        print("SUPPORT_QUERY_AUDIT timed=false loadedLookupsPerOp=1 fullQueriesPerOp=%d"
                + " totalFullLookupsPerOp=%d stateReadsPerOp=1 guardHits=%d mode=%s",
            fullPerOp, 1 + fullPerOp, VILLAGERS, fullPerOp == 0 ? "reuse" : "baseline");

        Entity entity = fixture.entities[0];
        BlockPos support = fixture.positions[0];
        BlockPos aboveSupport = support.atY(support.getY() + 1);
        fixture.level.captureTreeGeneration = true;
        auditFallback(fixture, entity, aboveSupport, 1, 1, "capture");
        fixture.level.captureTreeGeneration = false;
        entity.mainSupportingBlockPos = Optional.of(new BlockPos.MutableBlockPos(
            support.getX(), support.getY(), support.getZ()));
        auditFallback(fixture, entity, aboveSupport, 1, 1, "mutable-coordinate");
        entity.mainSupportingBlockPos = Optional.of(support);

        AuditVillager custom = fixture.allocate(AuditVillager.class);
        custom.setLevel(fixture.level);
        custom.mainSupportingBlockPos = Optional.of(support);
        field(Entity.class, custom, "position", entity.position());
        auditFallback(fixture, custom, aboveSupport, 1, 1, "entity-subclass");
        check(custom.levelReads > 0, "Entity.level override was bypassed");

        AuditLevel customLevel = fixture.allocate(AuditLevel.class);
        field(ServerLevel.class, customLevel, "chunkSource", fixture.source);
        field(Level.class, customLevel, "minY", MIN_Y);
        field(Level.class, customLevel, "height", HEIGHT);
        field(Level.class, customLevel, "maxY", MIN_Y + HEIGHT - 1);
        entity.setLevel(customLevel);
        auditFallback(fixture, entity, aboveSupport, 1, 1, "level-subclass");
        check(customLevel.stateReads == 1, "Level.getBlockState override was bypassed");
        entity.setLevel(fixture.level);

        Throwable[] failure = new Throwable[1];
        Thread outsideTick = new Thread(() -> {
            try {
                check(!fixture.level.getServer().isSameThread(), "Audit thread must fail the tick-thread guard");
                auditFallback(fixture, entity, aboveSupport, 1, 1, "off-thread");
            } catch (Throwable throwable) {
                failure[0] = throwable;
            }
        }, "support-audit");
        outsideTick.start();
        outsideTick.join();
        if (failure[0] != null) {
            throw failure[0];
        }

        fixture.source.moonrise$setFullChunk(support.getX() >> 4, support.getZ() >> 4, null);
        Vec3 position = entity.position();
        auditFallback(fixture, entity, BlockPos.containing(position.x, position.y - 0.5F, position.z),
            0, 0, "unloaded-negative-boundary");
        fixture.source.moonrise$setFullChunk(support.getX() >> 4, support.getZ() >> 4, fixture.chunks[0]);
        // 高度界外仍先命中已有 FULL 表；Level 必须返回 VOID_AIR，不得直接读 section。
        for (int invalidY : new int[]{MIN_Y - 1, MIN_Y + HEIGHT}) {
            entity.mainSupportingBlockPos = Optional.of(new BlockPos(support.getX(), invalidY, support.getZ()));
            auditFallback(fixture, entity, aboveSupport, 0, 0, "outside-height-" + invalidY);
        }
    }

    private static void auditFallback(Fixture fixture, Entity entity, BlockPos expected,
                                      int full, int reads, String name) throws Throwable {
        CountingSource source = (CountingSource) fixture.source;
        source.reset();
        fixture.resetStateReads();
        BlockPos actual = (BlockPos) ON_POS.invokeExact(entity, 0.5F);
        check(actual.equals(expected), "Fallback coordinate mismatch in " + name + ": " + actual);
        check(source.loaded == 1 && source.full == full && fixture.stateReads() == reads,
            "Fallback query/state work mismatch in " + name);
        print("SUPPORT_FALLBACK case=%s coordinate=%d loadedLookups=1 fullQueries=%d stateReads=%d timed=false",
            name, actual.asLong(), full, reads);
    }

    private static final class Fixture {
        final Unsafe allocator = allocator();
        final ServerLevel level;
        final ServerChunkCache source;
        final LevelChunk[] chunks = new LevelChunk[CHUNKS];
        final Entity[] entities = new Entity[VILLAGERS];
        final BlockPos[] positions = new BlockPos[VILLAGERS];
        final BlockState[] states = {
            Blocks.STONE.defaultBlockState(), Blocks.OAK_FENCE.defaultBlockState(),
            Blocks.COBBLESTONE_WALL.defaultBlockState(), Blocks.OAK_FENCE_GATE.defaultBlockState()
        };

        Fixture(boolean counting) throws ReflectiveOperationException {
            this.level = allocate(ServerLevel.class);
            this.source = counting ? allocate(CountingSource.class) : allocate(ServerChunkCache.class);
            MinecraftServer server = allocate(DedicatedServer.class);
            field(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            field(ServerLevel.class, this.level, "server", server);
            field(ServerLevel.class, this.level, "chunkSource", this.source);
            field(Level.class, this.level, "minY", MIN_Y);
            field(Level.class, this.level, "height", HEIGHT);
            field(Level.class, this.level, "maxY", MIN_Y + HEIGHT - 1);
            field(Level.class, this.level, "minSectionY", MIN_Y >> 4);
            field(Level.class, this.level, "maxSectionY", (MIN_Y + HEIGHT - 1) >> 4);
            field(Level.class, this.level, "sectionsCount", HEIGHT >> 4);
            this.level.capturedBlockStates = new LinkedHashMap<>();
            field(ServerChunkCache.class, this.source, "level", this.level);
            field(ServerChunkCache.class, this.source, "mainThread", Thread.currentThread());
            field(ServerChunkCache.class, this.source, "fullChunks",
                new ConcurrentLong2ReferenceChainedHashTable<LevelChunk>());
            Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            for (int index = 0; index < CHUNKS; index++) {
                int x = index % 5 - 2;
                int z = index / 5 - 2;
                LevelChunk chunk = counting ? allocate(CountingChunk.class) : allocate(LevelChunk.class);
                this.chunks[index] = chunk;
                field(LevelChunk.class, chunk, "level", this.level);
                field(ChunkAccess.class, chunk, "chunkPos", new ChunkPos(x, z));
                field(ChunkAccess.class, chunk, "coordinateKey", ChunkPos.asLong(x, z));
                field(ChunkAccess.class, chunk, "locX", x);
                field(ChunkAccess.class, chunk, "locZ", z);
                field(ChunkAccess.class, chunk, "levelHeightAccessor", LevelHeightAccessor.create(MIN_Y, HEIGHT));
                field(ChunkAccess.class, chunk, "minSection", MIN_Y >> 4);
                field(ChunkAccess.class, chunk, "maxSection", (MIN_Y + HEIGHT - 1) >> 4);
                LevelChunkSection[] sections = new LevelChunkSection[HEIGHT >> 4];
                for (int section = 0; section < sections.length; section++) {
                    // 正常构造维护 palette 缓存与 nonEmptyBlockCount；本路径从不读取 biome。
                    sections[section] = new LevelChunkSection(
                        new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy, null), null);
                }
                field(ChunkAccess.class, chunk, "sections", sections);
                this.source.moonrise$setFullChunk(x, z, chunk);
                check(this.source.getChunkAtIfLoadedImmediately(x, z) == chunk
                    && this.source.getChunk(x, z, ChunkStatus.FULL, true) == chunk, "Real FULL map was not initialized");
                for (int slot = 0; slot < 80; slot++) {
                    int entityIndex = index * 80 + slot;
                    BlockPos support = new BlockPos((x << 4) + LOCAL[slot % 4],
                        Y[slot / 16 + (index % 2) * 5], (z << 4) + LOCAL[slot / 4 % 4]);
                    this.positions[entityIndex] = support;
                    Entity entity = allocate(Villager.class);
                    entity.setLevel(this.level);
                    entity.mainSupportingBlockPos = Optional.of(support);
                    this.entities[entityIndex] = entity;
                }
            }
        }

        void prepare(boolean raised, int phase) throws ReflectiveOperationException {
            for (int index = 0; index < VILLAGERS; index++) {
                BlockPos pos = this.positions[index];
                LevelChunk chunk = this.chunks[index / 80];
                chunk.getSection(chunk.getSectionIndex(pos.getY())).setBlockState(
                    pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, this.states[(index + phase) % 4]);
                field(Entity.class, this.entities[index], "position",
                    new Vec3(pos.getX() + 0.25, pos.getY() + (raised ? 2.0 : 0.75), pos.getZ() + 0.25));
            }
        }

        Verification verify(float offset, boolean raised, int phase) throws Throwable {
            long coordinates = 0;
            long statesChecksum = 0;
            int guards = 0;
            for (int index = 0; index < VILLAGERS; index++) {
                Entity entity = this.entities[index];
                BlockPos support = this.positions[index];
                BlockState expectedState = this.states[(index + phase) % 4];
                BlockState state = this.level.getBlockState(support);
                check(state == expectedState, "Current Level state mismatch at " + support);
                ChunkAccess chunk = this.level.getChunkIfLoadedImmediately(support);
                check(chunk == this.chunks[index / 80]
                    && chunk.getBlockState(support.getX(), support.getY(), support.getZ()) == state,
                    "Real chunk state mismatch at " + support);
                if (entity.getClass() == Villager.class && entity.level().getClass() == ServerLevel.class
                    && support.getClass() == BlockPos.class && entity.mainSupportingBlockPos.orElseThrow() == support
                    && !this.level.captureTreeGeneration && this.level.getServer().isSameThread()
                    && this.level.isInValidBounds(support)) {
                    guards++;
                }
                BlockPos expected = raised && expectedState == this.states[0] ? support.atY(support.getY() + 1) : support;
                BlockPos actual = (BlockPos) ON_POS.invokeExact(entity, offset);
                check(actual.equals(expected), "getOnPos coordinate mismatch at " + support + ": " + actual);
                coordinates += coordinate(actual, index);
                statesChecksum += coordinate(support, index) ^ Integer.toUnsignedLong(Block.getId(state));
            }
            check(guards == VILLAGERS && TickThread.isTickThread(), "Not all native receiver guards are eligible");
            if (!(this.source instanceof CountingSource)) {
                check(this.source.getClass() == ServerChunkCache.class, "Timed source must be native");
                for (LevelChunk chunk : this.chunks) {
                    check(chunk.getClass() == LevelChunk.class, "Timed chunks must be native");
                }
            }
            this.resetStateReads();
            return new Verification(coordinates, statesChecksum, guards);
        }

        long stateReads() {
            long reads = 0;
            for (LevelChunk chunk : this.chunks) {
                reads += ((CountingChunk) chunk).reads;
            }
            return reads;
        }

        void resetStateReads() {
            for (LevelChunk chunk : this.chunks) {
                if (chunk instanceof CountingChunk counting) {
                    counting.reads = 0;
                }
            }
        }

        private <T> T allocate(Class<T> type) throws InstantiationException {
            return type.cast(this.allocator.allocateInstance(type));
        }
    }

    private record Verification(long coordinates, long states, int guards) {}

    private static final class AuditVillager extends Villager {
        int levelReads;

        private AuditVillager() {
            super(EntityType.VILLAGER, null);
            throw new AssertionError("Unsafe fixture only");
        }

        @Override
        public Level level() {
            this.levelReads++;
            return super.level();
        }
    }

    private static final class AuditLevel extends ServerLevel {
        int stateReads;

        private AuditLevel() {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
            throw new AssertionError("Unsafe fixture only");
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            this.stateReads++;
            return super.getBlockState(pos);
        }
    }

    private static final class CountingSource extends ServerChunkCache {
        long loaded;
        long full;

        private CountingSource() {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
            throw new AssertionError("Unsafe fixture only");
        }

        @Override
        public LevelChunk getChunkAtIfLoadedImmediately(int x, int z) {
            this.loaded++;
            return super.getChunkAtIfLoadedImmediately(x, z);
        }

        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean requireChunk) {
            check(status == ChunkStatus.FULL && requireChunk, "Unexpected audit query");
            this.full++;
            return super.getChunk(x, z, status, requireChunk);
        }

        void reset() {
            this.loaded = 0;
            this.full = 0;
        }
    }

    private static final class CountingChunk extends LevelChunk {
        long reads;

        private CountingChunk() {
            super(null, null);
            throw new AssertionError("Unsafe fixture only");
        }

        @Override
        public BlockState getBlockState(int x, int y, int z) {
            this.reads++;
            return super.getBlockState(x, y, z);
        }
    }

    private static MethodHandle onPosHandle() {
        try {
            return MethodHandles.privateLookupIn(Entity.class, MethodHandles.lookup())
                .findVirtual(Entity.class, "getOnPos", MethodType.methodType(BlockPos.class, float.class));
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Unsafe allocator() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static void field(Class<?> owner, Object receiver, String name, Object value) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(receiver, value);
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Current-thread CPU and allocation counters are required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        check(bean.getCurrentThreadCpuTime() >= 0 && bean.getCurrentThreadAllocatedBytes() >= 0, "Counters unavailable");
        return bean;
    }

    private static long coordinate(BlockPos pos, int index) {
        return Long.rotateLeft(pos.asLong(), index & 63) ^ (0x9E3779B97F4A7C15L * (index + 1));
    }

    private static int positive(String argument) {
        int value = Integer.parseInt(argument);
        if (value <= 0) {
            throw new IllegalArgumentException("Expected a positive integer: " + argument);
        }
        return value;
    }

    private static double median(double[] samples) {
        Arrays.sort(samples);
        return (samples[(samples.length - 1) / 2] + samples[samples.length / 2]) / 2.0;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static void print(String format, Object... values) {
        Bootstrap.realStdoutPrintln(String.format(Locale.ROOT, format, values));
    }
}
