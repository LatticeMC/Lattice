package net.minecraft.world.level.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

class LevelChunkTickerMapParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void tickerMapUsesFastutilAndUnbindsRemovedTickers() throws Exception {
        LevelChunk chunk = allocate(LevelChunk.class);
        Map<BlockPos, LevelChunk.RebindableTickingBlockEntityWrapper> tickers = new Object2ObjectOpenHashMap<>();
        putField(chunk, LevelChunk.class, "tickersInLevel", tickers);
        putField(chunk, ChunkAccess.class, "blockEntities", new Object2ObjectOpenHashMap<>());
        assertInstanceOf(Object2ObjectOpenHashMap.class, tickers);

        CountingTicker first = new CountingTicker(new BlockPos(1, 2, 3));
        CountingTicker second = new CountingTicker(new BlockPos(4, 5, 6));
        LevelChunk.RebindableTickingBlockEntityWrapper firstWrapper = new LevelChunk.RebindableTickingBlockEntityWrapper(first);
        LevelChunk.RebindableTickingBlockEntityWrapper secondWrapper = new LevelChunk.RebindableTickingBlockEntityWrapper(second);
        tickers.put(first.pos, firstWrapper);
        tickers.put(second.pos, secondWrapper);

        Method removeTicker = LevelChunk.class.getDeclaredMethod("removeBlockEntityTicker", BlockPos.class);
        removeTicker.setAccessible(true);
        removeTicker.invoke(chunk, first.pos);
        firstWrapper.tick();
        secondWrapper.tick();

        assertEquals(0, first.ticks);
        assertEquals(1, second.ticks);
        assertEquals(1, tickers.size());

        chunk.clearAllBlockEntities();
        secondWrapper.tick();

        assertEquals(1, second.ticks);
        assertTrue(tickers.isEmpty());
    }

    private static final class CountingTicker implements TickingBlockEntity {
        private final BlockPos pos;
        private int ticks;

        private CountingTicker(BlockPos pos) {
            this.pos = pos;
        }

        @Override
        public void tick() {
            this.ticks++;
        }

        @Override
        public boolean isRemoved() {
            return false;
        }

        @Override
        public BlockPos getPos() {
            return this.pos;
        }

        @Override
        public String getType() {
            return "test";
        }
    }

    private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
        return type.cast(unsafe().allocateInstance(type));
    }

    private static void putField(Object instance, Class<?> type, String name, Object value) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        unsafe().putObject(instance, unsafe().objectFieldOffset(field), value);
    }

    private static Unsafe unsafe() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe)field.get(null);
    }
}
