package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class EntitySupportingBlockPosParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void loadedSupportAtMovementYReadsStateButSkipsTags() throws ReflectiveOperationException {
        BlockPos support = new BlockPos(11, -2, -5);
        Level level = loadedLevel(support);
        BlockState state = spy(Blocks.STONE.defaultBlockState());
        when(level.getBlockState(support)).thenReturn(state);
        Entity entity = entityAtTestPosition(level, support);

        assertEquals(support, entity.getOnPos(0.5F));
        verify(level).getChunkIfLoadedImmediately(support);
        verify(level).getBlockState(support);
        verify(state, never()).is(BlockTags.FENCES);
        verify(state, never()).is(BlockTags.WALLS);
    }

    @Test
    void movementYUsesPositionAfterBlockStateLookup() throws ReflectiveOperationException {
        BlockPos support = new BlockPos(11, -2, -5);
        Level level = loadedLevel(support);
        Entity entity = entityAtTestPosition(level, support);
        when(level.getBlockState(support)).thenAnswer(invocation -> {
            setPosition(entity, new Vec3(12.75, -0.25, -3.125));
            return Blocks.STONE.defaultBlockState();
        });

        assertEquals(new BlockPos(11, -1, -5), entity.getBlockPosBelowThatAffectsMyMovement());
        verify(level).getBlockState(support);
    }

    @ParameterizedTest
    @CsvSource({
        "stone, 0.500001, -2",
        "fence, 0.5, -3",
        "fence, 0.500001, -2",
        "wall, 0.500001, -3",
        "gate, 0.500001, -3"
    })
    void differentHeightRetainsFenceWallAndGateRules(String block, float offset, int expectedY) throws ReflectiveOperationException {
        BlockPos support = new BlockPos(11, -3, -5);
        Level level = loadedLevel(support);
        BlockState state = mock(BlockState.class);
        when(state.is(BlockTags.FENCES)).thenReturn(block.equals("fence"));
        when(state.is(BlockTags.WALLS)).thenReturn(block.equals("wall"));
        when(state.getBlock()).thenReturn(block.equals("gate") ? Blocks.OAK_FENCE_GATE : Blocks.STONE);
        when(level.getBlockState(support)).thenReturn(state);
        Entity entity = entityAtTestPosition(level, support);

        assertEquals(new BlockPos(11, expectedY, -5), entity.getOnPos(offset));
        verify(level).getBlockState(support);
    }

    @ParameterizedTest
    @ValueSource(floats = {1.0E-5F, Float.NaN})
    void smallAndNaNOffsetsReturnLoadedSupport(float offset) throws ReflectiveOperationException {
        BlockPos support = new BlockPos(11, -3, -5);
        Level level = loadedLevel(support);
        Entity entity = entityAtTestPosition(level, support);

        assertEquals(support, entity.getOnPos(offset));
        verify(level, never()).getBlockState(any());
    }

    @Test
    void sameHeightSupportSubclassStillDispatchesAtY() throws ReflectiveOperationException {
        BlockPos support = new BlockPos(11, -2, -5) {
            @Override
            public BlockPos atY(int y) {
                return super.atY(y - 1);
            }
        };
        Level level = loadedLevel(support);
        when(level.getBlockState(support)).thenReturn(Blocks.STONE.defaultBlockState());
        Entity entity = entityAtTestPosition(level, support);

        assertEquals(new BlockPos(11, -3, -5), entity.getBlockPosBelowThatAffectsMyMovement());
        verify(level).getBlockState(support);
    }

    @Test
    void unloadedSupportAtMovementYUsesEntityPosition() throws ReflectiveOperationException {
        BlockPos support = new BlockPos(11, -2, -5);
        Level level = mock(Level.class);
        Entity entity = entityAtTestPosition(level, support);

        assertEquals(new BlockPos(12, -2, -4), entity.getBlockPosBelowThatAffectsMyMovement());
        verify(level).getChunkIfLoadedImmediately(support);
        verify(level, never()).getBlockState(any());
    }

    private static Level loadedLevel(BlockPos support) {
        Level level = mock(Level.class);
        ChunkAccess chunk = mock(ChunkAccess.class);
        when(level.getChunkIfLoadedImmediately(support)).thenReturn(chunk);
        return level;
    }

    private static Entity entityAtTestPosition(Level level, BlockPos support) throws ReflectiveOperationException {
        Entity entity = mock(Entity.class);
        entity.mainSupportingBlockPos = Optional.of(support);
        setPosition(entity, new Vec3(12.75, -1.25, -3.125));
        when(entity.level()).thenReturn(level);
        doCallRealMethod().when(entity).getOnPos(anyFloat());
        doCallRealMethod().when(entity).getBlockPosBelowThatAffectsMyMovement();
        return entity;
    }

    private static void setPosition(Entity entity, Vec3 position) throws ReflectiveOperationException {
        Field positionField = Entity.class.getDeclaredField("position");
        positionField.setAccessible(true);
        positionField.set(entity, position);
    }
}
