package net.minecraft.world.entity;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LivingEntityFrozenTicksParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void zeroFrozenTicksSkipSetterButRetainFrostProcessing() throws ReflectiveOperationException {
        LivingEntity entity = entityWithFrozenTicks(0);

        entity.aiStep();

        verify(entity).getTicksFrozen();
        verify(entity, never()).setTicksFrozen(anyInt());
        verify(entity).removeFrost();
        verify(entity).tryAddFrost();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 140, Integer.MAX_VALUE, -1, Integer.MIN_VALUE})
    void changedTicksKeepOriginalThawArithmetic(int ticks) throws ReflectiveOperationException {
        LivingEntity entity = entityWithFrozenTicks(ticks);

        entity.aiStep();

        verify(entity).getTicksFrozen();
        verify(entity).setTicksFrozen(Math.max(0, ticks - 2));
        verify(entity).removeFrost();
        verify(entity).tryAddFrost();
    }

    @Test
    void freezeLockAndFreezablePowderSnowKeepThawDisabled() throws ReflectiveOperationException {
        LivingEntity locked = entityWithFrozenTicks(40);
        locked.freezeLocked = true;
        locked.aiStep();
        verify(locked, never()).getTicksFrozen();
        verify(locked, never()).setTicksFrozen(anyInt());

        LivingEntity inSnow = entityWithFrozenTicks(40);
        inSnow.isInPowderSnow = true;
        when(inSnow.canFreeze()).thenReturn(true);
        inSnow.aiStep();
        verify(inSnow, never()).getTicksFrozen();
        verify(inSnow, never()).setTicksFrozen(anyInt());
    }

    @Test
    void powderSnowWithoutFreezeCapabilityStillThaws() throws ReflectiveOperationException {
        LivingEntity entity = entityWithFrozenTicks(40);
        entity.isInPowderSnow = true;
        when(entity.canFreeze()).thenReturn(false);

        entity.aiStep();

        verify(entity).setTicksFrozen(38);
        verify(entity).removeFrost();
        verify(entity).tryAddFrost();
    }

    private static LivingEntity entityWithFrozenTicks(int ticks) throws ReflectiveOperationException {
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.level()).thenReturn(mock(ServerLevel.class));
        when(entity.getDeltaMovement()).thenReturn(Vec3.ZERO);
        doReturn(EntityType.PIG).when(entity).getType();
        when(entity.getTicksFrozen()).thenReturn(ticks);
        Field equipment = LivingEntity.class.getDeclaredField("equipment");
        equipment.setAccessible(true);
        equipment.set(entity, mock(EntityEquipment.class));
        doCallRealMethod().when(entity).aiStep();
        return entity;
    }
}
