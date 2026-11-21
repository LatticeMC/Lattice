package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CollisionExemptionsTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void skipsUuidWhenEmptyAndPreservesRuntimeMutation() {
        final LivingEntity source = mock(LivingEntity.class);
        final Entity target = mock(Entity.class);
        final UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        source.collidableExemptions = new HashSet<>();
        doCallRealMethod().when(source).canCollideWithBukkit(target);
        when(source.isPushable()).thenReturn(true);
        source.collides = true;
        assertEquals(true, source.canCollideWithBukkit(target));
        verify(target, never()).getUUID();
        when(target.getUUID()).thenReturn(id);
        for (boolean pushable : new boolean[] {true, false}) {
            when(source.isPushable()).thenReturn(pushable);
            for (boolean collides : new boolean[] {true, false}) {
                source.collides = collides;
                for (int state = 0; state < 3; ++state) {
                    source.collidableExemptions.clear();
                    if (state == 1) source.collidableExemptions.add(id);
                    if (state == 2) source.collidableExemptions.add(new UUID(0, 2));
                    final boolean expected = pushable && collides != source.collidableExemptions.contains(id);
                    assertEquals(expected, source.canCollideWithBukkit(target));
                }
            }
        }
    }
}
