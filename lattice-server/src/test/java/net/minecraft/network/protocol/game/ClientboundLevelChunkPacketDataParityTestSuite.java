package net.minecraft.network.protocol.game;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.Test;

class ClientboundLevelChunkPacketDataParityTestSuite {
    private static final StreamCodec<ByteBuf, Map<Heightmap.Types, long[]>> HEIGHTMAPS_CODEC = ByteBufCodecs.map(
        ignored -> new EnumMap<>(Heightmap.Types.class), Heightmap.Types.STREAM_CODEC, ByteBufCodecs.LONG_ARRAY
    );

    @org.junit.jupiter.api.BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void constructorPreservesOriginalHashMapHeightmapBytes() {
        List<Map.Entry<Heightmap.Types, Heightmap>> entries = new ArrayList<>();
        int seed = 1;
        for (Heightmap.Types type : Heightmap.Types.values()) {
            Heightmap heightmap = mock(Heightmap.class);
            when(heightmap.getRawData()).thenReturn(new long[] {seed++, type.ordinal() * 31L});
            entries.add(Map.entry(type, heightmap));
        }
        java.util.Collections.reverse(entries);

        LevelChunk levelChunk = mock(LevelChunk.class);
        when(levelChunk.getHeightmaps()).thenReturn(entries);
        when(levelChunk.getSections()).thenReturn(new LevelChunkSection[0]);
        when(levelChunk.getBlockEntities()).thenReturn(Map.of());

        ClientboundLevelChunkPacketData packet = new ClientboundLevelChunkPacketData(levelChunk);
        Map<Heightmap.Types, long[]> expected = new HashMap<>();
        for (Map.Entry<Heightmap.Types, Heightmap> entry : entries) {
            if (entry.getKey().sendToClient()) {
                expected.put(entry.getKey(), entry.getValue().getRawData().clone());
            }
        }

        assertArrayEquals(encode(expected), encode(packet.getHeightmaps()));
    }

    @Test
    void blockEntityDataPreservesChunkMapValuesIterationOrder() {
        Object2ObjectOpenHashMap<BlockPos, BlockEntity> blockEntities = new Object2ObjectOpenHashMap<>();
        List<Long> expectedPositions = new ArrayList<>();
        Level level = mock(Level.class);
        RegistryAccess registryAccess = mock(RegistryAccess.class);
        when(level.registryAccess()).thenReturn(registryAccess);
        for (int i = 0; i < 128; i++) {
            BlockEntity blockEntity = mock(BlockEntity.class);
            BlockPos position = new BlockPos(i * 31, i - 64, i * -17);
            when(blockEntity.getLevel()).thenReturn(level);
            when(blockEntity.getBlockPos()).thenReturn(position);
            when(blockEntity.getUpdateTag(any())).thenReturn(new net.minecraft.nbt.CompoundTag());
            blockEntities.put(position, blockEntity);
        }
        for (BlockEntity blockEntity : blockEntities.values()) {
            BlockPos position = blockEntity.getBlockPos();
            expectedPositions.add(new BlockPos(position.getX() & 15, position.getY(), position.getZ() & 15).asLong());
        }

        LevelChunk levelChunk = mock(LevelChunk.class);
        when(levelChunk.getHeightmaps()).thenReturn(List.of());
        when(levelChunk.getSections()).thenReturn(new LevelChunkSection[0]);
        when(levelChunk.getBlockEntities()).thenReturn(blockEntities);

        ClientboundLevelChunkPacketData packet = new ClientboundLevelChunkPacketData(levelChunk);
        List<Long> actualPositions = new ArrayList<>();
        packet.getBlockEntitiesTagsConsumer(0, 0).accept((position, type, tag) -> actualPositions.add(position.asLong()));

        assertEquals(expectedPositions, actualPositions);
    }

    private static byte[] encode(Map<Heightmap.Types, long[]> heightmaps) {
        ByteBuf buffer = Unpooled.buffer();
        HEIGHTMAPS_CODEC.encode(buffer, heightmaps);
        byte[] bytes = new byte[buffer.readableBytes()];
        buffer.readBytes(bytes);
        buffer.release();
        return bytes;
    }
}
