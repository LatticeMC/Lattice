package net.minecraft.world.level.gameevent;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftGameEvent;
import org.bukkit.event.HandlerList;
import org.bukkit.event.world.GenericGameEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class GameEventDispatcherListenerParityTestSuite {
    private static final Vec3 POSITION = new Vec3(0.5, 64.5, 0.5);
    private static final GameEvent.Context CONTEXT = new GameEvent.Context(null, null);

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unobservedGameEventsStillReachLoadedChunkDispatch() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[0]);

        try (
            MockedStatic<GenericGameEvent> genericGameEvent = mockStatic(GenericGameEvent.class);
            MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)
        ) {
            genericGameEvent.when(GenericGameEvent::getHandlerList).thenReturn(handlers);

            new GameEventDispatcher(level).post(Holder.direct(new GameEvent(0)), POSITION, CONTEXT);

            bukkit.verify(Bukkit::getPluginManager, never());
        }

        verify(level).getChunkIfLoadedImmediately(0, 0);
    }

    @Test
    void unobservedGameEventsStillUseVanillaNotificationRadius() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[0]);

        try (
            MockedStatic<GenericGameEvent> genericGameEvent = mockStatic(GenericGameEvent.class);
            MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)
        ) {
            genericGameEvent.when(GenericGameEvent::getHandlerList).thenReturn(handlers);

            new GameEventDispatcher(level).post(Holder.direct(new GameEvent(32)), POSITION, CONTEXT);

            bukkit.verify(Bukkit::getPluginManager, never());
        }

        verify(level, times(25)).getChunkIfLoadedImmediately(anyInt(), anyInt());
    }

    @Test
    void observedGameEventRetainsPluginRadiusChangesForDispatch() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        PluginManager pluginManager = mock(PluginManager.class);
        Holder<GameEvent> gameEvent = Holder.direct(new GameEvent(0));
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[]{mock(RegisteredListener.class)});
        doAnswer(invocation -> {
            invocation.getArgument(0, GenericGameEvent.class).setRadius(32);
            return null;
        }).when(pluginManager).callEvent(any(GenericGameEvent.class));

        try (
            MockedStatic<GenericGameEvent> genericGameEvent = mockStatic(GenericGameEvent.class);
            MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
            MockedStatic<CraftGameEvent> craftGameEvent = mockStatic(CraftGameEvent.class)
        ) {
            genericGameEvent.when(GenericGameEvent::getHandlerList).thenReturn(handlers);
            bukkit.when(Bukkit::getPluginManager).thenReturn(pluginManager);
            craftGameEvent.when(() -> CraftGameEvent.minecraftHolderToBukkit(gameEvent)).thenReturn(mock(org.bukkit.GameEvent.class));

            new GameEventDispatcher(level).post(gameEvent, POSITION, CONTEXT);
        }

        verify(pluginManager).callEvent(any(GenericGameEvent.class));
        verify(level, times(25)).getChunkIfLoadedImmediately(anyInt(), anyInt());
    }

    @Test
    void cancelledObservedGameEventStopsDispatchBeforeChunkLookup() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        PluginManager pluginManager = mock(PluginManager.class);
        Holder<GameEvent> gameEvent = Holder.direct(new GameEvent(0));
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[]{mock(RegisteredListener.class)});
        doAnswer(invocation -> {
            invocation.getArgument(0, GenericGameEvent.class).setCancelled(true);
            return null;
        }).when(pluginManager).callEvent(any(GenericGameEvent.class));

        try (
            MockedStatic<GenericGameEvent> genericGameEvent = mockStatic(GenericGameEvent.class);
            MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
            MockedStatic<CraftGameEvent> craftGameEvent = mockStatic(CraftGameEvent.class)
        ) {
            genericGameEvent.when(GenericGameEvent::getHandlerList).thenReturn(handlers);
            bukkit.when(Bukkit::getPluginManager).thenReturn(pluginManager);
            craftGameEvent.when(() -> CraftGameEvent.minecraftHolderToBukkit(gameEvent)).thenReturn(mock(org.bukkit.GameEvent.class));

            new GameEventDispatcher(level).post(gameEvent, POSITION, CONTEXT);
        }

        verify(pluginManager).callEvent(any(GenericGameEvent.class));
        verify(level, never()).getChunkIfLoadedImmediately(anyInt(), anyInt());
    }
}
