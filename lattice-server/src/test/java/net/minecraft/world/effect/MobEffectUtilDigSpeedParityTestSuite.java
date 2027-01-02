package net.minecraft.world.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MobEffectUtilDigSpeedParityTestSuite {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void returnsGreatestAmplifierUsingOneLookupForEachEffect() {
        LivingEntity entity = mock(LivingEntity.class);
        MobEffectInstance haste = mock(MobEffectInstance.class);
        MobEffectInstance conduit = mock(MobEffectInstance.class);
        when(haste.getAmplifier()).thenReturn(1);
        when(conduit.getAmplifier()).thenReturn(4);
        when(entity.getEffect(MobEffects.HASTE)).thenReturn(haste);
        when(entity.getEffect(MobEffects.CONDUIT_POWER)).thenReturn(conduit);
        when(entity.hasEffect(MobEffects.HASTE)).thenReturn(true);
        when(entity.hasEffect(MobEffects.CONDUIT_POWER)).thenReturn(true);

        assertEquals(4, MobEffectUtil.getDigSpeedAmplification(entity));

        verify(entity, times(1)).getEffect(MobEffects.HASTE);
        verify(entity, times(1)).getEffect(MobEffects.CONDUIT_POWER);
        verify(entity, never()).hasEffect(MobEffects.HASTE);
        verify(entity, never()).hasEffect(MobEffects.CONDUIT_POWER);
    }

    @Test
    void returnsZeroWhenNeitherEffectIsPresent() {
        LivingEntity entity = mock(LivingEntity.class);

        assertEquals(0, MobEffectUtil.getDigSpeedAmplification(entity));

        verify(entity, times(1)).getEffect(MobEffects.HASTE);
        verify(entity, times(1)).getEffect(MobEffects.CONDUIT_POWER);
        verify(entity, never()).hasEffect(MobEffects.HASTE);
        verify(entity, never()).hasEffect(MobEffects.CONDUIT_POWER);
    }

    @Test
    void tolerantEntityWithEffectPresentButInstanceMissingDoesNotThrow() {
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.hasEffect(MobEffects.HASTE)).thenReturn(true);

        assertEquals(0, MobEffectUtil.getDigSpeedAmplification(entity));

        verify(entity, times(1)).getEffect(MobEffects.HASTE);
        verify(entity, times(1)).getEffect(MobEffects.CONDUIT_POWER);
        verify(entity, never()).hasEffect(MobEffects.HASTE);
    }

    @Test
    void acceptsOnlyConduitPower() {
        LivingEntity entity = mock(LivingEntity.class);
        MobEffectInstance conduit = mock(MobEffectInstance.class);
        when(conduit.getAmplifier()).thenReturn(2);
        when(entity.getEffect(MobEffects.CONDUIT_POWER)).thenReturn(conduit);
        when(entity.hasEffect(MobEffects.CONDUIT_POWER)).thenReturn(true);

        assertEquals(2, MobEffectUtil.getDigSpeedAmplification(entity));

        verify(entity, times(1)).getEffect(MobEffects.HASTE);
        verify(entity, times(1)).getEffect(MobEffects.CONDUIT_POWER);
        verify(entity, never()).hasEffect(MobEffects.HASTE);
        verify(entity, never()).hasEffect(MobEffects.CONDUIT_POWER);
    }
}
