package com.latticemc.lattice.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Random;
import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

class PickupQueryBoundsTestSuite {
    @Test
    void reusesIdenticalImmutableBoundsAndInvalidatesEveryInput() {
        final PickupQueryBounds cache = new PickupQueryBounds();
        final Vec3i reach = new Vec3i(1, 0, 1);
        final AABB source = new AABB(0, 0, 0, 1, 2, 1);
        final AABB first = cache.get(source, reach);
        assertSame(first, cache.get(source, reach));
        assertSame(first, cache.get(new AABB(0, 0, 0, 1, 2, 1), new Vec3i(1, 0, 1)));
        assertNotSame(first, cache.get(source.move(1, 0, 0), reach));
        assertNotSame(first, cache.get(source, reach));
        assertNotSame(first, cache.get(source, new Vec3i(1, 1, 1)));
        assertBits(source.inflate(1, 0, 1), first);
    }

    @Test
    void matchesInflateForDefaultAllayAndChangingReach() {
        final PickupQueryBounds cache = new PickupQueryBounds();
        final Random random = new Random(20261121L);
        for (int i = 0; i < 10000; ++i) {
            final AABB source = new AABB(random.nextDouble() * 100, random.nextDouble() * 100,
                random.nextDouble() * 100, random.nextDouble() * 100,
                random.nextDouble() * 100, random.nextDouble() * 100);
            for (Vec3i reach : new Vec3i[] {new Vec3i(1, 0, 1), new Vec3i(1, 1, 1), new Vec3i(-1, 2, 3)}) {
                assertBits(source.inflate(reach.getX(), reach.getY(), reach.getZ()), cache.get(source, reach));
            }
        }
    }

    @Test
    void preservesSignedZeroAndNonFiniteCoordinates() {
        final PickupQueryBounds cache = new PickupQueryBounds();
        final Vec3i reach = Vec3i.ZERO;
        for (double value : new double[] {0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.longBitsToDouble(0x7ff8000000000001L)}) {
            final AABB bounds = new AABB(value, value, value, value, value, value);
            assertBits(bounds.inflate(0, 0, 0), cache.get(bounds, reach));
        }
    }

    private static void assertBits(final AABB expected, final AABB actual) {
        assertEquals(Double.doubleToRawLongBits(expected.minX), Double.doubleToRawLongBits(actual.minX));
        assertEquals(Double.doubleToRawLongBits(expected.minY), Double.doubleToRawLongBits(actual.minY));
        assertEquals(Double.doubleToRawLongBits(expected.minZ), Double.doubleToRawLongBits(actual.minZ));
        assertEquals(Double.doubleToRawLongBits(expected.maxX), Double.doubleToRawLongBits(actual.maxX));
        assertEquals(Double.doubleToRawLongBits(expected.maxY), Double.doubleToRawLongBits(actual.maxY));
        assertEquals(Double.doubleToRawLongBits(expected.maxZ), Double.doubleToRawLongBits(actual.maxZ));
    }
}
