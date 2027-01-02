package net.minecraft.world.entity.ai.targeting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.purpurmc.purpur.PurpurWorldConfig;

class TargetingConditionsVisibilityParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void rangeFloorAndUnboundedVisibilityPreventLeafRawRangeRejection() throws ReflectiveOperationException {
        ServerLevel level = level();
        double[] ranges = {0, -1, 0.5, 1, 2, 8, Double.NaN, Double.POSITIVE_INFINITY};
        double[] visibilities = {0, 0.5, 1, 2, -2, Double.NaN, Double.POSITIVE_INFINITY};
        double[] distancesSquared = {0, 2.25, 4, 4.01, 64, 81, 100, Double.NaN, Double.POSITIVE_INFINITY};
        for (double range : ranges) {
            for (double visibility : visibilities) {
                for (double distanceSquared : distancesSquared) {
                    LivingEntity source = mock(LivingEntity.class);
                    LivingEntity target = mock(LivingEntity.class);
                    when(target.canBeSeenByAnyone()).thenReturn(true);
                    when(target.getVisibilityPercent(source)).thenReturn(visibility);
                    when(source.distanceToSqr(anyDouble(), anyDouble(), anyDouble())).thenReturn(distanceSquared);
                    double effective = Math.max(range * visibility, 2.0);
                    boolean expected = !(range > 0 && distanceSquared > effective * effective);

                    assertEquals(expected, TargetingConditions.forNonCombat().ignoreLineOfSight().range(range).test(level, source, target),
                        "range=" + range + ", visibility=" + visibility + ", distanceSquared=" + distanceSquared);
                }
            }
        }
    }

    @Test
    void ignoreVisibilityAndDisabledRangeRetainVirtualCallShortCircuit() throws ReflectiveOperationException {
        ServerLevel level = level();
        LivingEntity source = mock(LivingEntity.class);
        LivingEntity target = mock(LivingEntity.class);
        when(target.canBeSeenByAnyone()).thenReturn(true);
        when(source.distanceToSqr(anyDouble(), anyDouble(), anyDouble())).thenReturn(2.25);

        assertEquals(true, TargetingConditions.forNonCombat().ignoreLineOfSight().ignoreInvisibilityTesting().range(1).test(level, source, target));
        assertEquals(true, TargetingConditions.forNonCombat().ignoreLineOfSight().range(Double.NaN).test(level, source, target));

        verify(target, never()).getVisibilityPercent(source);
    }

    private static ServerLevel level() throws ReflectiveOperationException {
        ServerLevel level = mock(ServerLevel.class);
        Field field = Level.class.getDeclaredField("purpurConfig");
        field.setAccessible(true);
        field.set(level, mock(PurpurWorldConfig.class));
        return level;
    }
}
