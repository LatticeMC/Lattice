package net.minecraft.world.level.redstone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class NeighborUpdaterListenerParityTestSuite {
    private static final BlockPos TARGET = new BlockPos(4, 72, 8);
    private static final BlockPos SOURCE = new BlockPos(4, 72, 7);

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void handlerRegistrationAndUnregistrationTakeEffectWithoutATickRefresh() {
        HandlerList handlers = BlockPhysicsEvent.getHandlerList();
        assertEquals(0, handlers.getRegisteredListeners().length);
        RegisteredListener registered = new RegisteredListener(mock(Listener.class), (listener, event) -> {}, EventPriority.NORMAL, mock(Plugin.class), false);
        handlers.register(registered);

        try {
            assertEquals(1, handlers.getRegisteredListeners().length);
            ServerLevel observedLevel = mock(ServerLevel.class);
            BlockState observedState = mock(BlockState.class);
            Block observedNeighbor = mock(Block.class);
            CraftServer craftServer = mock(CraftServer.class);
            PluginManager pluginManager = mock(PluginManager.class);
            observedLevel.hasPhysicsEvent = false;
            when(observedLevel.getCraftServer()).thenReturn(craftServer);
            when(craftServer.getPluginManager()).thenReturn(pluginManager);

            try (MockedStatic<CraftBlockData> blockData = mockStatic(CraftBlockData.class)) {
                blockData.when(() -> CraftBlockData.fromData(observedState)).thenReturn(mock(CraftBlockData.class));

                NeighborUpdater.executeUpdate(observedLevel, observedState, TARGET, observedNeighbor, null, false, SOURCE);
            }

            verify(pluginManager).callEvent(any(BlockPhysicsEvent.class));
            verify(observedState).handleNeighborChanged(observedLevel, TARGET, observedNeighbor, null, false);
        } finally {
            handlers.unregister(registered);
        }

        assertEquals(0, handlers.getRegisteredListeners().length);
        ServerLevel unobservedLevel = mock(ServerLevel.class);
        BlockState unobservedState = mock(BlockState.class);
        Block unobservedNeighbor = mock(Block.class);
        unobservedLevel.hasPhysicsEvent = false;

        NeighborUpdater.executeUpdate(unobservedLevel, unobservedState, TARGET, unobservedNeighbor, null, false, SOURCE);

        verify(unobservedLevel, never()).getCraftServer();
        verify(unobservedState).handleNeighborChanged(unobservedLevel, TARGET, unobservedNeighbor, null, false);
    }

    @Test
    void staleCachedTrueDoesNotConstructAnUnobservedPhysicsEvent() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        BlockState state = mock(BlockState.class);
        Block neighborBlock = mock(Block.class);
        level.hasPhysicsEvent = true;
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[0]);

        try (MockedStatic<BlockPhysicsEvent> blockPhysicsEvent = mockStatic(BlockPhysicsEvent.class)) {
            blockPhysicsEvent.when(BlockPhysicsEvent::getHandlerList).thenReturn(handlers);

            NeighborUpdater.executeUpdate(level, state, TARGET, neighborBlock, null, false, SOURCE);
        }

        verify(level, never()).getCraftServer();
        verify(state).handleNeighborChanged(level, TARGET, neighborBlock, null, false);
    }

    @Test
    void observedUncancelledPhysicsEventStillUpdatesTheNeighbor() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        BlockState state = mock(BlockState.class);
        Block neighborBlock = mock(Block.class);
        CraftServer craftServer = mock(CraftServer.class);
        PluginManager pluginManager = mock(PluginManager.class);
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[]{mock(RegisteredListener.class)});
        when(level.getCraftServer()).thenReturn(craftServer);
        when(craftServer.getPluginManager()).thenReturn(pluginManager);

        try (
            MockedStatic<BlockPhysicsEvent> blockPhysicsEvent = mockStatic(BlockPhysicsEvent.class);
            MockedStatic<CraftBlockData> blockData = mockStatic(CraftBlockData.class)
        ) {
            blockPhysicsEvent.when(BlockPhysicsEvent::getHandlerList).thenReturn(handlers);
            blockData.when(() -> CraftBlockData.fromData(state)).thenReturn(mock(CraftBlockData.class));

            NeighborUpdater.executeUpdate(level, state, TARGET, neighborBlock, null, false, SOURCE);
        }

        verify(pluginManager).callEvent(any(BlockPhysicsEvent.class));
        verify(state).handleNeighborChanged(level, TARGET, neighborBlock, null, false);
    }

    @Test
    void observedPhysicsEventForwardsOrientationAndPistonFlagUnchanged() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        BlockState state = mock(BlockState.class);
        Block neighborBlock = mock(Block.class);
        CraftServer craftServer = mock(CraftServer.class);
        PluginManager pluginManager = mock(PluginManager.class);
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[]{mock(RegisteredListener.class)});
        when(level.getCraftServer()).thenReturn(craftServer);
        when(craftServer.getPluginManager()).thenReturn(pluginManager);

        try (
            MockedStatic<BlockPhysicsEvent> blockPhysicsEvent = mockStatic(BlockPhysicsEvent.class);
            MockedStatic<CraftBlockData> blockData = mockStatic(CraftBlockData.class)
        ) {
            blockPhysicsEvent.when(BlockPhysicsEvent::getHandlerList).thenReturn(handlers);
            blockData.when(() -> CraftBlockData.fromData(state)).thenReturn(mock(CraftBlockData.class));

            NeighborUpdater.executeUpdate(level, state, TARGET, neighborBlock, Orientation.of(Direction.UP, Direction.NORTH, Orientation.SideBias.LEFT), true, SOURCE);
        }

        verify(pluginManager).callEvent(any(BlockPhysicsEvent.class));
        verify(state).handleNeighborChanged(level, TARGET, neighborBlock, Orientation.of(Direction.UP, Direction.NORTH, Orientation.SideBias.LEFT), true);
    }

    @Test
    void cancelledObservedPhysicsEventStillSuppressesTheNeighborUpdate() {
        HandlerList handlers = mock(HandlerList.class);
        ServerLevel level = mock(ServerLevel.class);
        BlockState state = mock(BlockState.class);
        Block neighborBlock = mock(Block.class);
        CraftServer craftServer = mock(CraftServer.class);
        PluginManager pluginManager = mock(PluginManager.class);
        when(handlers.getRegisteredListeners()).thenReturn(new RegisteredListener[]{mock(RegisteredListener.class)});
        when(level.getCraftServer()).thenReturn(craftServer);
        when(craftServer.getPluginManager()).thenReturn(pluginManager);
        doAnswer(invocation -> {
            invocation.getArgument(0, BlockPhysicsEvent.class).setCancelled(true);
            return null;
        }).when(pluginManager).callEvent(any(BlockPhysicsEvent.class));

        try (
            MockedStatic<BlockPhysicsEvent> blockPhysicsEvent = mockStatic(BlockPhysicsEvent.class);
            MockedStatic<CraftBlockData> blockData = mockStatic(CraftBlockData.class)
        ) {
            blockPhysicsEvent.when(BlockPhysicsEvent::getHandlerList).thenReturn(handlers);
            blockData.when(() -> CraftBlockData.fromData(state)).thenReturn(mock(CraftBlockData.class));

            NeighborUpdater.executeUpdate(level, state, TARGET, neighborBlock, null, false, SOURCE);
        }

        verify(pluginManager).callEvent(any(BlockPhysicsEvent.class));
        verify(state, never()).handleNeighborChanged(level, TARGET, neighborBlock, null, false);
    }
}
