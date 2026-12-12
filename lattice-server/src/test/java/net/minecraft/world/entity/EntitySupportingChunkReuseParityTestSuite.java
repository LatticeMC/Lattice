package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class EntitySupportingChunkReuseParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest
    @CsvSource({"0,64,0", "-1,-64,-1", "-16,319,15", "16,0,-17"})
    void loadedVanillaVillagerReadsCurrentChunkOnce(int x, int y, int z) throws Exception {
        BlockPos support = new BlockPos(x, y, z);
        Fixture fixture = fixture(Villager.class, ServerLevel.class, support);
        when(fixture.chunk.getBlockState(x, y, z)).thenReturn(Blocks.STONE.defaultBlockState());

        assertSame(support, fixture.entity.getOnPos(0.5F));
        verify(fixture.level).getChunkIfLoadedImmediately(support);
        verify(fixture.chunk).getBlockState(x, y, z);
        verify(fixture.level, never()).getBlockState(any());
    }

    @Test
    void statesAreReadAgainOnEachInvocation() throws Exception {
        BlockPos support = new BlockPos(-17, 63, 16);
        Fixture fixture = fixture(Villager.class, ServerLevel.class, support);
        setPosition(fixture.entity, new Vec3(-16.75, 65, 16.25));
        when(fixture.chunk.getBlockState(-17, 63, 16))
            .thenReturn(Blocks.STONE.defaultBlockState(), Blocks.OAK_FENCE_GATE.defaultBlockState());

        assertEquals(support.atY(64), fixture.entity.getOnPos(0.500001F));
        assertSame(support, fixture.entity.getOnPos(0.500001F));
    }

    @ParameterizedTest
    @ValueSource(strings = {"capture", "off-thread", "invalid-bounds", "entity-subclass", "level-subclass", "mutable-pos"})
    void guardedReceiversRetainLevelDispatch(String guard) throws Exception {
        BlockPos support = guard.equals("mutable-pos") ? new BlockPos.MutableBlockPos(16, 64, -17) : new BlockPos(16, 64, -17);
        Fixture fixture = fixture(guard.equals("entity-subclass") ? CustomVillager.class : Villager.class,
            guard.equals("level-subclass") ? CustomLevel.class : ServerLevel.class, support);
        if (guard.equals("capture")) fixture.level.captureTreeGeneration = true;
        if (guard.equals("off-thread")) when(fixture.server.isSameThread()).thenReturn(false);
        if (guard.equals("invalid-bounds")) when(fixture.level.isInValidBounds(support)).thenReturn(false);
        when(fixture.level.getBlockState(support)).thenReturn(Blocks.STONE.defaultBlockState());

        assertEquals(support, fixture.entity.getOnPos(0.5F));
        verify(fixture.level).getBlockState(support);
        verify(fixture.chunk, never()).getBlockState(anyInt(), anyInt(), anyInt());
    }

    @Test
    void changedSupportingCoordinateRetainsLevelDispatch() throws Exception {
        BlockPos first = new BlockPos(16, 64, -17);
        BlockPos second = new BlockPos(17, 64, -17);
        Fixture fixture = fixture(Villager.class, ServerLevel.class, first);
        when(fixture.level.getChunkIfLoadedImmediately(first)).thenAnswer(invocation -> {
            fixture.entity.mainSupportingBlockPos = Optional.of(second);
            return fixture.chunk;
        });
        when(fixture.level.getBlockState(second)).thenReturn(Blocks.STONE.defaultBlockState());

        assertEquals(second, fixture.entity.getOnPos(0.5F));
        verify(fixture.level).getBlockState(second);
        verify(fixture.chunk, never()).getBlockState(anyInt(), anyInt(), anyInt());
    }

    @Test
    void unloadedSupportKeepsPositionFallbackWithoutReadingState() throws Exception {
        BlockPos support = new BlockPos(16, 64, -17);
        Fixture fixture = fixture(Villager.class, ServerLevel.class, support);
        when(fixture.level.getChunkIfLoadedImmediately(support)).thenReturn(null);
        setPosition(fixture.entity, new Vec3(-0.25, -63.25, 16));

        assertEquals(new BlockPos(-1, -64, 16), fixture.entity.getOnPos(0.5F));
        verify(fixture.level, never()).getBlockState(any());
        verify(fixture.chunk, never()).getBlockState(anyInt(), anyInt(), anyInt());
    }

    @ParameterizedTest
    @ValueSource(floats = {0, 1.0E-5F, Float.NaN})
    void offsetsWithoutStateReadKeepOriginalEarlyReturn(float offset) throws Exception {
        BlockPos support = new BlockPos(16, 64, -17);
        Fixture fixture = fixture(Villager.class, ServerLevel.class, support);
        assertSame(support, fixture.entity.getOnPos(offset));
        verify(fixture.level, never()).getBlockState(any());
        verify(fixture.chunk, never()).getBlockState(anyInt(), anyInt(), anyInt());
        verify(fixture.server, never()).isSameThread();
    }

    private static Fixture fixture(Class<? extends Villager> entityType, Class<? extends ServerLevel> levelType,
                                   BlockPos support) throws Exception {
        Entity entity = mock(entityType);
        ServerLevel level = mock(levelType);
        MinecraftServer server = mock(MinecraftServer.class);
        ChunkAccess chunk = mock(ChunkAccess.class);
        when(level.getServer()).thenReturn(server);
        when(server.isSameThread()).thenReturn(true);
        when(level.isInValidBounds(support)).thenReturn(true);
        when(level.getChunkIfLoadedImmediately(support)).thenReturn(chunk);
        when(entity.level()).thenReturn(level);
        entity.mainSupportingBlockPos = Optional.of(support);
        setPosition(entity, new Vec3(support.getX() + 0.25, support.getY() + 0.75, support.getZ() + 0.25));
        doCallRealMethod().when(entity).getOnPos(anyFloat());
        if (entityType == Villager.class) assertEquals(Villager.class, entity.getClass());
        if (levelType == ServerLevel.class) assertEquals(ServerLevel.class, level.getClass());
        return new Fixture(entity, level, server, chunk);
    }

    private static void setPosition(Entity entity, Vec3 value) throws Exception {
        Field field = Entity.class.getDeclaredField("position");
        field.setAccessible(true);
        field.set(entity, value);
    }

    private record Fixture(Entity entity, ServerLevel level, MinecraftServer server, ChunkAccess chunk) {}

    private abstract static class CustomVillager extends Villager {
        private CustomVillager() {
            super(EntityType.VILLAGER, null);
        }
    }

    private abstract static class CustomLevel extends ServerLevel {
        private CustomLevel() {
            super(null, null, null, null, null, null, false, 0L, java.util.List.of(), false, null, null, null, null);
        }
    }
}
