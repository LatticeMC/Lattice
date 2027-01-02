package com.latticemc.lattice.world;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

/** 真实 chunk/section 夹具，对照冻结旧循环，比较完整状态和回调轨迹。 */
public class FluidPushAccumulatorTestSuite {
    private static final Method SET_FLUID_HEIGHT = fluidHeightSetter();
    private static final BlockPos SENTINEL = new BlockPos(-7, -8, -9);
    static class RecordingEntity extends FluidSectionTestSupport.ProbeEntity {
        List<String> trace;
        @Override public boolean touchingUnloadedChunk() {
            trace.add("unloaded=" + unloaded);
            return super.touchingUnloadedChunk();
        }
        @Override public boolean isPushedByFluid() {
            trace.add("pushable=" + pushed);
            return super.isPushedByFluid();
        }
        @Override public void setDeltaMovement(Vec3 movement) {
            trace.add("movement=" + bits(movement));
            super.setDeltaMovement(movement);
        }
    }
    private static final class Run implements AutoCloseable {
        final FluidSectionTestSupport fixture = new FluidSectionTestSupport();
        final List<String> trace = new ArrayList<>();
        final Map<BlockPos, FluidState> cells = new HashMap<>();
        final Entity entity;
        final boolean player;
        TagKey<Fluid> tag = FluidTags.WATER;
        double scale = .014;
        boolean pushed = true;
        boolean unloaded;
        Run(boolean player) {
            this.player = player;
            if (player) {
                entity = mock(Player.class, CALLS_REAL_METHODS);
                doAnswer(call -> { trace.add("unloaded=" + unloaded); return unloaded; }).when(entity).touchingUnloadedChunk();
                doAnswer(call -> { trace.add("pushable=" + pushed); return pushed; }).when(entity).isPushedByFluid();
                doAnswer(call -> {
                    trace.add("movement=" + bits(call.getArgument(0)));
                    return call.callRealMethod();
                }).when(entity).setDeltaMovement(any(Vec3.class));
            } else {
                RecordingEntity probe = RandomTickTestSupport.allocate(RecordingEntity.class);
                probe.trace = trace;
                entity = probe;
            }
            RandomTickTestSupport.field(entity, Entity.class, "level", fixture.world);
            RandomTickTestSupport.field(entity, Entity.class, "posLock", new Object());
            box(new AABB(8, 0, 8, 10, 1, 9));
            movement(Vec3.ZERO);
            entity.lastLavaContact = SENTINEL;
            setFluidHeight(entity, FluidTags.WATER, .125);
            setFluidHeight(entity, FluidTags.LAVA, .25);
        }
        void box(AABB box) { RandomTickTestSupport.field(entity, Entity.class, "bb", box); }
        void movement(Vec3 vector) { RandomTickTestSupport.field(entity, Entity.class, "deltaMovement", vector); }
        FluidState cell(int x, int y, int z, float height, Vec3 flow) {
            FluidState state = mock(FluidState.class);
            when(state.is(tag)).thenReturn(true);
            when(state.getHeight(eq(fixture.world), any(BlockPos.class))).thenAnswer(call -> {
                trace.add("height=" + call.getArgument(1)); return height;
            });
            when(state.getFlow(eq(fixture.world), any(BlockPos.class))).thenAnswer(call -> {
                trace.add("flow=" + call.getArgument(1)); return flow;
            });
            cells.put(new BlockPos(x, y, z), state);
            return state;
        }
        @SuppressWarnings("unchecked")
        LevelChunkSection section(int chunkX, int sectionY, int chunkZ, String label) {
            PalettedContainer<BlockState> states = mock(PalettedContainer.class);
            when(states.get(anyInt())).thenAnswer(call -> {
                int index = call.getArgument(0);
                BlockPos pos = new BlockPos((chunkX << 4) + (index & 15), (sectionY << 4) + (index >>> 8),
                    (chunkZ << 4) + ((index >>> 4) & 15));
                trace.add(label + "=" + pos);
                FluidState fluid = cells.get(pos);
                if (fluid == null) return Blocks.AIR.defaultBlockState();
                BlockState block = mock(BlockState.class);
                when(block.getFluidState()).thenReturn(fluid);
                return block;
            });
            return new LevelChunkSection(states, null);
        }
        void install() {
            for (BlockPos pos : cells.keySet()) fixture.sections(pos.getX(), pos.getZ())[(pos.getY() >> 4) + 1] =
                section(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4, "read");
        }
        Snapshot execute(boolean reference) {
            if (!player) {
                ((RecordingEntity) entity).pushed = pushed;
                ((RecordingEntity) entity).unloaded = unloaded;
            }
            Boolean returned = null;
            Throwable failure = null;
            try {
                returned = reference ? original(entity, tag, scale, entity.touchingUnloadedChunk())
                    : entity.updateFluidHeightAndDoFluidPushing(tag, scale);
            } catch (RuntimeException | Error error) { failure = error; }
            return new Snapshot(returned, Double.doubleToRawLongBits(entity.getFluidHeight(FluidTags.WATER)),
                Double.doubleToRawLongBits(entity.getFluidHeight(FluidTags.LAVA)), bits(entity.getDeltaMovement()),
                entity.lastLavaContact, List.copyOf(trace), failure);
        }
        @Override public void close() { fixture.close(); }
    }
    private record Bits(long x, long y, long z) { }
    private record Snapshot(Boolean returned, long waterHeight, long lavaHeight, Bits movement,
                            BlockPos lavaContact, List<String> trace, Throwable failure) { }
    private static Bits bits(Vec3 value) {
        return new Bits(Double.doubleToRawLongBits(value.x), Double.doubleToRawLongBits(value.y), Double.doubleToRawLongBits(value.z));
    }
    private static Snapshot parity(boolean player, Consumer<Run> setup) {
        Snapshot expected;
        Snapshot actual;
        try (Run run = new Run(player)) { setup.accept(run); expected = run.execute(true); }
        try (Run run = new Run(player)) { setup.accept(run); actual = run.execute(false); }
        assertEquals(expected, actual);
        return actual;
    }
    private static Snapshot parity(Consumer<Run> setup) { return parity(false, setup); }

