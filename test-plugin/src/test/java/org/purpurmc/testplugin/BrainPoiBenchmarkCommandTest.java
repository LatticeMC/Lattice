package org.purpurmc.testplugin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldType;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Villager;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BrainPoiBenchmarkCommandTest {
    private String oldProperty;

    @BeforeEach void enableFixture() {
        oldProperty = System.getProperty("lattice.brainPoiBenchmark");
        System.setProperty("lattice.brainPoiBenchmark", "true");
    }

    @AfterEach void restoreFixtureProperty() {
        if (oldProperty == null) System.clearProperty("lattice.brainPoiBenchmark");
        else System.setProperty("lattice.brainPoiBenchmark", oldProperty);
    }

    @Test void attachesSavedEntitiesByEnclosureAndUuidWithoutChangingThem() throws Exception {
        Fixture fixture = new Fixture();
        List<Villager> expected = fixture.villagers();
        List<Villager> unordered = new ArrayList<>(expected);
        Collections.reverse(unordered);
        when(fixture.world.getEntitiesByClass(Villager.class)).thenReturn(unordered);

        assertTrue(fixture.attach());
        var order = inOrder(fixture.world);
        order.verify(fixture.world).getChunkAt(13, 13);
        order.verify(fixture.world).getEntitiesByClass(Villager.class);
        Field imported = BrainPoiBenchmarkCommand.class.getDeclaredField("villagers");
        imported.setAccessible(true);
        assertEquals(expected, imported.get(fixture.command));
        assertTrue(fixture.command.status().contains("state=ready phase=work spawned=2000 live=2000"));
        assertTrue(fixture.command.status().contains("tickets=676"));
        verify(fixture.world, never()).setTime(anyLong());
        for (Villager villager : expected) {
            verify(villager, never()).remove();
            verify(villager, never()).setAI(anyBoolean());
            verify(villager, never()).teleport(any(Location.class));
        }

        assertFalse(fixture.attach());
        verify(fixture.chunk, times(676)).addPluginChunkTicket(fixture.plugin);
        CreatureSpawnEvent spawn = mock(CreatureSpawnEvent.class);
        when(spawn.getEntity()).thenReturn(expected.getFirst());
        when(spawn.getSpawnReason()).thenReturn(CreatureSpawnEvent.SpawnReason.VILLAGE_DEFENSE);
        fixture.command.onSpawn(spawn);
        verify(spawn).setCancelled(true);
        fixture.command.shutdown();
        verify(fixture.chunk, times(676)).removePluginChunkTicket(fixture.plugin);
    }

    @Test void rejectsMissingSavedPopulationAndReleasesTickets() {
        Fixture fixture = new Fixture();
        when(fixture.world.getEntitiesByClass(Villager.class)).thenReturn(List.of());
        assertFalse(fixture.attach());
        verify(fixture.sender).sendMessage(contains("requires exactly 2000 villagers, got 0"));
        assertTrue(fixture.command.status().contains("state=idle"));
        assertTrue(fixture.command.status().contains("tickets=0"));
        verify(fixture.chunk, times(676)).removePluginChunkTicket(fixture.plugin);
    }

    @Test void rejectsAnUnbalancedEnclosureWithoutImportingAnyEntities() throws Exception {
        Fixture fixture = new Fixture();
        List<Villager> villagers = fixture.villagers();
        when(villagers.getFirst().getLocation()).thenReturn(new Location(fixture.world,
            BrainPoiBenchmarkCommand.originX(1) + 3, -60, BrainPoiBenchmarkCommand.originZ(1) + 3));
        when(fixture.world.getEntitiesByClass(Villager.class)).thenReturn(villagers);
        assertFalse(fixture.attach());
        verify(fixture.sender).sendMessage(contains("group 0 requires 80 villagers, got 79"));
        assertTrue(fixture.command.status().contains("spawned=0 live=0"));
        assertTrue(fixture.command.status().contains("tickets=0"));
    }

    @Test void rejectsANonFlatWorldBeforeLoadingChunks() {
        Fixture fixture = new Fixture();
        when(fixture.world.getWorldType()).thenReturn(WorldType.NORMAL);
        assertFalse(fixture.attach());
        verify(fixture.world, never()).getChunkAt(anyInt(), anyInt());
        verifyNoInteractions(fixture.chunk);
    }

    @Test void readsInheritedBrainPrioritiesAndCachesOnlyTheField() throws Exception {
        Map<String, Long> values = new HashMap<>();
        Map<Class<?>, Field> fields = new HashMap<>();
        PriorityVillager handle = new PriorityVillager();
        handle.activatedPriority = 20;
        BrainPoiBenchmarkCommand.recordBrainPriority(handle, values, fields);
        handle.activatedPriority = 1;
        BrainPoiBenchmarkCommand.recordBrainPriority(handle, values, fields);
        assertEquals(1L, values.get("brainPriorityOne").longValue());
        assertEquals(1L, values.get("brainPriorityOther").longValue());
        assertEquals(1L, values.get("brainPriorityMin").longValue());
        assertEquals(20L, values.get("brainPriorityMax").longValue());
        assertEquals(1, fields.size());
        assertEquals(PriorityEntity.class, fields.get(PriorityVillager.class).getDeclaringClass());
        assertEquals(1, handle.activatedPriority);
    }

    @Test void missingBrainPriorityIsUnsupportedAndCached() throws Exception {
        Map<String, Long> values = new HashMap<>();
        Map<Class<?>, Field> fields = new HashMap<>();
        BrainPoiBenchmarkCommand.recordBrainPriority(new Object(), values, fields);
        BrainPoiBenchmarkCommand.recordBrainPriority(new Object(), values, fields);
        assertEquals(Map.of("brainPriorityUnsupported", 2L), values);
        assertTrue(fields.containsKey(Object.class));
        assertNull(fields.get(Object.class));
    }

    @Test void incompatibleBrainPriorityFieldFailsInsteadOfBecomingUnsupported() {
        Map<String, Long> values = new HashMap<>();
        Map<Class<?>, Field> fields = new HashMap<>();
        assertThrows(IllegalArgumentException.class,
            () -> BrainPoiBenchmarkCommand.recordBrainPriority(new InvalidPriorityEntity(), values, fields));
        assertTrue(values.isEmpty());
    }

    private static class PriorityEntity {
        public int activatedPriority;
    }

    private static final class PriorityVillager extends PriorityEntity {}

    private static final class InvalidPriorityEntity {
        public String activatedPriority = "invalid";
    }

    private static final class Fixture {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final World world = mock(World.class);
        final Chunk chunk = mock(Chunk.class);
        final CommandSender sender = mock(CommandSender.class);
        final BrainPoiBenchmarkCommand command;

        Fixture() {
            Server server = mock(Server.class);
            when(plugin.getServer()).thenReturn(server);
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(server.getWorld("world")).thenReturn(world);
            when(world.getWorldType()).thenReturn(WorldType.FLAT);
            when(world.getChunkAt(anyInt(), anyInt())).thenReturn(chunk);
            when(world.getGameTime()).thenReturn(12345L);
            command = new BrainPoiBenchmarkCommand(plugin);
        }

        boolean attach() {
            return command.execute(sender, "brainpoibench", new String[]{"attach"});
        }

        List<Villager> villagers() {
            List<Villager> villagers = new ArrayList<>();
            for (int group = 0; group < BrainPoiBenchmarkCommand.GROUPS; group++) {
                for (int slot = 0; slot < BrainPoiBenchmarkCommand.PER_GROUP; slot++) {
                    Villager villager = mock(Villager.class);
                    when(villager.getUniqueId()).thenReturn(new UUID(0, 1L + group * BrainPoiBenchmarkCommand.PER_GROUP + slot));
                    when(villager.getLocation()).thenReturn(new Location(world,
                        BrainPoiBenchmarkCommand.originX(group) + 3, -60, BrainPoiBenchmarkCommand.originZ(group) + 3));
                    when(villager.getWorld()).thenReturn(world);
                    when(villager.isValid()).thenReturn(true);
                    villagers.add(villager);
                }
            }
            return villagers;
        }
    }
}
