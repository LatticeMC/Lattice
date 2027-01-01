package org.purpurmc.testplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

class EntityStressSpawnPositionTest {
    @Test
    void actualLocationPathConsumesTwoSeededValuesAndUsesTheInsetForHeightLookup() throws Exception {
        EntityStressCommand command = new EntityStressCommand(mock(JavaPlugin.class));
        World world = mock(World.class);
        Random random = new Random(8097351L);
        Random reference = new Random(8097351L);
        for (String name : new String[] {"world", "seededRandom"}) {
            Field field = EntityStressCommand.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(command, name.equals("world") ? world : random);
        }
        when(world.getHighestBlockYAt(any(Location.class))).thenAnswer(invocation -> {
            Location location = invocation.getArgument(0);
            assertTrue(location.getX() >= -127.5D && location.getX() <= -112.5D);
            assertTrue(location.getZ() >= 112.5D && location.getZ() <= 127.5D);
            return -61;
        });
        Method method = EntityStressCommand.class.getDeclaredMethod("locationInChunk", int.class, int.class);
        method.setAccessible(true);
        Location location = (Location)method.invoke(command, -8, 7);
        assertEquals(EntityStressCommand.coordinateInChunk(-8, reference.nextDouble()), location.getX());
        assertEquals(EntityStressCommand.coordinateInChunk(7, reference.nextDouble()), location.getZ());
        assertEquals(-60.0D, location.getY());
        assertEquals(reference.nextLong(), random.nextLong());
    }

    @Test
    void boundaryFractionsKeepTheLargestFixtureMobInsidePositiveAndNegativeChunks() {
        for (int chunk : new int[] {-1875000, -8, -1, 0, 7, 1874999}) {
            for (double fraction : new double[] {0.0D, 0.5D, Math.nextDown(1.0D)}) {
                double coordinate = EntityStressCommand.coordinateInChunk(chunk, fraction);
                double halfWidth = 0.9F / 2.0D;
                assertTrue(coordinate - halfWidth > (chunk << 4));
                assertTrue(coordinate + halfWidth < (chunk << 4) + 16.0D);
                assertEquals(chunk, ((int)Math.floor(coordinate)) >> 4);
            }
        }
    }

    @Test
    void replayOfMixedSeedEliminatesInitialWallIntersectionsWithoutChangingRandomDrawCount() {
        Random random = new Random(8097351L);
        Random reference = new Random(8097351L);
        int originalIntersections = 0;
        for (int index = 0; index < 768; ++index) {
            int chunkX = -8 + index % 256 % 16;
            int chunkZ = -8 + index % 256 / 16;
            double xFraction = random.nextDouble();
            double zFraction = random.nextDouble();
            double x = EntityStressCommand.coordinateInChunk(chunkX, xFraction);
            double z = EntityStressCommand.coordinateInChunk(chunkZ, zFraction);
            double oldX = (chunkX << 4) + reference.nextDouble() * 16.0D;
            double oldZ = (chunkZ << 4) + reference.nextDouble() * 16.0D;
            double halfWidth = (index % 4 == 3 ? 0.4F : 0.9F) / 2.0D;
            assertTrue(x - halfWidth > (chunkX << 4));
            assertTrue(x + halfWidth < (chunkX << 4) + 16.0D);
            assertTrue(z - halfWidth > (chunkZ << 4));
            assertTrue(z + halfWidth < (chunkZ << 4) + 16.0D);
            if (oldX - halfWidth < -128 || oldX + halfWidth > 128
                || oldZ - halfWidth < -128 || oldZ + halfWidth > 128) {
                originalIntersections++;
            }
        }
        assertTrue(originalIntersections >= 3, "fixed seed must reproduce the old perimeter intersections");
        assertEquals(reference.nextLong(), random.nextLong());
    }
}
