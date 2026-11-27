package net.minecraft.world.level.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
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
    void unbindsRemovedTickersAndClearsAllTickers() throws Exception {
        LevelChunk chunk = allocate(LevelChunk.class);
        Map<BlockPos, LevelChunk.RebindableTickingBlockEntityWrapper> tickers = new HashMap<>();
        putField(chunk, LevelChunk.class, "tickersInLevel", tickers);
        putField(chunk, ChunkAccess.class, "blockEntities", new HashMap<>());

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

    @Test
    void rebindCachesBoundBlockEntityAndFallsBackForCustomTickers() throws Exception {
        LevelChunk chunk = allocate(LevelChunk.class);
        BlockPos pos = new BlockPos(1, 2, 3);
        BlockEntity firstBlockEntity = mock(BlockEntity.class);
        when(firstBlockEntity.isRemoved()).thenReturn(false);
        BlockEntityTicker<BlockEntity> noOpTicker = (level, tickerPos, state, blockEntity) -> {};
        LevelChunk.BoundTickingBlockEntity<BlockEntity> firstBoundTicker = chunk.new BoundTickingBlockEntity<>(
            firstBlockEntity,
            noOpTicker
        );
        LevelChunk.RebindableTickingBlockEntityWrapper wrapper = new LevelChunk.RebindableTickingBlockEntityWrapper(firstBoundTicker);

        assertSame(firstBlockEntity, getField(wrapper, LevelChunk.RebindableTickingBlockEntityWrapper.class, "blockEntityReference"));
        assertFalse(wrapper.isRemoved());
        verify(firstBlockEntity).isRemoved();

        clearInvocations(firstBlockEntity);
        CountingTicker customTicker = new CountingTicker(pos, true);
        wrapper.rebind(customTicker);

        assertNull(getField(wrapper, LevelChunk.RebindableTickingBlockEntityWrapper.class, "blockEntityReference"));
        assertTrue(wrapper.isRemoved());
        assertEquals(1, customTicker.isRemovedChecks);
        verifyNoInteractions(firstBlockEntity);

        BlockEntity replacementBlockEntity = mock(BlockEntity.class);
        when(replacementBlockEntity.isRemoved()).thenReturn(true);
        LevelChunk.BoundTickingBlockEntity<BlockEntity> replacementBoundTicker = chunk.new BoundTickingBlockEntity<>(
            replacementBlockEntity,
            noOpTicker
        );
        wrapper.rebind(replacementBoundTicker);

        assertSame(replacementBlockEntity, getField(wrapper, LevelChunk.RebindableTickingBlockEntityWrapper.class, "blockEntityReference"));
        assertTrue(wrapper.isRemoved());
        verify(replacementBlockEntity).isRemoved();
        assertEquals(1, customTicker.isRemovedChecks);
    }

    private static final class CountingTicker implements TickingBlockEntity {
        private final BlockPos pos;
        private final boolean removed;
        private int ticks;
        private int isRemovedChecks;

        private CountingTicker(BlockPos pos) {
            this(pos, false);
        }

        private CountingTicker(BlockPos pos, boolean removed) {
            this.pos = pos;
            this.removed = removed;
        }

        @Override
        public void tick() {
            this.ticks++;
        }

        @Override
        public boolean isRemoved() {
            this.isRemovedChecks++;
            return this.removed;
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

    private static Object getField(Object instance, Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static Unsafe unsafe() throws ReflectiveOperationException {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe)field.get(null);
    }
}
