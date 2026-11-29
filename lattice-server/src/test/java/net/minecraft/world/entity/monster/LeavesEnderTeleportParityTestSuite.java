package net.minecraft.world.entity.monster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LeavesEnderTeleportParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void loadedColumnKeepsTheOriginalReadOrderAndTeleportCoordinates() throws ReflectiveOperationException {
        for (int floor : new int[] {-64, -63, 0, 50}) {
            Fixture fixture = new Fixture(true, false, floor, Blocks.STONE.defaultBlockState());
            assertTrue(teleport(fixture.entity, 17.75, 55.5, -0.25));
            assertEquals(referenceReads(17, 55, -1, floor), fixture.chunkReads);
            assertTrue(fixture.worldReads.isEmpty());
            verify(fixture.entity).randomTeleport(17.75, 55.5, -0.25, true);
            verify(fixture.level).getChunkIfLoaded(any(BlockPos.class));
        }
    }

    @Test
    void waterloggedSupportStillRejectsTeleportation() throws ReflectiveOperationException {
        // Bootstrap alone does not load datapack tags. Preserve all existing bindings around this fixture.
        Map<TagKey<Fluid>, List<Holder<Fluid>>> savedTags = new HashMap<>();
        BuiltInRegistries.FLUID.listTags().forEach(tag -> savedTags.put(tag.key(), tag.stream().toList()));
        Map<TagKey<Fluid>, List<Holder<Fluid>>> testTags = new HashMap<>(savedTags);
        testTags.put(FluidTags.WATER, List.of(Fluids.WATER.builtInRegistryHolder(), Fluids.FLOWING_WATER.builtInRegistryHolder()));
        BuiltInRegistries.FLUID.prepareTagReload(new TagLoader.LoadResult<>(Registries.FLUID, testTags)).apply();
        try {
            BlockState waterlogged = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
            assertTrue(waterlogged.blocksMotion());
            assertTrue(waterlogged.getFluidState().is(FluidTags.WATER));
            Fixture fixture = new Fixture(true, false, 5, waterlogged);
            assertFalse(teleport(fixture.entity, 1, 10, 1));
            assertEquals(referenceReads(1, 10, 1, 5), fixture.chunkReads);
            verify(fixture.entity, never()).randomTeleport(1, 10, 1, true);
        } finally {
            BuiltInRegistries.FLUID.prepareTagReload(new TagLoader.LoadResult<>(Registries.FLUID, savedTags)).apply();
        }
    }

    @Test
    void anEmptyColumnStillReadsTheMinimumHeightAndRejectsTeleportation() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(true, false, -65, Blocks.STONE.defaultBlockState());
        assertFalse(teleport(fixture.entity, 0, -60, 0));
        assertEquals(referenceReads(0, -60, 0, -65), fixture.chunkReads);
    }

    @Test
    void unloadedAndCapturedColumnsRetainWorldLookups() throws ReflectiveOperationException {
        for (boolean capture : new boolean[] {false, true}) {
            Fixture fixture = new Fixture(capture, capture, 4, Blocks.STONE.defaultBlockState());
            assertTrue(teleport(fixture.entity, 2, 8, 3));
            assertEquals(referenceReads(2, 8, 3, 4), fixture.worldReads);
            assertTrue(fixture.chunkReads.isEmpty());
            if (capture) {
                verify(fixture.level, never()).getChunkIfLoaded(any(BlockPos.class));
            }
        }
    }

    @Test
    void captureUsesTheCapturedStateInsteadOfTheLiveChunk() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(true, true, 4, Blocks.STONE.defaultBlockState());
        when(fixture.chunk.getBlockState(anyInt(), anyInt(), anyInt())).thenReturn(Blocks.AIR.defaultBlockState());
        assertTrue(teleport(fixture.entity, 2, 8, 3));
        verify(fixture.chunk, never()).getBlockState(anyInt(), anyInt(), anyInt());
    }

    @Test
    void outOfBoundsStartsKeepVoidAirAndOriginalDescent() throws ReflectiveOperationException {
        Fixture above = new Fixture(true, false, 315, Blocks.STONE.defaultBlockState());
        assertTrue(teleport(above.entity, 1, 322, 1));
        assertEquals(referenceReads(1, 322, 1, 315), above.worldReads);
        assertTrue(above.chunkReads.isEmpty());

        Fixture below = new Fixture(true, false, -64, Blocks.STONE.defaultBlockState());
        assertFalse(teleport(below.entity, 1, -65, 1));
        assertEquals(List.of(new BlockPos(1, -65, 1)), below.worldReads);
        assertTrue(below.chunkReads.isEmpty());

        Fixture horizontal = new Fixture(true, false, 0, Blocks.STONE.defaultBlockState());
        assertFalse(teleport(horizontal.entity, 30_000_000, -62, 0));
        assertEquals(List.of(new BlockPos(30_000_000, -62, 0), new BlockPos(30_000_000, -63, 0),
            new BlockPos(30_000_000, -64, 0)), horizontal.worldReads);
        assertTrue(horizontal.chunkReads.isEmpty());
    }

    @Test
    void minimumAndMaximumValidStartsUseTheLoadedColumn() throws ReflectiveOperationException {
        for (int y : new int[] {-64, 319}) {
            Fixture fixture = new Fixture(true, false, y, Blocks.STONE.defaultBlockState());
            assertTrue(teleport(fixture.entity, 0, y, 0));
            assertEquals(referenceReads(0, y, 0, y), fixture.chunkReads);
            assertTrue(fixture.worldReads.isEmpty());
        }
    }

    @Test
    void theUnloadedPathResolvesTheLevelAgainAfterALoadCallback() throws ReflectiveOperationException {
        Fixture source = new Fixture(false, false, -64, Blocks.STONE.defaultBlockState());
        Fixture destination = new Fixture(true, false, 4, Blocks.STONE.defaultBlockState());
        AtomicReference<ServerLevel> current = new AtomicReference<>(source.level);
        when(source.entity.level()).thenAnswer(invocation -> current.get());
        when(source.level.getBlockState(any(BlockPos.class))).thenAnswer(invocation -> {
            current.set(destination.level);
            return Blocks.AIR.defaultBlockState();
        });

        assertTrue(teleport(source.entity, 0, 6, 0));

        assertEquals(referenceReads(0, 5, 0, 4), destination.worldReads);
        assertTrue(destination.chunkReads.isEmpty());
    }

    private static boolean teleport(EnderMan entity, double x, double y, double z) throws ReflectiveOperationException {
        Method method = EnderMan.class.getDeclaredMethod("teleport", double.class, double.class, double.class);
        method.setAccessible(true);
        return (boolean)method.invoke(entity, x, y, z);
    }

    private static List<BlockPos> referenceReads(int x, int y, int z, int floor) {
        List<BlockPos> reads = new ArrayList<>();
        while (y > -64) {
            reads.add(new BlockPos(x, y, z));
            if (y <= floor && y < 320) {
                break;
            }
            y--;
        }
        reads.add(new BlockPos(x, y, z));
        return reads;
    }

    private static boolean inBounds(BlockPos pos) {
        return pos.getY() >= -64 && pos.getY() < 320
            && pos.getX() >= -30_000_000 && pos.getX() < 30_000_000
            && pos.getZ() >= -30_000_000 && pos.getZ() < 30_000_000;
    }

    private static final class Fixture {
        final ServerLevel level = mock(ServerLevel.class);
        final LevelChunk chunk = mock(LevelChunk.class);
        final EnderMan entity = mock(EnderMan.class);
        final List<BlockPos> worldReads = new ArrayList<>();
        final List<BlockPos> chunkReads = new ArrayList<>();

        Fixture(boolean loaded, boolean capture, int floor, BlockState support) {
            level.captureTreeGeneration = capture;
            when(level.getMinY()).thenReturn(-64);
            when(level.isInValidBounds(any(BlockPos.class))).thenAnswer(invocation -> inBounds(invocation.getArgument(0)));
            when(level.getChunkIfLoaded(any(BlockPos.class))).thenReturn(loaded ? chunk : null);
            when(level.getBlockState(any(BlockPos.class))).thenAnswer(invocation -> {
                BlockPos pos = ((BlockPos)invocation.getArgument(0)).immutable();
                worldReads.add(pos);
                return !inBounds(pos) ? Blocks.VOID_AIR.defaultBlockState()
                    : pos.getY() <= floor ? support : Blocks.AIR.defaultBlockState();
            });
            when(chunk.getBlockState(anyInt(), anyInt(), anyInt())).thenAnswer(invocation -> {
                BlockPos pos = new BlockPos(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
                chunkReads.add(pos);
                return pos.getY() <= floor ? support : Blocks.AIR.defaultBlockState();
            });
            when(entity.level()).thenReturn(level);
            when(entity.position()).thenReturn(Vec3.ZERO);
            when(entity.isSilent()).thenReturn(true);
            when(entity.randomTeleport(org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(true);
        }
    }
}
