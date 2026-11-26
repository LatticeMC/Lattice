package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableList;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class EntityPassengerListParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void emptyPassengerFastPathPreservesEmptyListBehavior() {
        final Entity entity = mock(Entity.class, CALLS_REAL_METHODS);
        final Entity passenger = mock(Entity.class);
        entity.passengers = Entity.EMPTY_PASSENGERS;

        assertFalse(entity.isVehicle());
        assertTrue(entity.canAddPassenger(passenger));
        assertNull(entity.getFirstPassenger());
        assertFalse(entity.hasPassenger(passenger));
        assertEquals(0, entity.getIndirectPassengers().spliterator().getExactSizeIfKnown());
        assertEquals(1, entity.getSelfAndPassengers().count());
        assertEquals(1, entity.getPassengersAndSelf().count());
        assertFalse(entity.hasExactlyOnePlayerPassenger());

        entity.passengers = ImmutableList.of(passenger);
        assertTrue(entity.isVehicle());
        assertFalse(entity.canAddPassenger(passenger));
        assertSame(passenger, entity.getFirstPassenger());
        assertTrue(entity.hasPassenger(passenger));
    }
}