    @Test void zeroFlowAndCancellationStillWriteMovement() {
        for (boolean player : new boolean[] {false, true}) for (boolean cancel : new boolean[] {false, true}) {
            Snapshot result = parity(player, run -> {
                run.cell(8, 0, 8, .875F, cancel ? new Vec3(1, 2, 3) : Vec3.ZERO);
                run.cell(9, 0, 8, .875F, cancel ? new Vec3(-1, -2, -3) : new Vec3(-0.0, -0.0, -0.0));
                run.install();
            });
            assertEquals(Boolean.TRUE, result.returned);
            assertNull(result.failure);
            assertEquals(1, result.trace.stream().filter(value -> value.startsWith("movement=")).count());
        }
    }
    @Test void finiteFlowsKeepRunningHeightMaximumAndPlayerNormalization() {
        for (boolean player : new boolean[] {false, true}) for (float height : new float[] {.125F, .4F, .75F}) {
            for (Vec3 movement : List.of(Vec3.ZERO, new Vec3(.0029, -.25, -.0029), new Vec3(.003, .5, -.003))) {
                Snapshot result = parity(player, run -> {
                    run.box(new AABB(8, .1, 8, 11, 1, 9)); run.movement(movement);
                    run.cell(8, 0, 8, .25F, new Vec3(.125, -.25, .5));
                    run.cell(9, 0, 8, height, new Vec3(-.5, .125, .25));
                    run.cell(10, 0, 8, .125F, new Vec3(.75, -.5, -.125)); run.install();
                });
                assertNull(result.failure);
            }
        }
    }
    @Test void shallowFlowRetainsScaleDispatchAndExceptions() {
        for (boolean fail : new boolean[] {false, true}) {
            RuntimeException marker = new RuntimeException("scale callback");
            Snapshot result = parity(run -> {
                Vec3 flow = new Vec3(1, 2, 3) {
                    @Override public Vec3 scale(double factor) {
                        run.trace.add("scale=" + Long.toHexString(Double.doubleToRawLongBits(factor)));
                        if (fail) throw marker;
                        return new Vec3(factor + 1, factor + 2, factor + 3);
                    }
                };
                run.cell(8, 0, 8, .25F, flow); run.install();
            });
            assertEquals(1, result.trace.stream().filter(value -> value.startsWith("scale=")).count());
            if (fail) assertSame(marker, result.failure); else assertNull(result.failure);
        }
    }
    @Test void skippedPushUnloadedAndOutOfHeightKeepCallbacks() {
        for (int mode = 0; mode < 5; mode++) {
            final int selected = mode;
            Snapshot result = parity(run -> {
                run.tag = FluidTags.LAVA;
                run.cell(8, 0, 8, .875F, Vec3.X_AXIS); run.install();
                if (selected == 0) run.pushed = false;
                if (selected == 1) run.unloaded = true;
                if (selected == 2) run.box(new AABB(8, 32, 8, 9, 34, 9));
                if (selected == 3) run.box(new AABB(8, -20, 8, 9, -17, 9));
                if (selected == 4) run.box(new AABB(8, .95, 8, 9, 1.2, 9));
            });
            assertNull(result.failure);
            assertFalse(result.trace.stream().anyMatch(value -> value.startsWith("flow=")));
            assertFalse(result.trace.stream().anyMatch(value -> value.startsWith("movement=")));
            if (selected == 1) assertEquals(List.of("unloaded=true"), result.trace);
        }
    }
    @Test void builtinFluidChunksAndWorldEdgesMatchFrozenScan() {
        for (int y : new int[] {-17, -16, -1, 15, 16, 31, 32}) for (double x : new double[] {-.5, 8, 15.5}) {
            for (boolean lava : new boolean[] {false, true}) {
                Snapshot result = parity(run -> {
                    run.tag = lava ? FluidTags.LAVA : FluidTags.WATER;
                    int fillY = Math.max(-16, Math.min(31, y));
                    BlockState state = (lava ? Blocks.LAVA : Blocks.WATER).defaultBlockState();
                    run.fixture.layer(fillY, state);
                    run.fixture.set((int) Math.floor(x) + 1, fillY, 8, state.setValue(LiquidBlock.LEVEL, 4));
                    run.box(new AABB(x, y, 7.5, x + 1.5, y + 1.8, 9.5));
                });
                assertNull(result.failure);
            }
        }
    }
    @Test void heightAndFlowCallbacksRereadReplacedSectionSlots() {
        for (boolean heightCallback : new boolean[] {false, true}) {
            Snapshot result = parity(run -> {
                run.tag = FluidTags.LAVA; run.box(new AABB(8, 0, 8, 10, 2, 10));
                for (int x = 8; x < 10; x++) for (int y = 0; y < 2; y++) for (int z = 8; z < 10; z++)
                    run.cell(x, y, z, .75F, new Vec3(x - 7, y, z - 7));
                run.install();
                FluidState first = run.cells.get(new BlockPos(8, 0, 8));
                if (heightCallback) doAnswer(call -> {
                    run.trace.add("height=" + call.getArgument(1));
                    run.fixture.sections(8, 8)[1] = run.section(0, 0, 0, "replacement"); return .75F;
                }).when(first).getHeight(eq(run.fixture.world), any(BlockPos.class));
                else doAnswer(call -> {
                    run.trace.add("flow=" + call.getArgument(1));
                    run.fixture.sections(8, 8)[1] = run.section(0, 0, 0, "replacement"); return new Vec3(1, 0, 1);
                }).when(first).getFlow(eq(run.fixture.world), any(BlockPos.class));
            });
            assertNull(result.failure);
            assertEquals(7, result.trace.stream().filter(value -> value.startsWith("replacement=")).count());
            assertEquals(new BlockPos(9, 1, 9), result.lavaContact);
        }
    }
    @Test void signedZeroNonFiniteAndExtremeValuesKeepRawBitsAndSetterFiltering() {
        for (boolean player : new boolean[] {false, true}) {
            for (double component : new double[] {0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE,
                    Double.MAX_VALUE, -Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                    Double.longBitsToDouble(0x7ff8000000000042L)}) {
                Snapshot result = parity(player, run -> {
                    run.movement(new Vec3(-0.0, 0.0, -0.0));
                    run.cell(8, 0, 8, .875F, new Vec3(component, -component, component));
                    run.cell(9, 0, 8, .875F, new Vec3(component, component, -component)); run.install();
                });
                assertNull(result.failure);
            }
            for (double scale : new double[] {0.0, -0.0, Double.MIN_VALUE, Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NaN}) {
                Snapshot result = parity(player, run -> {
                    run.scale = scale; run.cell(8, 0, 8, .875F, new Vec3(.5, .25, -.125)); run.install();
                });
                assertNull(result.failure);
            }
        }
    }
    @Test void callbackFailuresPropagateWithoutCommittingHeightOrMovement() {
        for (boolean heightCallback : new boolean[] {false, true}) {
            RuntimeException marker = new RuntimeException(heightCallback ? "height callback" : "flow callback");
            Snapshot result = parity(run -> {
                run.tag = FluidTags.LAVA;
                FluidState state = run.cell(8, 0, 8, .75F, Vec3.X_AXIS); run.install();
                if (heightCallback) doThrow(marker).when(state).getHeight(eq(run.fixture.world), any(BlockPos.class));
                else doThrow(marker).when(state).getFlow(eq(run.fixture.world), any(BlockPos.class));
            });
            assertSame(marker, result.failure);
            assertEquals(Double.doubleToRawLongBits(.25), result.lavaHeight);
            assertEquals(new BlockPos(8, 0, 8), result.lavaContact);
            assertFalse(result.trace.stream().anyMatch(value -> value.startsWith("movement=")));
        }
    }
    private static Method fluidHeightSetter() {
        try {
            Method method = Entity.class.getDeclaredMethod("setFluidHeight", TagKey.class, double.class);
            method.setAccessible(true); return method;
        } catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
    }
    private static void setFluidHeight(Entity entity, TagKey<Fluid> tag, double height) {
        try { SET_FLUID_HEIGHT.invoke(entity, tag, height); }
        catch (InvocationTargetException error) { throw new AssertionError(error.getCause()); }
        catch (IllegalAccessException error) { throw new AssertionError(error); }
    }

