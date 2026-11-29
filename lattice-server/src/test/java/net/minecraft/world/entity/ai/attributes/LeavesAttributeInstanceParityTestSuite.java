package net.minecraft.world.entity.ai.attributes;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LeavesAttributeInstanceParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void bothConstructorsCreateLazilyAndReuseTheStoredInstance() {
        for (boolean withEntity : new boolean[] {false, true}) {
            AttributeSupplier supplier = mock(AttributeSupplier.class);
            LivingEntity entity = withEntity ? mock(LivingEntity.class) : null;
            if (entity != null) {
                when(entity.shouldSendAttribute(any())).thenReturn(true);
            }
            when(supplier.createInstance(any(), eq(Attributes.MAX_HEALTH))).thenAnswer(invocation ->
                new AttributeInstance(Attributes.MAX_HEALTH, invocation.<Consumer<AttributeInstance>>getArgument(0)));

            AttributeMap map = withEntity ? new AttributeMap(supplier, entity) : new AttributeMap(supplier);
            verifyNoInteractions(supplier);
            AttributeInstance instance = map.getInstance(Attributes.MAX_HEALTH);
            assertSame(instance, map.getInstance(Attributes.MAX_HEALTH));
            verify(supplier).createInstance(any(), eq(Attributes.MAX_HEALTH));

            instance.setBaseValue(23.0);
            assertTrue(map.getAttributesToUpdate().contains(instance));
            assertTrue(map.getAttributesToSync().contains(instance));
            if (entity != null) {
                verify(entity).shouldSendAttribute(Attributes.MAX_HEALTH.value());
            }
        }
    }

    @Test
    void callbacksRemainBoundToTheirMapAndHonorPurpurEntityFiltering() {
        AttributeSupplier supplier = mock(AttributeSupplier.class);
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.shouldSendAttribute(any())).thenReturn(false);
        when(supplier.createInstance(any(), eq(Attributes.MAX_HEALTH))).thenAnswer(invocation ->
            new AttributeInstance(Attributes.MAX_HEALTH, invocation.<Consumer<AttributeInstance>>getArgument(0)));
        AttributeMap first = new AttributeMap(supplier, entity);
        AttributeMap second = new AttributeMap(supplier);
        AttributeInstance firstInstance = first.getInstance(Attributes.MAX_HEALTH);
        AttributeInstance secondInstance = second.getInstance(Attributes.MAX_HEALTH);

        firstInstance.setBaseValue(25.0);
        assertTrue(first.getAttributesToUpdate().contains(firstInstance));
        assertTrue(first.getAttributesToSync().isEmpty());
        assertTrue(second.getAttributesToUpdate().isEmpty());
        secondInstance.setBaseValue(26.0);
        assertTrue(second.getAttributesToUpdate().contains(secondInstance));
        assertTrue(second.getAttributesToSync().contains(secondInstance));
        assertFalse(first.getAttributesToUpdate().contains(secondInstance));
    }

    @Test
    void missingInstancesAreRetriedAndNullKeysArePassedToTheSupplier() {
        AttributeSupplier supplier = mock(AttributeSupplier.class);
        AttributeInstance found = new AttributeInstance(Attributes.MAX_HEALTH, instance -> {});
        when(supplier.createInstance(any(), eq(Attributes.MAX_HEALTH))).thenReturn(null, null, found);
        AttributeMap map = new AttributeMap(supplier);

        assertNull(map.getInstance(Attributes.MAX_HEALTH));
        assertNull(map.getInstance(Attributes.MAX_HEALTH));
        assertSame(found, map.getInstance(Attributes.MAX_HEALTH));
        assertSame(found, map.getInstance(Attributes.MAX_HEALTH));
        verify(supplier, times(3)).createInstance(any(), eq(Attributes.MAX_HEALTH));

        when(supplier.createInstance(any(), isNull())).thenReturn(null, found);
        assertNull(map.getInstance(null));
        assertSame(found, map.getInstance(null));
        assertSame(found, map.getInstance(null));
        verify(supplier, times(2)).createInstance(any(), isNull());
    }

    @Test
    void factoryFailuresPropagateUnchangedAndDoNotCacheAFailedAttempt() {
        AttributeSupplier supplier = mock(AttributeSupplier.class);
        IllegalStateException failure = new IllegalStateException("factory failure");
        AttributeInstance found = new AttributeInstance(Attributes.MAX_HEALTH, instance -> {});
        when(supplier.createInstance(any(), eq(Attributes.MAX_HEALTH))).thenThrow(failure).thenReturn(found);
        AttributeMap map = new AttributeMap(supplier);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> map.getInstance(Attributes.MAX_HEALTH)));
        assertSame(found, map.getInstance(Attributes.MAX_HEALTH));
        assertSame(found, map.getInstance(Attributes.MAX_HEALTH));
        verify(supplier, times(2)).createInstance(any(), eq(Attributes.MAX_HEALTH));
    }

    @Test
    void nullSupplierStillFailsOnlyWhenTheFactoryIsNeeded() {
        AttributeMap first = assertDoesNotThrow(() -> new AttributeMap(null));
        AttributeMap second = assertDoesNotThrow(() -> new AttributeMap(null, mock(LivingEntity.class)));

        assertThrows(NullPointerException.class, () -> first.getInstance(Attributes.MAX_HEALTH));
        assertThrows(NullPointerException.class, () -> second.getInstance(Attributes.MAX_HEALTH));
    }

    @Test
    void sameKeyReentryKeepsComputeIfAbsentReturnAndOverwriteBehavior() {
        AttributeSupplier supplier = mock(AttributeSupplier.class);
        AttributeInstance inner = new AttributeInstance(Attributes.MAX_HEALTH, instance -> {});
        AttributeInstance outer = new AttributeInstance(Attributes.MAX_HEALTH, instance -> {});
        AtomicReference<AttributeMap> owner = new AtomicReference<>();
        AtomicReference<AttributeInstance> nested = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        when(supplier.createInstance(any(), eq(Attributes.MAX_HEALTH))).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                nested.set(owner.get().getInstance(Attributes.MAX_HEALTH));
                return outer;
            }
            return inner;
        });
        AttributeMap map = new AttributeMap(supplier);
        owner.set(map);

        assertSame(outer, map.getInstance(Attributes.MAX_HEALTH));
        assertSame(inner, nested.get());
        assertSame(outer, map.getInstance(Attributes.MAX_HEALTH));
        assertEquals(2, calls.get());
    }

    @Test
    void nullOuterResultDoesNotRemoveAnInstanceInsertedByReentry() {
        AttributeSupplier supplier = mock(AttributeSupplier.class);
        AttributeInstance inner = new AttributeInstance(Attributes.MAX_HEALTH, instance -> {});
        AtomicReference<AttributeMap> owner = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        when(supplier.createInstance(any(), eq(Attributes.MAX_HEALTH))).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                assertSame(inner, owner.get().getInstance(Attributes.MAX_HEALTH));
                return null;
            }
            return inner;
        });
        AttributeMap map = new AttributeMap(supplier);
        owner.set(map);

        assertNull(map.getInstance(Attributes.MAX_HEALTH));
        assertSame(inner, map.getInstance(Attributes.MAX_HEALTH));
        assertEquals(2, calls.get());
    }
}
