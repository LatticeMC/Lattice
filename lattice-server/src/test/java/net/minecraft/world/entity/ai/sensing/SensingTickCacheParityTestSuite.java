package net.minecraft.world.entity.ai.sensing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SensingTickCacheParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void bothSeenAndUnseenEntriesExpireAtTheNextTick() {
        Level level = mock(Level.class);
        Mob mob = mock(Mob.class);
        when(mob.level()).thenReturn(level);
        Entity seen = target(level, 1);
        Entity unseen = target(level, 2);
        when(mob.hasLineOfSight(seen)).thenReturn(true, false);
        when(mob.hasLineOfSight(unseen)).thenReturn(false, true);
        Sensing sensing = new Sensing(mob);

        assertTrue(sensing.hasLineOfSight(seen));
        assertFalse(sensing.hasLineOfSight(unseen));
        assertTrue(sensing.hasLineOfSight(seen));
        assertFalse(sensing.hasLineOfSight(unseen));
        verify(mob).hasLineOfSight(seen);
        verify(mob).hasLineOfSight(unseen);

        sensing.tick();

        assertFalse(sensing.hasLineOfSight(seen));
        assertTrue(sensing.hasLineOfSight(unseen));
        verify(mob, times(2)).hasLineOfSight(seen);
        verify(mob, times(2)).hasLineOfSight(unseen);
    }

    private static Entity target(Level level, int id) {
        Entity target = mock(Entity.class);
        when(target.level()).thenReturn(level);
        when(target.getId()).thenReturn(id);
        return target;
    }
}
