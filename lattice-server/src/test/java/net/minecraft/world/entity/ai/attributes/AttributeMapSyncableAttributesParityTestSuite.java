package net.minecraft.world.entity.ai.attributes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.lang.reflect.Field;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AttributeMapSyncableAttributesParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void preservesMapIterationOrderAndFiltersEntityUnsyncableAttributes() throws ReflectiveOperationException {
        List<Holder<Attribute>> attributes = List.of(
            Attributes.MAX_HEALTH,
            Attributes.MOVEMENT_SPEED,
            Attributes.FOLLOW_RANGE,
            Attributes.ATTACK_DAMAGE
        );
        AttributeSupplier.Builder builder = AttributeSupplier.builder();
        attributes.forEach(builder::add);
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.shouldSendAttribute(any())).thenReturn(true);
        when(entity.shouldSendAttribute(Attributes.MOVEMENT_SPEED.value())).thenReturn(false);
        AttributeMap map = new AttributeMap(builder.build(), entity);

        List<AttributeInstance> inserted = new ArrayList<>();
        for (Holder<Attribute> attribute : attributes) {
            inserted.add(map.getInstance(attribute));
        }

        Field attributesField = AttributeMap.class.getDeclaredField("attributes");
        attributesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Holder<Attribute>, AttributeInstance> storedAttributes =
            (Map<Holder<Attribute>, AttributeInstance>)attributesField.get(map);
        List<AttributeInstance> expected = new ArrayList<>();
        for (AttributeInstance instance : storedAttributes.values()) {
            Attribute attribute = instance.getAttribute().value();
            if (attribute.isClientSyncable() && entity.shouldSendAttribute(attribute)) {
                expected.add(instance);
            }
        }
        assertTrue(Attributes.MOVEMENT_SPEED.value().isClientSyncable());
        assertFalse(expected.contains(map.getInstance(Attributes.MOVEMENT_SPEED)));

        Collection<AttributeInstance> first = map.getSyncableAttributes();
        assertEquals(expected, new ArrayList<>(first));
        assertEquals(inserted.size(), storedAttributes.size());

        first.clear();
        Collection<AttributeInstance> second = map.getSyncableAttributes();
        assertEquals(expected.size(), second.size());
        assertEquals(expected, new ArrayList<>(second));
        assertNotSame(first, second);
    }

    @Test
    void includesClientSyncableAttributesWhenEntityIsNull() throws ReflectiveOperationException {
        List<Holder<Attribute>> attributes = List.of(
            Attributes.MAX_HEALTH,
            Attributes.MOVEMENT_SPEED,
            Attributes.FOLLOW_RANGE,
            Attributes.ATTACK_DAMAGE
        );
        AttributeSupplier.Builder builder = AttributeSupplier.builder();
        attributes.forEach(builder::add);
        AttributeMap map = new AttributeMap(builder.build(), null);

        Field attributesField = AttributeMap.class.getDeclaredField("attributes");
        attributesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Holder<Attribute>, AttributeInstance> storedAttributes =
            (Map<Holder<Attribute>, AttributeInstance>)attributesField.get(map);
        List<AttributeInstance> expected = new ArrayList<>();
        for (AttributeInstance instance : storedAttributes.values()) {
            if (instance.getAttribute().value().isClientSyncable()) {
                expected.add(instance);
            }
        }

        assertEquals(expected, new ArrayList<>(map.getSyncableAttributes()));
    }
}
