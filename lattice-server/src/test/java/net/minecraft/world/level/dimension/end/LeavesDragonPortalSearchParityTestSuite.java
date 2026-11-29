package net.minecraft.world.level.dimension.end;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.block.state.pattern.BlockPattern;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LeavesDragonPortalSearchParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void anEmptySearchKeepsChunkOrderOriginAndNegativeMinYWithFewerReads() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(new BlockPos(48, 12, -80), 2, -3);
        assertNull(fixture.referenceSearch());
        int originalReads = fixture.reads.getAndSet(0);

        assertNull(fixture.fight.findExitPortal());

        assertNull(fixture.fight.portalLocation);
        assertTrue(fixture.reads.get() < originalReads,
            "A descending empty search must eliminate repeated anchor-plane reads");
        List<ChunkPos> expectedChunks = new ArrayList<>();
        ChunkPos originChunk = new ChunkPos(fixture.origin);
        for (int x = originChunk.x - 8; x <= originChunk.x + 8; x++) {
            for (int z = originChunk.z - 8; z <= originChunk.z + 8; z++) {
                expectedChunks.add(new ChunkPos(x, z));
            }
        }
        assertEquals(expectedChunks, fixture.chunkReads);
        verify(fixture.level).getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, fixture.origin);
    }

    @Test
    void laterPlanesKeepTheFirstAnchorAndOrientationForSymmetricPortalPatterns() throws ReflectiveOperationException {
        Direction[][] orientations = {
            {Direction.DOWN, Direction.NORTH},
            {Direction.NORTH, Direction.UP},
            {Direction.WEST, Direction.UP}
        };
        for (BlockPos origin : List.of(BlockPos.ZERO, new BlockPos(40, 0, -55))) {
            for (Direction[] orientation : orientations) {
                Fixture fixture = new Fixture(origin, 3, -8);
                fixture.placePortal(new BlockPos(origin.getX() + 2, -2, origin.getZ() + 2), orientation[0], orientation[1]);
                BlockPattern.BlockPatternMatch expected = fixture.referenceSearch();
                assertNotNull(expected, "The fixture must contain a portal in the scanned volume");

                BlockPattern.BlockPatternMatch actual = fixture.fight.findExitPortal();

                assertEquals(signature(expected), signature(actual));
                assertEquals(expected.getBlock(3, 3, 3).getPos(), fixture.fight.portalLocation);
            }
        }
    }

    @Test
    void theFirstSearchStillIncludesAnchorsAboveItsStartingY() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(BlockPos.ZERO, 0, -4);
        fixture.placePortal(new BlockPos(2, 3, 2), Direction.DOWN, Direction.NORTH);
        BlockPattern.BlockPatternMatch expected = fixture.pattern.find(fixture.level, BlockPos.ZERO);
        assertNotNull(expected);
        assertEquals(signature(expected), signature(fixture.fight.findExitPortal()));
    }

    @Test
    void noSearchResultSurvivesAWorldChangeBetweenCalls() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(new BlockPos(-32, 0, 48), 1, -5);
        assertNull(fixture.fight.findExitPortal());
        fixture.placePortal(new BlockPos(-30, -2, 50), Direction.DOWN, Direction.NORTH);
        BlockPattern.BlockPatternMatch expected = fixture.referenceSearch();
        assertNotNull(expected);
        assertEquals(signature(expected), signature(fixture.fight.findExitPortal()));
        BlockPos rememberedLocation = fixture.fight.portalLocation;

        fixture.blocks.clear();

        assertNull(fixture.fight.findExitPortal());
        assertEquals(rememberedLocation, fixture.fight.portalLocation);
    }

    @Test
    void anExistingPortalLocationIsNotOverwritten() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(BlockPos.ZERO, 2, -5);
        fixture.placePortal(new BlockPos(2, -2, 2), Direction.DOWN, Direction.NORTH);
        fixture.fight.portalLocation = new BlockPos(70, 20, 90);

        assertNotNull(fixture.fight.findExitPortal());
        assertEquals(new BlockPos(70, 20, 90), fixture.fight.portalLocation);
    }

    @Test
    void aPortalBlockEntityStillWinsBeforeTheHeightScan() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(new BlockPos(32, 0, -32), 2, -5);
        BlockPos start = new BlockPos(34, -2, -30);
        fixture.placePortal(start, Direction.DOWN, Direction.NORTH);
        TheEndPortalBlockEntity blockEntity = mock(TheEndPortalBlockEntity.class);
        when(blockEntity.getBlockPos()).thenReturn(start);
        when(fixture.chunk.getBlockEntities()).thenReturn(Map.of(start, blockEntity));
        BlockPattern.BlockPatternMatch expected = fixture.pattern.find(fixture.level, start);
        assertNotNull(expected);

        assertEquals(signature(expected), signature(fixture.fight.findExitPortal()));

        assertEquals(1, fixture.chunkReads.size());
        verify(fixture.level, never()).getHeightmapPos(any(Heightmap.Types.class), any(BlockPos.class));
    }

    private static List<Object> signature(BlockPattern.BlockPatternMatch match) {
        assertNotNull(match);
        return List.of(match.getFrontTopLeft(), match.getForwards(), match.getUp(),
            match.getWidth(), match.getHeight(), match.getDepth(), match.getBlock(3, 3, 3).getPos());
    }

    private static final class Fixture {
        final ServerLevel level = mock(ServerLevel.class);
        final LevelChunk chunk = mock(LevelChunk.class);
        final Map<BlockPos, BlockState> blocks = new HashMap<>();
        final List<ChunkPos> chunkReads = new ArrayList<>();
        final AtomicInteger reads = new AtomicInteger();
        final BlockPos origin;
        final int height;
        final int minY;
        final EndDragonFight fight;
        final BlockPattern pattern;

        Fixture(BlockPos origin, int height, int minY) throws ReflectiveOperationException {
            this.origin = origin;
            this.height = height;
            this.minY = minY;
            when(level.getMinY()).thenReturn(minY);
            when(level.hasChunkAt(any(BlockPos.class))).thenReturn(true);
            when(level.getBlockState(any(BlockPos.class))).thenAnswer(invocation -> {
                reads.incrementAndGet();
                return blocks.getOrDefault(invocation.getArgument(0), Blocks.AIR.defaultBlockState());
            });
            when(level.getChunk(anyInt(), anyInt())).thenAnswer(invocation -> {
                chunkReads.add(new ChunkPos(invocation.getArgument(0), invocation.getArgument(1)));
                return chunk;
            });
            when(chunk.getBlockEntities()).thenReturn(Map.of());
            when(level.getHeightmapPos(any(Heightmap.Types.class), any(BlockPos.class)))
                .thenReturn(new BlockPos(origin.getX(), height, origin.getZ()));
            EndDragonFight.Data data = new EndDragonFight.Data(true, true, true, false,
                Optional.empty(), Optional.empty(), Optional.of(List.of()));
            fight = new EndDragonFight(level, 0, data, origin);
            Field field = EndDragonFight.class.getDeclaredField("exitPortalPattern");
            field.setAccessible(true);
            pattern = (BlockPattern)field.get(fight);
        }

        BlockPattern.BlockPatternMatch referenceSearch() {
            for (int y = height; y >= minY; y--) {
                BlockPattern.BlockPatternMatch match = pattern.find(level, new BlockPos(origin.getX(), y, origin.getZ()));
                if (match != null) {
                    return match;
                }
            }
            return null;
        }

        void placePortal(BlockPos anchor, Direction forwards, Direction up) {
            LevelReader emptyLevel = mock(LevelReader.class);
            when(emptyLevel.hasChunkAt(any(BlockPos.class))).thenReturn(true);
            when(emptyLevel.getBlockState(any(BlockPos.class))).thenReturn(Blocks.AIR.defaultBlockState());
            BlockInWorld emptyBlock = new BlockInWorld(emptyLevel, BlockPos.ZERO, false);
            BlockPattern.BlockPatternMatch coordinates = new BlockPattern.BlockPatternMatch(anchor, forwards, up,
                BlockPattern.createLevelCache(level, false), pattern.getWidth(), pattern.getHeight(), pattern.getDepth());
            for (int z = 0; z < pattern.getDepth(); z++) {
                for (int y = 0; y < pattern.getHeight(); y++) {
                    for (int x = 0; x < pattern.getWidth(); x++) {
                        if (!pattern.getPattern()[z][y][x].test(emptyBlock)) {
                            blocks.put(coordinates.getBlock(x, y, z).getPos(), Blocks.BEDROCK.defaultBlockState());
                        }
                    }
                }
            }
        }
    }
}
