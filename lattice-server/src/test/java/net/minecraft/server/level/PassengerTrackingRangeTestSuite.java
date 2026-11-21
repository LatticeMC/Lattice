package net.minecraft.server.level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PassengerTrackingRangeTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void traversesInPreorderAndReadsDynamicRangesAfterReplacement() throws Exception {
        final Entity child = passenger(List.of());
        final Entity parent = passenger(List.of(child));
        final Entity sibling = passenger(List.of());
        final ChunkMap.TrackedEntity tracker = mock(ChunkMap.TrackedEntity.class);
        final Method traversal = ChunkMap.TrackedEntity.class.getDeclaredMethod("lattice$passengerRange", List.class, int.class);
        traversal.setAccessible(true);
        final PlatformHooks hooks = mock(PlatformHooks.class);
        final List<Entity> visited = new ArrayList<>();
        final int[] override = {96};
        when(hooks.modifyEntityTrackingRange(any(), anyInt())).thenAnswer(call -> {
            visited.add(call.getArgument(0));
            return call.getArgument(0) == child ? override[0] : 32;
        });
        try (var platform = mockStatic(PlatformHooks.class)) {
            platform.when(PlatformHooks::get).thenReturn(hooks);
            assertEquals(64, traversal.invoke(tracker, List.of(), 64));
            assertEquals(96, traversal.invoke(tracker, List.of(parent, sibling), 64));
            assertEquals(List.of(parent, child, sibling), visited);
            visited.clear();
            override[0] = 128;
            assertEquals(128, traversal.invoke(tracker, List.of(parent, sibling), 64));
            when(parent.getPassengers()).thenReturn(List.of());
            assertEquals(64, traversal.invoke(tracker, List.of(parent, sibling), 64));
            assertEquals(128, traversal.invoke(tracker, List.of(child), 64));
        }
    }

    private static Entity passenger(final List<Entity> children) {
        final Entity entity = mock(Entity.class);
        when(entity.getPassengers()).thenReturn(children);
        doReturn(EntityType.PIG).when(entity).getType();
        return entity;
    }
}
