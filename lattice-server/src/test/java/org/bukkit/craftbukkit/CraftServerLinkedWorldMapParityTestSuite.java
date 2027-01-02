package org.bukkit.craftbukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

class CraftServerLinkedWorldMapParityTestSuite {
    @Test
    void productionConstructorUsesLinkedFastutilWorldMap() throws IOException {
        ClassNode node = new ClassNode();
        try (InputStream bytecode = CraftServer.class.getResourceAsStream("CraftServer.class")) {
            assertNotNull(bytecode);
            new ClassReader(bytecode).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        List<String> constructors = new ArrayList<>();
        node.methods.stream().filter(method -> method.name.equals("<init>")).forEach(method -> {
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                    && field.owner.equals("org/bukkit/craftbukkit/CraftServer") && field.name.equals("worlds")) {
                    AbstractInsnNode previous = field.getPrevious();
                    while (previous != null && previous.getOpcode() < 0) {
                        previous = previous.getPrevious();
                    }
                    if (previous instanceof MethodInsnNode call && call.name.equals("<init>")) {
                        constructors.add(call.owner);
                    }
                }
            }
        });
        assertEquals(List.of("it/unimi/dsi/fastutil/objects/Object2ObjectLinkedOpenHashMap"), constructors);
    }

    @Test
    void productionWorldApisKeepInsertionOrderReplacementAndUuidLookup() throws ReflectiveOperationException {
        CraftServer server = mock(CraftServer.class);
        Map<String, World> worlds = new Object2ObjectLinkedOpenHashMap<>();
        setField(server, "worlds", worlds);
        setField(server, "worldsByUUID", new Object2ObjectOpenHashMap<UUID, World>());
        doCallRealMethod().when(server).addWorld(org.mockito.ArgumentMatchers.any());
        doCallRealMethod().when(server).getWorld(org.mockito.ArgumentMatchers.nullable(String.class));
        doCallRealMethod().when(server).getWorld(org.mockito.ArgumentMatchers.any(UUID.class));
        doCallRealMethod().when(server).getWorlds();
        World first = world("Alpha");
        World second = world("Bravo");
        World replacement = world("ALPHA");

        server.addWorld(first);
        server.addWorld(second);
        server.addWorld(replacement);

        assertEquals(List.of(replacement, second), server.getWorlds());
        assertSame(replacement, server.getWorld("AlPhA"));
        assertSame(replacement, server.getWorld(replacement.getUID()));
        assertNull(server.getWorld(first.getUID()));

        World restored = world("ALPHA", first.getUID());
        server.addWorld(restored);
        assertSame(restored, server.getWorld(first.getUID()));
        assertNull(server.getWorld(replacement.getUID()));
        assertEquals(List.of(restored, second), server.getWorlds());

        List<World> snapshot = server.getWorlds();
        snapshot.clear();
        assertEquals(2, server.getWorlds().size());
        assertNull(server.getWorld("missing"));
        // getWorld(String) retains its public null validation, independently of map support.
        assertThrows(IllegalArgumentException.class, () -> server.getWorld((String)null));
    }

    @Test
    void linkedMapRetainsNullAndRemoveReinsertContractOfOriginalMap() {
        Map<String, String> expected = new LinkedHashMap<>();
        Map<String, String> actual = new Object2ObjectLinkedOpenHashMap<>();
        for (Map<String, String> map : List.of(expected, actual)) {
            map.put("alpha", "first");
            map.put(null, "null-key");
            map.put("bravo", null);
            map.put("alpha", "replacement");
            map.remove(null);
            map.put(null, "reinserted");
        }
        assertEquals(expected, actual);
        assertEquals(new ArrayList<>(expected.entrySet()), new ArrayList<>(actual.entrySet()));
        assertEquals(new ArrayList<>(expected.values()), new ArrayList<>(actual.values()));
    }

    private static World world(String name) {
        return world(name, UUID.randomUUID());
    }

    private static World world(String name, UUID uid) {
        World world = mock(World.class);
        when(world.getName()).thenReturn(name);
        when(world.getUID()).thenReturn(uid);
        return world;
    }

    private static void setField(CraftServer server, String name, Object value) throws ReflectiveOperationException {
        Field field = CraftServer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(server, value);
    }
}