    // 来自 build/reports/fluid-push-accumulator-01/Entity.java.before。
    // 仅修改接收者、level 访问方式和私有高度 setter 调用。
    private static boolean original(Entity entity, final TagKey<Fluid> fluid, final double flowScale, final boolean touchingUnloadedChunk) {
        if (touchingUnloadedChunk) {
            return false;
        }

        final AABB boundingBox = entity.getBoundingBox().deflate(1.0E-3);

        final Level world = entity.level();
        final int minSection = ca.spottedleaf.moonrise.common.util.WorldUtil.getMinSection(world);

        final int minBlockX = Mth.floor(boundingBox.minX);
        final int minBlockY = Math.max((minSection << 4), Mth.floor(boundingBox.minY));
        final int minBlockZ = Mth.floor(boundingBox.minZ);

        // note: bounds are exclusive in Vanilla, so we subtract 1 - our loop expects bounds to be inclusive
        final int maxBlockX = Mth.ceil(boundingBox.maxX) - 1;
        final int maxBlockY = Math.min((ca.spottedleaf.moonrise.common.util.WorldUtil.getMaxSection(world) << 4) | 15, Mth.ceil(boundingBox.maxY) - 1);
        final int maxBlockZ = Mth.ceil(boundingBox.maxZ) - 1;

        final boolean isPushable = entity.isPushedByFluid();
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        Vec3 pushVector = Vec3.ZERO;
        double totalPushes = 0.0;
        double maxHeightDiff = 0.0;
        boolean inFluid = false;

        final int minChunkX = minBlockX >> 4;
        final int maxChunkX = maxBlockX >> 4;

        final int minChunkZ = minBlockZ >> 4;
        final int maxChunkZ = maxBlockZ >> 4;

        final net.minecraft.world.level.chunk.ChunkSource chunkSource = world.getChunkSource();

        final int chunkLenX = maxChunkX - minChunkX + 1;
        final int chunkLenZ = maxChunkZ - minChunkZ + 1;
        // chunk index = (x - minX) + (maxX-minX+1)*(z - minZ)
        //             = x + (maxX-minX+1)*z - (minX + (maxX-minX+1)*minZ)
        final int chunkOffset = -(minChunkX + chunkLenX*minChunkZ);
        //             = x + (maxX-minX+1)*z + chunkOffset
        final net.minecraft.world.level.chunk.LevelChunkSection[] singleSections;
        final net.minecraft.world.level.chunk.LevelChunkSection[][] sections;
        if (chunkLenX * chunkLenZ == 1) {
            singleSections = chunkSource.getChunk(minChunkX, minChunkZ, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false).getSections();
            sections = null;
        } else {
            singleSections = null;
            sections = new net.minecraft.world.level.chunk.LevelChunkSection[chunkLenX * chunkLenZ][];

            // init chunks
            for (int currChunkZ = minChunkZ; currChunkZ <= maxChunkZ; ++currChunkZ) {
                for (int currChunkX = minChunkX; currChunkX <= maxChunkX; ++currChunkX) {
                    sections[currChunkX + chunkLenX*currChunkZ + chunkOffset] = chunkSource.getChunk(currChunkX, currChunkZ, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false).getSections();
                }
            }
        }

        for (int currX = minBlockX; currX <= maxBlockX; ++currX) {
            final int sectionX = currX >> 4;
            final int localX = currX & 15;
            for (int currY = minBlockY; currY <= maxBlockY; ++currY) {
                final int sectionIndex = (currY >> 4) - minSection;
                final int localXY = localX | ((currY & 15) << 8);
                for (int currZ = minBlockZ; currZ <= maxBlockZ; ++currZ) {
                    final net.minecraft.world.level.chunk.LevelChunkSection[] currentSections = singleSections != null
                        ? singleSections
                        : sections[sectionX + chunkLenX*(currZ >> 4) + chunkOffset];
                    final FluidState fluidState = currentSections[sectionIndex]
                        .states.get(localXY | ((currZ & 15) << 4)).getFluidState();

                    if (fluidState.isEmpty() || !fluidState.is(fluid)) {
                        continue;
                    }

                    mutablePos.set(currX, currY, currZ);

                    // CraftBukkit start - store last lava contact location
                    if (fluid == FluidTags.LAVA) {
                        entity.lastLavaContact = mutablePos.immutable();
                    }
                    // CraftBukkit end

                    final double height = (double)((float)currY + fluidState.getHeight(world, mutablePos));
                    final double diff = height - boundingBox.minY;

                    if (diff < 0.0) {
                        continue;
                    }

                    inFluid = true;
                    maxHeightDiff = Math.max(maxHeightDiff, diff);

                    if (!isPushable) {
                        continue;
                    }

                    ++totalPushes;

                    final Vec3 flow = fluidState.getFlow(world, mutablePos);

                    if (maxHeightDiff < 0.4) {
                        pushVector = pushVector.add(flow.scale(maxHeightDiff));
                    } else {
                        pushVector = pushVector.add(flow);
                    }
                }
            }
        }

        setFluidHeight(entity, fluid, maxHeightDiff);

        if (pushVector == Vec3.ZERO) {
            return inFluid;
        }

        // note: totalPushes != 0 as pushVector was changed
        pushVector = pushVector.scale(1.0 / totalPushes);
        final Vec3 currMovement = entity.getDeltaMovement();

        if (!((Entity)(Object)entity instanceof Player)) {
            pushVector = pushVector.normalize();
        }

        pushVector = pushVector.scale(flowScale);
        if (Math.abs(currMovement.x) < 0.003 && Math.abs(currMovement.z) < 0.003 && pushVector.length() < 0.0045000000000000005) {
            pushVector = pushVector.normalize().scale(0.0045000000000000005);
        }

        entity.setDeltaMovement(currMovement.add(pushVector));

        // note: inFluid = true here as pushVector != 0
        return true;
    }
}
