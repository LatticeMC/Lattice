package net.minecraft.network.protocol.game;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.buffer.Unpooled;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ClientboundLightUpdatePacketDataParityTestSuite {
    private static final int MIN_LIGHT_SECTION = -1;
    private static final int SECTION_COUNT = 6;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void constructorWritesVanillaBytesAndKeepsDefensiveCopies() {
        byte[] skyData = pattern(0x31);
        byte[] blockData = pattern(0x77);
        Layers layers = new Layers();
        layers.sky.put(0, new DataLayer(skyData));
        layers.sky.put(1, new DataLayer(0));
        layers.block.put(2, new DataLayer(blockData));
        layers.block.put(4, new DataLayer(0));

        ClientboundLightUpdatePacketData packet = new ClientboundLightUpdatePacketData(chunkPos(), engine(layers), null, null);

        BitSet skyYMask = new BitSet();
        skyYMask.set(0);
        BitSet emptySkyYMask = new BitSet();
        emptySkyYMask.set(1);
        BitSet blockYMask = new BitSet();
        blockYMask.set(2);
        BitSet emptyBlockYMask = new BitSet();
        emptyBlockYMask.set(4);
        byte[] expected = encoded(skyYMask, blockYMask, emptySkyYMask, emptyBlockYMask, new byte[][] {skyData}, new byte[][] {blockData});

        assertArrayEquals(expected, write(packet));
        assertEquals(skyYMask, packet.getSkyYMask());
        assertEquals(emptySkyYMask, packet.getEmptySkyYMask());
        assertEquals(blockYMask, packet.getBlockYMask());
        assertEquals(emptyBlockYMask, packet.getEmptyBlockYMask());
        assertArrayEquals(new byte[][] {skyData}, packet.getSkyUpdates().toArray(new byte[0][]));
        assertArrayEquals(new byte[][] {blockData}, packet.getBlockUpdates().toArray(new byte[0][]));

        Arrays.fill(skyData, (byte)0x7F);
        Arrays.fill(blockData, (byte)0x7F);
        assertArrayEquals(expected, write(packet));
    }

    @Test
    void changedSectionFiltersLimitWhatIsSerialized() {
        byte[] skyData = pattern(0x11);
        byte[] blockData = pattern(0x22);
        Layers layers = new Layers();
        layers.sky.put(0, new DataLayer(skyData));
        layers.sky.put(1, new DataLayer(0));
        layers.block.put(2, new DataLayer(blockData));
        layers.block.put(4, new DataLayer(0));

        BitSet skyFilter = new BitSet();
        skyFilter.set(1);
        BitSet blockFilter = new BitSet();
        blockFilter.set(2);
        ClientboundLightUpdatePacketData packet = new ClientboundLightUpdatePacketData(chunkPos(), engine(layers), skyFilter, blockFilter);

        BitSet emptySkyYMask = new BitSet();
        emptySkyYMask.set(1);
        BitSet blockYMask = new BitSet();
        blockYMask.set(2);
        byte[] expected = encoded(new BitSet(), blockYMask, emptySkyYMask, new BitSet(), new byte[0][], new byte[][] {blockData});

        assertArrayEquals(expected, write(packet));
        assertEquals(0, packet.getSkyUpdates().size());
        assertEquals(1, packet.getBlockUpdates().size());
    }

    @Test
    void decodedPacketRoundTripsBytes() {
        byte[] skyData = pattern(0x44);
        byte[] blockData = pattern(0x55);
        Layers layers = new Layers();
        layers.sky.put(0, new DataLayer(skyData));
        layers.block.put(3, new DataLayer(blockData));

        byte[] original = write(new ClientboundLightUpdatePacketData(chunkPos(), engine(layers), null, null));
        FriendlyByteBuf input = new FriendlyByteBuf(Unpooled.wrappedBuffer(original));
        ClientboundLightUpdatePacketData decoded = new ClientboundLightUpdatePacketData(input, chunkPos().x, chunkPos().z);
        input.release();

        assertArrayEquals(original, write(decoded));
        assertArrayEquals(new byte[][] {skyData}, decoded.getSkyUpdates().toArray(new byte[0][]));
        assertArrayEquals(new byte[][] {blockData}, decoded.getBlockUpdates().toArray(new byte[0][]));
    }

    @Test
    void reusedThreadLocalBuffersDoNotLeakPreviousUpdates() {
        Layers layers = new Layers();
        layers.sky.put(0, new DataLayer(pattern(0x66)));
        layers.block.put(1, new DataLayer(pattern(0x77)));

        new ClientboundLightUpdatePacketData(chunkPos(), engine(layers), null, null);
        ClientboundLightUpdatePacketData empty =
            new ClientboundLightUpdatePacketData(chunkPos(), engine(new Layers()), null, null);

        assertEquals(0, empty.getSkyUpdates().size());
        assertEquals(0, empty.getBlockUpdates().size());
        assertArrayEquals(encoded(new BitSet(), new BitSet(), new BitSet(), new BitSet(), new byte[0][], new byte[0][]), write(empty));
    }

    private static LevelLightEngine engine(Layers layers) {
        LevelLightEngine engine = mock(LevelLightEngine.class);
        when(engine.getLightSectionCount()).thenReturn(SECTION_COUNT);
        when(engine.getMinLightSection()).thenReturn(MIN_LIGHT_SECTION);
        when(engine.getLayerListener(LightLayer.SKY)).thenReturn(layers.skyListener);
        when(engine.getLayerListener(LightLayer.BLOCK)).thenReturn(layers.blockListener);
        return engine;
    }

    private static ChunkPos chunkPos() {
        return new ChunkPos(3, -5);
    }

    private static byte[] pattern(int seed) {
        byte[] data = new byte[DataLayer.SIZE];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte)(i * 31 + seed);
        }
        return data;
    }

    private static byte[] encoded(
        BitSet skyYMask, BitSet blockYMask, BitSet emptySkyYMask, BitSet emptyBlockYMask, byte[][] skyUpdates, byte[][] blockUpdates
    ) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        buffer.writeBitSet(skyYMask);
        buffer.writeBitSet(blockYMask);
        buffer.writeBitSet(emptySkyYMask);
        buffer.writeBitSet(emptyBlockYMask);
        writeUpdates(buffer, skyUpdates);
        writeUpdates(buffer, blockUpdates);
        return drain(buffer);
    }

    private static byte[] write(ClientboundLightUpdatePacketData packet) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        packet.write(buffer);
        return drain(buffer);
    }

    private static void writeUpdates(FriendlyByteBuf buffer, byte[][] updates) {
        buffer.writeVarInt(updates.length);
        for (byte[] update : updates) {
            buffer.writeByteArray(update);
        }
    }

    private static byte[] drain(FriendlyByteBuf buffer) {
        byte[] bytes = new byte[buffer.readableBytes()];
        buffer.readBytes(bytes);
        buffer.release();
        return bytes;
    }

    private static final class Layers {
        private final LayerLightEventListener skyListener = mock(LayerLightEventListener.class);
        private final LayerLightEventListener blockListener = mock(LayerLightEventListener.class);
        private final Map<Integer, DataLayer> sky = new HashMap<>();
        private final Map<Integer, DataLayer> block = new HashMap<>();

        private Layers() {
            when(this.skyListener.getDataLayerData(any(SectionPos.class)))
                .thenAnswer(invocation -> this.sky.get(sectionIndex(invocation.getArgument(0))));
            when(this.blockListener.getDataLayerData(any(SectionPos.class)))
                .thenAnswer(invocation -> this.block.get(sectionIndex(invocation.getArgument(0))));
        }

        private static int sectionIndex(SectionPos sectionPos) {
            return sectionPos.y() - MIN_LIGHT_SECTION;
        }
    }
}
