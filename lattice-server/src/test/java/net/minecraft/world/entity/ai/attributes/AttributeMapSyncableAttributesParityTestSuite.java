package net.minecraft.world.entity.ai.attributes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AttributeMapSyncableAttributesParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void returnsFilteredMutableSnapshotWithoutChangingTheAttributeMap() {
        List<Holder<Attribute>> attributes = List.of(
            Attributes.MAX_HEALTH,
            Attributes.MOVEMENT_SPEED,
            Attributes.FOLLOW_RANGE,
            Attributes.ATTACK_DAMAGE
        );
        AttributeSupplier.Builder builder = AttributeSupplier.builder();
        attributes.forEach(builder::add);
        AttributeMap map = new AttributeMap(builder.build());

        List<AttributeInstance> expected = new ArrayList<>();
        for (Holder<Attribute> attribute : attributes) {
            AttributeInstance instance = map.getInstance(attribute);
            if (attribute.value().isClientSyncable()) {
                expected.add(instance);
            }
        }

        Collection<AttributeInstance> first = map.getSyncableAttributes();
        assertEquals(expected.size(), first.size());
        assertEquals(Set.copyOf(expected), Set.copyOf(first));

        first.clear();
        Collection<AttributeInstance> second = map.getSyncableAttributes();
        assertEquals(expected.size(), second.size());
        assertNotSame(first, second);
    }
}
