package com.latticemc.microbench;

import ca.spottedleaf.concurrentutil.map.ConcurrentLong2ReferenceChainedHashTable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** 真实流体扫描的独立 JVM 初筛，夹具只替换世界建立与可用性边界。 */
public final class FluidPushProbe {
    private static final int ENTITY_COUNT = 32;
    private static final int BATCH_SIZE = 1024;
    private static final double FLOW_SCALE = 0.014;

    private FluidPushProbe() {}

    public static void main(String[] args) throws Throwable {
        if (args.length != 5) {
            throw new IllegalArgumentException("Expected variant scenario warmups samples durationMs");
        }
        String variant = args[0];
        if (!variant.equals("baseline") && !variant.equals("candidate")) {
            throw new IllegalArgumentException("Unknown variant " + variant);
        }
        Scenario scenario = Scenario.parse(args[1]);
        int warmups = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        long durationMs = Long.parseLong(args[4]);
        if (warmups < 1 || samples < 1 || durationMs < 1) {
            throw new IllegalArgumentException("warmups, samples and durationMs must be positive");
        }
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            try (Fixture fixture = new Fixture(scenario)) {
                fixture.selfCheck();
                MicroProbeSupport.Batch work = fixture::batch;
                long expected = work.run();
                if (work.run() != expected) {
                    throw new AssertionError("Fluid batch checksum is not replayable");
                }
                MicroProbeSupport.layout(String.format(Locale.ROOT,
                    "{\"fixture\":\"real Entity.updateFluidHeightAndDoFluidPushing and builtin getHeight/getFlow\","
                        + "\"scenario\":\"%s\",\"entities\":%d,\"operationsPerBatch\":%d,"
                        + "\"chunks\":9,\"minY\":-16,\"maxY\":31,\"sectionsPerChunk\":3,"
                        + "\"flowScale\":0.014,\"expectedBatchChecksum\":%d,"
                        + "\"tagBinding\":\"Holder.Reference.bindTags with finally restoration\","
                        + "\"consumed\":\"return flag, fluid height and all three velocity raw bits\","
                        + "\"limitations\":\"hot nine chunk fullChunks map, Unsafe fixture setup only, "
                        + "overridden touchingUnloadedChunk and isPushedByFluid, no chunk lifecycle or IO, "
                        + "one non-player entity class, no custom Fluid or Vec3, includes movement reset and checksum\"}",
                    scenario.name, ENTITY_COUNT, BATCH_SIZE, expected));
                MicroProbeSupport.run(variant, scenario.name, warmups, samples, durationMs, BATCH_SIZE, work);
            }
        } finally {
            org.apache.logging.log4j.LogManager.shutdown();
        }
    }

    private record Scenario(String name, int y, int layers, boolean lava,
                            boolean pushed, boolean cross, boolean shallow, boolean gradient,
                            boolean unloaded) {
        static Scenario parse(String name) {
            return switch (name) {
                case "dry" -> new Scenario(name, 0, 0, false, true, false, false, false, false);
                case "shallow" -> new Scenario(name, 0, 1, false, true, false, true, true, false);
                case "deep" -> new Scenario(name, 0, 2, false, true, false, false, true, false);
                case "lava" -> new Scenario(name, 0, 1, true, true, false, false, true, false);
                case "boundary" -> new Scenario(name, 15, 2, false, true, false, false, true, false);
                case "cross" -> new Scenario(name, 0, 2, false, true, true, false, true, false);
                case "not-pushed" -> new Scenario(name, 0, 2, false, false, false, false, true, false);
                case "world-top" -> new Scenario(name, 31, 1, false, true, false, false, true, false);
                case "zero-flow" -> new Scenario(name, 0, 2, false, true, false, false, false, false);
                case "unloaded" -> new Scenario(name, 0, 2, false, true, false, false, true, true);
                default -> throw new IllegalArgumentException("Unknown scenario " + name);
            };
        }

        TagKey<Fluid> tag() {
            return this.lava ? FluidTags.LAVA : FluidTags.WATER;
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Scenario scenario;
        private final Unsafe unsafe;
        private final World world;
        private final List<LevelChunk> chunks = new ArrayList<>();
        private final List<Object[]> savedTags = new ArrayList<>();
        private final Field tagsField;
        private final ProbeEntity[] entities = new ProbeEntity[ENTITY_COUNT];

        Fixture(Scenario scenario) throws Throwable {
            this.scenario = scenario;
            this.unsafe = unsafe();
            this.tagsField = Holder.Reference.class.getDeclaredField("tags");
            this.tagsField.setAccessible(true);
            this.world = (World) this.unsafe.allocateInstance(World.class);
            try {
                this.bindFluidTags();
                this.prepareWorld();
                this.prepareEntities();
            } catch (Throwable failure) {
                try {
                    this.close();
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private void bindFluidTags() throws Exception {
            Method bind = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
            bind.setAccessible(true);
            for (Fluid fluid : new Fluid[] {Fluids.WATER, Fluids.FLOWING_WATER, Fluids.LAVA, Fluids.FLOWING_LAVA}) {
                Object holder = fluid.builtInRegistryHolder();
                this.savedTags.add(new Object[] {holder, this.tagsField.get(holder)});
                TagKey<Fluid> tag = fluid == Fluids.WATER || fluid == Fluids.FLOWING_WATER
                    ? FluidTags.WATER : FluidTags.LAVA;
                bind.invoke(holder, List.of(tag));
            }
        }

        private void prepareWorld() throws Exception {
            set(Level.class, this.world, "minY", -16);
            set(Level.class, this.world, "height", 48);
            set(Level.class, this.world, "maxY", 31);
            set(Level.class, this.world, "minSectionY", -1);
            set(Level.class, this.world, "maxSectionY", 1);
            set(Level.class, this.world, "sectionsCount", 3);
            this.world.source = (ServerChunkCache) this.unsafe.allocateInstance(ServerChunkCache.class);
            set(ServerChunkCache.class, this.world.source, "fullChunks",
                new ConcurrentLong2ReferenceChainedHashTable<LevelChunk>());
            set(ServerLevel.class, this.world, "chunkSource", this.world.source);
            for (int z = -1; z <= 1; z++) {
                for (int x = -1; x <= 1; x++) {
                    LevelChunk chunk = (LevelChunk) this.unsafe.allocateInstance(LevelChunk.class);
                    set(ChunkAccess.class, chunk, "sections",
                        new LevelChunkSection[] {section(), section(), section()});
                    set(ChunkAccess.class, chunk, "levelHeightAccessor", this.world);
                    set(ChunkAccess.class, chunk, "chunkPos", new ChunkPos(x, z));
                    set(ChunkAccess.class, chunk, "minSection", -1);
                    set(ChunkAccess.class, chunk, "maxSection", 1);
                    this.chunks.add(chunk);
                    this.world.source.moonrise$setFullChunk(x, z, chunk);
                }
            }
            BlockState source = (this.scenario.lava ? Blocks.LAVA : Blocks.WATER).defaultBlockState();
            for (int layer = 0; layer < this.scenario.layers; layer++) {
                int y = this.scenario.y + layer;
                for (LevelChunk chunk : this.chunks) {
                    LevelChunkSection section = chunk.getSections()[(y >> 4) + 1];
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            section.setBlockState(x, y & 15, z, source);
                        }
                    }
                    if (this.scenario.gradient && !this.scenario.cross) {
                        section.setBlockState(9, y & 15, 8, source.setValue(LiquidBlock.LEVEL, 4));
                    }
                }
                if (this.scenario.gradient && this.scenario.cross) {
                    this.world.getChunk(1, 1).getSections()[(y >> 4) + 1]
                        .setBlockState(1, y & 15, 0, source.setValue(LiquidBlock.LEVEL, 4));
                }
            }
        }

        private void prepareEntities() throws Exception {
            for (int index = 0; index < this.entities.length; index++) {
                double x = this.scenario.cross ? 15.5 : (index % 3 - 1) * 16 + 8;
                double z = this.scenario.cross ? 15.5 : (index / 3 % 3 - 1) * 16 + 8;
                double minY = this.scenario.y + (this.scenario.shallow ? 0.6 : 0.0);
                ProbeEntity entity = (ProbeEntity) this.unsafe.allocateInstance(ProbeEntity.class);
                set(Entity.class, entity, "level", this.world);
                set(Entity.class, entity, "type", EntityType.PIG);
                set(Entity.class, entity, "bb",
                    new AABB(x, minY, z, x + 1.0, this.scenario.y + 1.8, z + 1.0));
                set(Entity.class, entity, "deltaMovement", Vec3.ZERO);
                set(Entity.class, entity, "posLock", new Object());
                entity.pushed = this.scenario.pushed;
                entity.unloaded = this.scenario.unloaded;
                this.entities[index] = entity;
            }
        }

        private void selfCheck() {
            boolean expectedFound = this.scenario.layers != 0 && !this.scenario.unloaded;
            boolean expectedMotion = expectedFound && this.scenario.pushed && this.scenario.gradient;
            for (ProbeEntity entity : this.entities) {
                entity.setDeltaMovement(Vec3.ZERO);
                boolean found = entity.updateFluidHeightAndDoFluidPushing(this.scenario.tag(), FLOW_SCALE);
                double height = entity.getFluidHeight(this.scenario.tag());
                Vec3 movement = entity.getDeltaMovement();
                if (found != expectedFound || !Double.isFinite(height)
                    || (expectedFound ? height <= 0.0 : height != 0.0)
                    || !movement.isFinite() || (movement.lengthSqr() > 0.0) != expectedMotion) {
                    throw new AssertionError("Unexpected fluid result for " + this.scenario.name
                        + " found=" + found + " height=" + height + " movement=" + movement);
                }
                if (this.scenario.shallow && height >= 0.4) {
                    throw new AssertionError("Shallow fixture must exercise flow scaling below 0.4");
                }
                if (this.scenario.lava && entity.lastLavaContact == null) {
                    throw new AssertionError("Lava scan did not record its contact position");
                }
            }
        }

        private long batch() {
            long checksum = 0;
            TagKey<Fluid> tag = this.scenario.tag();
            for (int index = 0; index < BATCH_SIZE; index++) {
                ProbeEntity entity = this.entities[index & (ENTITY_COUNT - 1)];
                entity.setDeltaMovement(Vec3.ZERO);
                boolean found = entity.updateFluidHeightAndDoFluidPushing(tag, FLOW_SCALE);
                Vec3 movement = entity.getDeltaMovement();
                long result = found ? 0x4c415454494345L : 0x464c554944L;
                result = Long.rotateLeft(result, 11) ^ Double.doubleToRawLongBits(entity.getFluidHeight(tag));
                result = Long.rotateLeft(result, 11) ^ Double.doubleToRawLongBits(movement.x);
                result = Long.rotateLeft(result, 11) ^ Double.doubleToRawLongBits(movement.y);
                result = Long.rotateLeft(result, 11) ^ Double.doubleToRawLongBits(movement.z);
                checksum += result;
            }
            return checksum;
        }

        @Override
        public void close() throws IllegalAccessException {
            for (Object[] saved : this.savedTags) {
                this.tagsField.set(saved[0], saved[1]);
            }
        }
    }

    private static LevelChunkSection section() {
        return new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Unsafe unsafe() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static final class World extends ServerLevel {
        private ServerChunkCache source;

        private World() {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null, null, null, null);
        }

        @Override
        public ServerChunkCache getChunkSource() {
            return this.source;
        }
    }

    public static final class ProbeEntity extends Entity {
        private boolean pushed;
        private boolean unloaded;

        private ProbeEntity() {
            super(EntityType.PIG, null);
        }

        @Override protected void defineSynchedData(SynchedEntityData.Builder builder) {}
        @Override protected void readAdditionalSaveData(ValueInput input) {}
        @Override protected void addAdditionalSaveData(ValueOutput output) {}
        @Override public boolean hurtServer(ServerLevel level, DamageSource source, float amount) { return false; }
        @Override public boolean touchingUnloadedChunk() { return this.unloaded; }
        @Override public boolean isPushedByFluid() { return this.pushed; }
    }
}
