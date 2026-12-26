package org.purpurmc.testplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class EntityStressCensusTest {
    @Test
    void pureMixedLivestockBatchIsValidAndUsesAggregates() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();

        final String report = fixture.census();

        assertTrue(report.startsWith("entitystress census valid=true "), report);
        assertTrue(report.contains("types=cow,1,1,1,1,1|sheep,1,1,1,1,1|pig,1,1,1,1,1|chicken,1,1,1,1,1"));
        assertTrue(report.contains("loadedTargetChunks=1 actualPluginTicketedTargetChunks=1"));
        assertTrue(report.contains("entityChunksTarget=4 entityChunksLoaded=4 entityChunksEntityTicking=4 entityChunksPluginTicketed=4"));
        assertTrue(report.contains("observers=" + fixture.observerId + "," + fixture.worldId + ",1.0,64.0,1.0"));
        for (final UUID id : fixture.entityIds) assertFalse(report.contains(id.toString()));
        verify(fixture.chunk).getPluginChunkTickets();
        verify(fixture.chunk).getLoadLevel();
        verify(fixture.chunk, never()).addPluginChunkTicket(fixture.plugin);
        verify(fixture.chunk, never()).removePluginChunkTicket(fixture.plugin);
        fixture.verifyNoLoads();
    }

    @Test
    void countsEmptyTargetsOnceAndPreservesPreExistingTicketsAcrossMovementAndCleanup() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        fixture.setField("chunkSide", 2);
        final Chunk owned = mock(Chunk.class);
        when(owned.getX()).thenReturn(1);
        when(owned.getLoadLevel()).thenReturn(Chunk.LoadLevel.ENTITY_TICKING);
        when(owned.getPluginChunkTickets()).thenReturn(List.of(fixture.plugin));
        final Chunk outside = mock(Chunk.class);
        when(outside.getX()).thenReturn(2);
        when(fixture.world.isChunkLoaded(1, 0)).thenReturn(true);
        when(fixture.world.getLoadedChunks()).thenReturn(new Chunk[] {outside, owned, fixture.chunk});
        final List<Chunk> cleanup = fixture.field("ticketedChunks");
        cleanup.add(owned);
        final String before = fixture.census();
        assertTrue(before.startsWith("entitystress census valid=false "), before);
        assertTrue(before.contains("targetChunks=4 loadedTargetChunks=2 actualPluginTicketedTargetChunks=2"), before);
        when(fixture.entities.getFirst().getLocation()).thenReturn(new Location(fixture.world, 16.0, 64, 1));
        assertEquals(before, fixture.census());
        verify(outside, never()).getPluginChunkTickets();
        assertEquals(List.of(owned), cleanup);
        fixture.verifyNoLoads();

        // No game rules were pinned in the mock batch; skip registry-backed restoration.
        fixture.setField("world", null);
        fixture.command.shutdown();
        verify(owned).removePluginChunkTicket(fixture.plugin);
        verify(fixture.chunk, never()).removePluginChunkTicket(fixture.plugin);
    }

    @Test
    void rejectsMissingTicketEvenForAnEmptyTargetChunk() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        fixture.setField("chunkSide", 2);
        final Chunk[] chunks = {fixture.chunk, mock(Chunk.class), mock(Chunk.class), mock(Chunk.class)};
        for (int i = 1; i < chunks.length; i++) {
            when(chunks[i].getX()).thenReturn(i & 1);
            when(chunks[i].getZ()).thenReturn(i >> 1);
            when(chunks[i].getPluginChunkTickets()).thenReturn(List.of(fixture.plugin));
            when(fixture.world.isChunkLoaded(i & 1, i >> 1)).thenReturn(true);
        }
        when(fixture.world.getLoadedChunks()).thenReturn(chunks);
        assertTrue(fixture.census().startsWith("entitystress census valid=true "));
        when(chunks[3].getPluginChunkTickets()).thenReturn(List.of());
        fixture.reject();
        fixture.verifyNoLoads();
    }

    @Test
    void rejectsNonPureBatchMissingObserverAndRemovedEntity() throws Exception {
        final Fixture fixture = new Fixture();
        assertTrue(fixture.census().contains("failure=no_prepared_batch"));
        fixture.prepareValidBatch();
        fixture.setField("running", false);
        fixture.reject();
        fixture.setField("running", true);
        fixture.setField("targetAnimals", 3);
        fixture.reject();
        fixture.setField("targetAnimals", 4);
        fixture.setField("targetZombies", 1);
        fixture.reject();
        fixture.setField("targetZombies", 0);
        fixture.setField("targetVillagers", 1);
        fixture.reject();

        fixture.setField("targetVillagers", 0);
        fixture.players.clear();
        fixture.reject();

        fixture.players.add(fixture.observer);
        final EntityRemoveEvent removal = mock(EntityRemoveEvent.class);
        when(removal.getEntity()).thenReturn(fixture.entities.getFirst());
        when(removal.getEntityType()).thenReturn(EntityType.COW);
        when(removal.getCause()).thenReturn(EntityRemoveEvent.Cause.DEATH);
        fixture.command.recordRemoval(removal);
        assertTrue(fixture.reject().contains("removals=cow:death=1"));
    }

    @Test
    void checksEveryTypeCounterAndRejectsIdentityDrift() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        final Ageable cow = fixture.entities.getFirst();
        when(cow.isAdult()).thenReturn(false);
        assertTrue(fixture.reject().contains("cow,1,1,0,1,1"));
        when(cow.isAdult()).thenReturn(true);
        when(cow.hasAI()).thenReturn(false);
        assertTrue(fixture.reject().contains("cow,1,1,1,0,1"));
        when(cow.hasAI()).thenReturn(true);
        when(cow.isAware()).thenReturn(false);
        assertTrue(fixture.reject().contains("cow,1,1,1,1,0"));
        when(cow.isAware()).thenReturn(true);
        when(cow.isValid()).thenReturn(false);
        assertTrue(fixture.reject().contains("live=3"));
        when(cow.isValid()).thenReturn(true);
        when(cow.getType()).thenReturn(EntityType.PIG);
        assertTrue(fixture.reject().contains("pig,1,2,2,2,2"));
        when(cow.getType()).thenReturn(EntityType.COW);
        when(cow.getUniqueId()).thenReturn(fixture.entityIds.get(1));
        assertTrue(fixture.reject().contains("sameBatch=false"));
        when(cow.getUniqueId()).thenReturn(new UUID(0, 45));
        assertTrue(fixture.reject().contains("sameBatch=false"));
    }

    @Test
    void rejectsMissingActualTicketAndNonEntityTickingChunkWithoutLoading() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        final JavaPlugin foreignPlugin = mock(JavaPlugin.class);
        when(fixture.chunk.getPluginChunkTickets()).thenReturn(List.of(foreignPlugin));
        assertTrue(fixture.reject().contains("actualPluginTicketedTargetChunks=0"));
        when(fixture.chunk.getPluginChunkTickets()).thenReturn(List.of(fixture.plugin));
        when(fixture.chunk.getLoadLevel()).thenReturn(Chunk.LoadLevel.TICKING);
        assertTrue(fixture.reject().contains("entityChunksEntityTicking=0"));
        when(fixture.chunk.getLoadLevel()).thenReturn(Chunk.LoadLevel.ENTITY_TICKING);
        when(fixture.world.isChunkLoaded(0, 0)).thenReturn(false);
        assertTrue(fixture.reject().contains("loadedTargetChunks=0"));
        when(fixture.world.getLoadedChunks()).thenReturn(new Chunk[0]);
        assertTrue(fixture.reject().contains("entityChunksLoaded=0"));
        fixture.verifyNoLoads();
    }

    @Test
    void rejectsOutOfBoundsAndWrongWorldEvenAtMatchingCoordinates() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        final Ageable cow = fixture.entities.getFirst();
        when(cow.getLocation()).thenReturn(new Location(fixture.world, -0.1, 64, 0));
        assertTrue(fixture.reject().contains("entityChunksTarget=3"));
        final World other = mock(World.class);
        when(other.getUID()).thenReturn(new UUID(1, 1));
        when(cow.getLocation()).thenReturn(new Location(other, 1, 64, 1));
        when(cow.getWorld()).thenReturn(other);
        assertTrue(fixture.reject().contains("sameWorldEntities=3"));
        fixture.verifyNoLoads();
    }

    @Test
    void ageDigestUsesNaturalUuidOrderAndTicksLivedMinusGameTimeInput() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        // UUID.compareTo compares signed longs, unlike lexical ordering of UUID strings.
        final String expectedInput = "80000000-0000-0000-0000-000000000003/pig/-5900\n"
            + "00000000-0000-0000-0000-000000000001/sheep/-5900\n"
            + "00000000-0000-0000-0000-000000000002/chicken/-5900\n"
            + "00000000-0000-0000-0000-000000000004/cow/-5900\n";
        final String expectedDigest = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(expectedInput.getBytes(StandardCharsets.UTF_8))
        );

        assertTrue(fixture.census().contains("ageDigest=" + expectedDigest));
        when(fixture.world.getGameTime()).thenReturn(6100L);
        for (final Ageable animal : fixture.entities) when(animal.getTicksLived()).thenReturn(200);
        when(fixture.entities.getFirst().getLocation()).thenReturn(new Location(fixture.world, 15.5, 65, 1));
        final String moved = fixture.census();
        assertTrue(moved.contains("valid=true"));
        assertTrue(moved.contains("ageDigest=" + expectedDigest));
        when(fixture.entities.getFirst().getTicksLived()).thenReturn(199);
        assertFalse(fixture.census().contains("ageDigest=" + expectedDigest));
    }

    @Test
    void ordersObserversAcrossWorldsAndRejectsOversizedReplies() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        final Player other = mock(Player.class);
        final World otherWorld = mock(World.class);
        when(other.getUniqueId()).thenReturn(new UUID(Long.MIN_VALUE, 0));
        when(otherWorld.getUID()).thenReturn(new UUID(0, 21));
        when(other.getWorld()).thenReturn(otherWorld);
        when(other.getLocation()).thenReturn(new Location(otherWorld, -1.25, 60, 2));
        fixture.players.add(other);
        final String report = fixture.census();
        assertTrue(report.contains("valid=true"));
        assertTrue(report.contains("observers=" + other.getUniqueId() + "," + otherWorld.getUID()
            + ",-1.25,60.0,2.0|" + fixture.observerId));
        fixture.players.remove(fixture.observer);
        assertTrue(fixture.reject().contains("sameWorldObserver=false"));
        for (int i = 0; i < 50; i++) fixture.players.add(fixture.observer);
        assertEquals("entitystress census valid=false failure=response_too_long", fixture.census());
    }

    @Test
    void failsClosedBeforeSamplingDuringRecordingAndOnTicketErrors() throws Exception {
        final Fixture fixture = new Fixture();
        fixture.prepareValidBatch();
        assertTrue(fixture.benchmark.execute(mock(CommandSender.class), "schedulingbench", new String[] {"start", "20", "5"}));
        assertTrue(fixture.reject().contains("failure=measurement_window_or_unknown"));
        verifyNoInteractions(fixture.world, fixture.chunk);

        final Fixture broken = new Fixture();
        broken.prepareValidBatch();
        when(broken.chunk.getPluginChunkTickets()).thenThrow(new IllegalStateException("bad\nvalid=true"));
        final String failure = broken.reject();
        assertTrue(failure.endsWith("failure=IllegalStateException"));
        assertFalse(failure.contains("valid=true"));
    }

    private static final class Fixture {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Server server = mock(Server.class);
        final World world = mock(World.class);
        final Chunk chunk = mock(Chunk.class);
        final Player observer = mock(Player.class);
        final List<Player> players = new ArrayList<>(List.of(observer));
        final UUID worldId = UUID.fromString("00000000-0000-0000-0000-000000000020");
        final UUID observerId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        final List<UUID> entityIds = List.of(
            UUID.fromString("00000000-0000-0000-0000-000000000004"),
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            UUID.fromString("80000000-0000-0000-0000-000000000003"),
            UUID.fromString("00000000-0000-0000-0000-000000000002")
        );
        final List<Ageable> entities = new ArrayList<>();
        final EntityStressCommand command;
        final SchedulingBenchmarkCommand benchmark;

        Fixture() {
            when(plugin.getServer()).thenReturn(server);
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(plugin.getName()).thenReturn("TestPlugin");
            doReturn(players).when(server).getOnlinePlayers();
            final CommandMap commands = mock(CommandMap.class);
            when(server.getCommandMap()).thenReturn(commands);
            benchmark = new SchedulingBenchmarkCommand(plugin, () -> 0L, () -> 0L, () -> 0L);
            when(commands.getCommand("testplugin:schedulingbench")).thenReturn(benchmark);
            when(server.createCommandSender(any())).thenAnswer(invocation -> {
                final Consumer<Component> feedback = invocation.getArgument(0);
                final CommandSender sender = mock(CommandSender.class);
                doAnswer(call -> {
                    feedback.accept(Component.text(call.<String>getArgument(0)));
                    return null;
                }).when(sender).sendMessage(anyString());
                return sender;
            });
            when(world.getUID()).thenReturn(worldId);
            when(world.getGameTime()).thenReturn(6000L);
            when(world.isChunkLoaded(0, 0)).thenReturn(true);
            when(world.getLoadedChunks()).thenReturn(new Chunk[] {chunk});
            when(chunk.getPluginChunkTickets()).thenReturn(List.of(plugin));
            when(chunk.getX()).thenReturn(0);
            when(chunk.getZ()).thenReturn(0);
            when(chunk.getLoadLevel()).thenReturn(Chunk.LoadLevel.ENTITY_TICKING);
            when(observer.getUniqueId()).thenReturn(observerId);
            when(observer.getWorld()).thenReturn(world);
            when(observer.getLocation()).thenReturn(new Location(world, 1.0, 64.0, 1.0));
            command = new EntityStressCommand(plugin);
        }

        void prepareValidBatch() throws Exception {
            setField("world", world);
            setField("batchId", UUID.fromString("00000000-0000-0000-0000-000000000099"));
            setField("prepared", true);
            setField("running", true);
            setField("targetZombies", 0);
            setField("targetVillagers", 0);
            setField("targetAnimals", 4);
            setField("chunkSide", 1);
            setField("minChunkX", 0);
            setField("minChunkZ", 0);
            final Set<UUID> idSet = field("workloadEntityIds");
            final Set<Long> keys = field("ticketedChunkKeys");
            keys.add(0L); // Already ticketed by this plugin, but not owned by this job.
            final EntityType[] types = {EntityType.COW, EntityType.SHEEP, EntityType.PIG, EntityType.CHICKEN};
            for (int index = 0; index < types.length; index++) {
                final Ageable animal = mock(Ageable.class);
                final UUID id = entityIds.get(index);
                when(animal.getUniqueId()).thenReturn(id);
                when(animal.getType()).thenReturn(types[index]);
                when(animal.isValid()).thenReturn(true);
                when(animal.getWorld()).thenReturn(world);
                when(animal.getTicksLived()).thenReturn(100);
                when(animal.getLocation()).thenReturn(new Location(world, index + 1.0, 64.0, 1.0));
                when(animal.isAdult()).thenReturn(true);
                when(animal.hasAI()).thenReturn(true);
                when(animal.isAware()).thenReturn(true);
                entities.add(animal);
                idSet.add(id);
            }
            final List<Entity> entityList = field("entities");
            entityList.addAll(entities);
        }

        @SuppressWarnings("unchecked")
        private <T> T field(final String name) throws Exception {
            final Field field = EntityStressCommand.class.getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(command);
        }

        String census() {
            final CommandSender sender = mock(CommandSender.class);
            assertTrue(command.execute(sender, "entitystress", new String[] {"census"}));
            final ArgumentCaptor<String> reply = ArgumentCaptor.forClass(String.class);
            verify(sender).sendMessage(reply.capture());
            return reply.getValue();
        }

        String reject() {
            final String report = census();
            assertTrue(report.startsWith("entitystress census valid=false "), report);
            return report;
        }

        void verifyNoLoads() {
            verify(world, never()).getChunkAt(anyInt(), anyInt());
            verify(world, never()).getChunkAt(any(Location.class));
            verify(world, never()).loadChunk(anyInt(), anyInt());
            for (final Ageable animal : entities) verify(animal, never()).getChunk();
        }

        void setField(final String name, final Object value) throws Exception {
            final Field field = EntityStressCommand.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(command, value);
        }
    }
}
