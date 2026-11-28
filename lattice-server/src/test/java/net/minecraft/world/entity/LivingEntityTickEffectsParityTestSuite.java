package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import org.bukkit.event.entity.EntityPotionEffectEvent.Cause;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

class LivingEntityTickEffectsParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void emptyEffectsSkipIteratorButStillApplyAndClearDeferredChanges() throws ReflectiveOperationException {
        @SuppressWarnings("unchecked")
        Map<Holder<MobEffect>, MobEffectInstance> effects = mock(Map.class);
        when(effects.isEmpty()).thenReturn(true);
        LivingEntity entity = entityWithEffects(effects);
        MobEffectInstance addition = mock(MobEffectInstance.class);

        field("isTickingEffects").setBoolean(entity, true);
        doCallRealMethod().when(entity).addEffect(addition, null, Cause.PLUGIN, true);
        entity.addEffect(addition, null, Cause.PLUGIN, true);
        doCallRealMethod().when(entity).removeEffectNoUpdate(MobEffects.SPEED, Cause.COMMAND);
        entity.removeEffectNoUpdate(MobEffects.SPEED, Cause.COMMAND);

        entity.tickEffects();

        verify(effects, never()).keySet();
        InOrder order = Mockito.inOrder(entity);
        order.verify(entity).addEffect(addition, Cause.PLUGIN);
        order.verify(entity).removeEffect(MobEffects.SPEED, Cause.COMMAND);
        assertEquals(List.of(), field("effectsToProcess").get(entity));
        assertFalse(field("isTickingEffects").getBoolean(entity));
    }

    @Test
    void nonEmptyEffectsRetainTickOrderAndPeriodicCallbacks() throws ReflectiveOperationException {
        Map<Holder<MobEffect>, MobEffectInstance> effects = new LinkedHashMap<>();
        MobEffectInstance first = mock(MobEffectInstance.class);
        MobEffectInstance second = mock(MobEffectInstance.class);
        when(first.tickServer(any(), any(), any())).thenReturn(true);
        when(second.tickServer(any(), any(), any())).thenReturn(true);
        when(first.getDuration()).thenReturn(1);
        when(second.getDuration()).thenReturn(600);
        effects.put(MobEffects.SPEED, first);
        effects.put(MobEffects.HASTE, second);
        LivingEntity entity = entityWithEffects(effects);

        entity.tickEffects();

        InOrder order = Mockito.inOrder(first, second, entity);
        order.verify(first).tickServer(any(), eq(entity), any());
        order.verify(second).tickServer(any(), eq(entity), any());
        order.verify(entity).onEffectUpdated(second, false, null);
        verify(entity, never()).onEffectUpdated(first, false, null);
        assertEquals(2, effects.size());
        assertFalse(field("isTickingEffects").getBoolean(entity));
    }

    private static LivingEntity entityWithEffects(Map<Holder<MobEffect>, MobEffectInstance> effects)
        throws ReflectiveOperationException {
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.level()).thenReturn(mock(ServerLevel.class));
        field("activeEffects").set(entity, effects);
        field("effectsToProcess").set(entity, new ArrayList<>());
        doCallRealMethod().when(entity).tickEffects();
        return entity;
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = LivingEntity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
