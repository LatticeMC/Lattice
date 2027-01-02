package org.bukkit.craftbukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.bukkit.entity.SpawnCategory;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.craftbukkit.util.CraftSpawnCategory;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

class CraftSpawnLimitArrayParityTestSuite {
    @Test
    void initialLimitArraysRepresentMissingCategoriesWithMinusOne() throws Exception {
        int[] serverLimits = productionLimits(CraftServer.class);
        int[] worldLimits = productionLimits(CraftWorld.class);

        assertEquals(SpawnCategory.values().length, serverLimits.length);
        assertEquals(SpawnCategory.values().length, worldLimits.length);
        assertEquals(-1, serverLimits[SpawnCategory.MONSTER.ordinal()]);
        assertEquals(-1, worldLimits[SpawnCategory.MONSTER.ordinal()]);
    }

    @Test
    void serverKeepsTheMissingAndNullCategoryContract() throws Exception {
        final CraftServer server = allocate(CraftServer.class);
        final int[] limits = limits();
        putField(CraftServer.class, server, "spawnCategoryLimit", limits);

        assertEquals(-1, server.getSpawnLimitUnsafe(null));
        assertEquals(-1, server.getSpawnLimitUnsafe(SpawnCategory.MONSTER));

        limits[SpawnCategory.MONSTER.ordinal()] = 70;
        assertEquals(70, server.getSpawnLimitUnsafe(SpawnCategory.MONSTER));
    }

    @Test
    void reloadStyleOverrideClearsCategoriesThatDoNotHaveLimits() throws Exception {
        final CraftServer server = allocate(CraftServer.class);
        final int[] limits = limits();
        limits[SpawnCategory.MISC.ordinal()] = 999;
        putField(CraftServer.class, server, "spawnCategoryLimit", limits);

        final YamlConfiguration configuration = new YamlConfiguration();
        configuration.set(CraftSpawnCategory.getConfigNameSpawnLimit(SpawnCategory.MONSTER), 70);
        putField(CraftServer.class, server, "configuration", configuration);

        final Method overrideSpawnLimits = CraftServer.class.getDeclaredMethod("overrideSpawnLimits");
        overrideSpawnLimits.setAccessible(true);
        overrideSpawnLimits.invoke(server);

        assertEquals(70, server.getSpawnLimitUnsafe(SpawnCategory.MONSTER));
        assertEquals(-1, server.getSpawnLimitUnsafe(SpawnCategory.MISC));
    }

    @Test
    void worldUsesItsLocalLimitThenFallsBackToServer() throws Exception {
        final CraftServer server = allocate(CraftServer.class);
        final int[] serverLimits = limits();
        serverLimits[SpawnCategory.MONSTER.ordinal()] = 70;
        putField(CraftServer.class, server, "spawnCategoryLimit", serverLimits);

        final CraftWorld world = allocate(CraftWorld.class);
        putField(CraftWorld.class, world, "server", server);
        putField(CraftWorld.class, world, "spawnCategoryLimit", limits());

        assertEquals(-1, world.getSpawnLimitUnsafe(null));
        assertEquals(70, world.getSpawnLimitUnsafe(SpawnCategory.MONSTER));

        world.setSpawnLimit(SpawnCategory.MONSTER, 35);
        assertEquals(35, world.getSpawnLimitUnsafe(SpawnCategory.MONSTER));
    }

    private static int[] limits() {
        final int[] limits = new int[SpawnCategory.values().length];
        Arrays.fill(limits, -1);
        return limits;
    }

    private static int[] productionLimits(final Class<?> type) throws Exception {
        final Method factory = type.getDeclaredMethod("createSpawnCategoryLimits");
        factory.setAccessible(true);
        return (int[])factory.invoke(null);
    }

    private static <T> T allocate(final Class<T> type) throws InstantiationException {
        return type.cast(unsafe().allocateInstance(type));
    }

    private static void putField(final Class<?> type, final Object target, final String name, final Object value) throws Exception {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        unsafe().putObject(target, unsafe().objectFieldOffset(field), value);
    }

    private static Unsafe unsafe() {
        try {
            final Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe)field.get(null);
        } catch (final ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }
}
