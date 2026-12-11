package net.minecraft.world.level.gameevent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.bukkit.event.HandlerList;
import org.bukkit.event.world.GenericGameEvent;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class GameEventDispatcherRegistryParityTestSuite {
    private static final Vec3 POSITION = new Vec3(0.5, 8.5, 0.5);
    private static final GameEvent.Context CONTEXT = new GameEvent.Context(null, null);

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void postDoesNotCreateRegistriesInEmptyChunks() throws ReflectiveOperationException {
        ServerLevel level = mock(ServerLevel.class);
        ChunkWithRegistries chunk = chunkWithRegistries(level);

        post(level, Holder.direct(new GameEvent(24)));

        assertTrue(chunk.registries().isEmpty());
        verify(chunk.chunk(), never()).getListenerRegistry(anyInt());
        verify(level, never()).debugSynchronizers();
    }

    @Test
    void callbacksChangeLaterSectionDispatchInSamePost() throws ReflectiveOperationException {
        ServerLevel level = mock(ServerLevel.class);
        when(level.debugSynchronizers()).thenReturn(mock(LevelDebugSynchronizers.class));
        ChunkWithRegistries chunk = chunkWithRegistries(level);
        Holder<GameEvent> event = Holder.direct(new GameEvent(24));
        GameEventListener first = listenerAt(8);
        GameEventListener added = listenerAt(16);
        GameEventListener removed = listenerAt(32);

        chunk.chunk().getListenerRegistry(0).register(first);
        chunk.chunk().getListenerRegistry(2).register(removed);
        doAnswer(invocation -> {
            chunk.chunk().getListenerRegistry(1).register(added);
            chunk.chunk().getListenerRegistry(2).unregister(removed);
            return true;
        }).when(first).handleGameEvent(level, event, CONTEXT, POSITION);

        post(level, event);

        verify(first).handleGameEvent(level, event, CONTEXT, POSITION);
        verify(added).handleGameEvent(level, event, CONTEXT, POSITION);
        verify(removed, never()).handleGameEvent(any(), any(), any(), any());
        assertFalse(chunk.registries().containsKey(-1));
        assertFalse(chunk.registries().containsKey(2));
    }

    @Test
    void levelChunkSubclassRetainsVirtualRegistryLookup() {
        ServerLevel level = mock(ServerLevel.class);
        CustomChunk chunk = mock(CustomChunk.class);
        GameEventListenerRegistry registry = mock(GameEventListenerRegistry.class);
        Holder<GameEvent> event = Holder.direct(new GameEvent(0));
        when(level.getChunkIfLoadedImmediately(0, 0)).thenReturn(chunk);
        when(chunk.getListenerRegistry(0)).thenReturn(registry);

        post(level, event);

        verify(chunk).getListenerRegistry(0);
        verify(registry).visitInRangeListeners(eq(event), eq(POSITION), eq(CONTEXT), any());
    }

    private static ChunkWithRegistries chunkWithRegistries(ServerLevel level) throws ReflectiveOperationException {
        LevelChunk chunk = mock(LevelChunk.class);
        Int2ObjectMap<GameEventListenerRegistry> registries = new Int2ObjectOpenHashMap<>();
        initializeChunkField(chunk, "level", level);
        initializeChunkField(chunk, "gameEventListenerRegistrySections", registries);
        doCallRealMethod().when(chunk).getListenerRegistry(anyInt());
        doCallRealMethod().when(chunk).lattice$visitGameEventListeners(anyInt(), anyInt(), any(), any(), any(), any());
        when(level.getChunkIfLoadedImmediately(0, 0)).thenReturn(chunk);
        return new ChunkWithRegistries(chunk, registries);
    }

    private static void initializeChunkField(LevelChunk chunk, String name, Object value) throws ReflectiveOperationException {
        Field field = LevelChunk.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(chunk, value);
    }

    private static GameEventListener listenerAt(int y) {
        GameEventListener listener = mock(GameEventListener.class);
        when(listener.getListenerSource()).thenReturn(new BlockPositionSource(new BlockPos(0, y, 0)));
        when(listener.getListenerRadius()).thenReturn(64);
        when(listener.getDeliveryMode()).thenReturn(GameEventListener.DeliveryMode.UNSPECIFIED);
        return listener;
    }

    private static void post(ServerLevel level, Holder<GameEvent> event) {
        HandlerList handlers = mock(HandlerList.class);
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[0]);
        try (MockedStatic<GenericGameEvent> bukkitEvent = mockStatic(GenericGameEvent.class)) {
            bukkitEvent.when(GenericGameEvent::getHandlerList).thenReturn(handlers);
            new GameEventDispatcher(level).post(event, POSITION, CONTEXT);
        }
    }

    private record ChunkWithRegistries(LevelChunk chunk, Int2ObjectMap<GameEventListenerRegistry> registries) {
    }

    private static class CustomChunk extends LevelChunk {
        CustomChunk(ServerLevel level) {
            super(level, new ChunkPos(0, 0));
        }

        @Override
        public GameEventListenerRegistry getListenerRegistry(int sectionY) {
            return GameEventListenerRegistry.NOOP;
        }
    }
}
