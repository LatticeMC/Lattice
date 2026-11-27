package org.bukkit.craftbukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

class CraftServerWorldUuidMapParityTestSuite {
    @Test
    void lookupAndDuplicateDetectionUseTheUuidIndexWithoutChangingNameLookup() throws Exception {
        final CraftServer server = allocate(CraftServer.class);
        putField(server, "worlds", new LinkedHashMap<String, World>());
        putField(server, "worldsByUUID", new Object2ObjectOpenHashMap<UUID, World>());

        final UUID uuid = UUID.randomUUID();
        final World first = world("Alpha", uuid);
        final World duplicate = world("Bravo", uuid);

        server.addWorld(first);

        assertSame(first, server.getWorld(uuid));
        assertSame(first, server.getWorld("alpha"));
        assertNull(server.getWorld(UUID.randomUUID()));

        server.addWorld(duplicate);

        assertSame(first, server.getWorld(uuid));
        assertSame(first, server.getWorld("alpha"));
        assertNull(server.getWorld("bravo"));
        assertEquals(1, worlds(server).size());
        assertEquals(1, worldsByUuid(server).size());
    }

    private static World world(final String name, final UUID uuid) {
        final World world = mock(World.class);
        when(world.getName()).thenReturn(name);
        when(world.getUID()).thenReturn(uuid);
        return world;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, World> worlds(final CraftServer server) throws Exception {
        return (Map<String, World>)field("worlds").get(server);
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, World> worldsByUuid(final CraftServer server) throws Exception {
        return (Map<UUID, World>)field("worldsByUUID").get(server);
    }

    private static <T> T allocate(final Class<T> type) throws InstantiationException {
        return type.cast(unsafe().allocateInstance(type));
    }

    private static void putField(final CraftServer server, final String name, final Object value) throws Exception {
        final Field field = field(name);
        unsafe().putObject(server, unsafe().objectFieldOffset(field), value);
    }

    private static Field field(final String name) throws NoSuchFieldException {
        final Field field = CraftServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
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
