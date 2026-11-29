package org.purpurmc.testplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Zombie;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class EquipmentWorkloadCommandTest {
    private String previousEnabled;

    @BeforeEach void enableFixture() {
        previousEnabled = System.getProperty("lattice.equipmentWorkload");
        System.setProperty("lattice.equipmentWorkload", "true");
    }

    @AfterEach void restoreProperty() {
        if (previousEnabled == null) System.clearProperty("lattice.equipmentWorkload");
        else System.setProperty("lattice.equipmentWorkload", previousEnabled);
    }

    @Test void fixedRotationVisitsEveryEntityOncePerSixteenTicksIncludingRemainders() {
        for (int count : new int[]{1, 17, 32, 512, 519}) {
            int[] visits = new int[count];
            for (int tick = 0; tick < 16; tick++) {
                int selected = 0;
                for (int index = EquipmentWorkloadCommand.firstIndex(tick); index < count; index += 16) {
                    visits[index]++;
                    selected++;
                }
                if (count == 512) assertEquals(32, selected);
            }
            for (int visitsForEntity : visits) assertEquals(1, visitsForEntity);
        }
    }

    @Test void gridHasTwoBlockSpacingAndMutationUsesFixedFixtureIndex() {
        Set<String> occupied = new HashSet<>();
        for (int index = 0; index < 512; index++) {
            assertTrue(occupied.add(EquipmentWorkloadCommand.x(index) + ":" + EquipmentWorkloadCommand.z(index)));
            assertEquals(512.5 + index % 64 * 2, EquipmentWorkloadCommand.x(index));
            assertEquals(512.5 + index / 64 * 2, EquipmentWorkloadCommand.z(index));
        }
        assertEquals(EquipmentWorkloadCommand.Mutation.COUNT, EquipmentWorkloadCommand.mutationFor(0));
        assertEquals(EquipmentWorkloadCommand.Mutation.COMPONENT, EquipmentWorkloadCommand.mutationFor(1));
        assertEquals(EquipmentWorkloadCommand.Mutation.REPLACE, EquipmentWorkloadCommand.mutationFor(2));
    }

    @Test void stableTickDoesNotVisitEntitiesAndStartResetsAllCounters() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(32);
        assertTrue(fixture.run("start", "churn"));
        fixture.work(16);
        assertTrue(fixture.run("stop"));
        assertTrue(fixture.run("start", "stable"));
        assertTrue(fixture.command.status().contains("workLastServerTick=-1"));
        for (Zombie zombie : fixture.zombies) clearInvocations(zombie);
        for (EquipmentWorkloadCommand.NativeEquipment equipment : fixture.equipment) clearInvocations(equipment);
        fixture.work(20);
        for (Zombie zombie : fixture.zombies) verifyNoInteractions(zombie);
        for (EquipmentWorkloadCommand.NativeEquipment equipment : fixture.equipment) verifyNoInteractions(equipment);
        assertTrue(fixture.command.status().contains("workTicks=20 mutations=0 countChanges=0 componentChanges=0 replacements=0"));
    }

    @Test void churnAlternatesExactlyOnceForEachSelectedEntityAndCountersClose() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(32);
        assertTrue(fixture.run("start", "churn"));
        fixture.work(16);
        assertTrue(fixture.command.status().contains("workTicks=16 mutations=32 countChanges=11 componentChanges=11 replacements=10"));
        fixture.work(16);
        assertTrue(fixture.command.status().contains("workTicks=32 mutations=64 countChanges=22 componentChanges=22 replacements=20"));
        for (int index = 0; index < 32; index++) {
            EquipmentWorkloadCommand.Mutation mutation = EquipmentWorkloadCommand.mutationFor(index);
            InOrder calls = inOrder(fixture.equipment.get(index));
            calls.verify(fixture.equipment.get(index)).mutate(mutation, true);
            calls.verify(fixture.equipment.get(index)).mutate(mutation, false);
        }
    }

    @Test void statusReadsEveryTickAgeOnlyOnDemandAndReportsRangeAndSum() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(32);
        assertTrue(fixture.run("start", "stable"));
        for (EquipmentWorkloadCommand.NativeEquipment equipment : fixture.equipment) clearInvocations(equipment);
        fixture.work(9);
        for (EquipmentWorkloadCommand.NativeEquipment equipment : fixture.equipment) verifyNoInteractions(equipment);
        for (AtomicInteger age : fixture.ages) age.addAndGet(9);
        fixture.ages.get(0).incrementAndGet();
        assertTrue(fixture.command.status().contains("tick=1243 worldGameTime=6009 entityTickAgeDeltaMin=9 entityTickAgeDeltaMax=10 entityTickAgeDeltaSum=289"));
        for (EquipmentWorkloadCommand.NativeEquipment equipment : fixture.equipment) verify(equipment).tickAge();
    }

    @Test void workMarkerAdvancesOnlyWhenTaskRunsAndStatusExposesWorldTimeIndependently() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(32);
        assertTrue(fixture.run("start", "churn"));
        assertTrue(fixture.command.status().contains("workLastServerTick=-1"));
        fixture.work(4);
        assertTrue(fixture.command.status().contains("workTicks=4 mutations=8"));
        assertTrue(fixture.command.status().contains("workLastServerTick=1238 tick=1238 worldGameTime=6004"));

        // An RCON status can observe a new server tick before this scheduler task executes.
        fixture.serverTick.incrementAndGet();
        assertTrue(fixture.command.status().contains("workLastServerTick=1238 tick=1239 worldGameTime=6004"));
        fixture.worldGameTime.incrementAndGet();
        assertTrue(fixture.command.status().contains("workLastServerTick=1238 tick=1239 worldGameTime=6005"));
        fixture.scheduled.getLast().run();
        assertTrue(fixture.command.status().contains("workTicks=5 mutations=10"));
        assertTrue(fixture.command.status().contains("workLastServerTick=1239 tick=1239 worldGameTime=6005"));
    }

    @Test void skippedServerTickFailsBeforeAnotherMutationAndPreservesLastSuccessfulMarker() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(512);
        assertTrue(fixture.run("start", "churn"));
        fixture.work(1);
        fixture.serverTick.incrementAndGet();
        fixture.work(1); // 1235 -> 1237 skips the required 1236 execution.
        String status = fixture.command.status();
        assertTrue(status.contains("prepared=false preparing=false running=false"));
        assertTrue(status.contains("workTicks=1 mutations=32"));
        assertTrue(status.contains("workLastServerTick=1235 tick=1237"));
        assertTrue(status.contains("failure=java.lang.IllegalStateException:_non-consecutive_server_tick:_previous=1235_current=1237"));
        verify(fixture.equipment.get(1), never()).mutate(any(), anyBoolean());
        verify(fixture.tasks.get(1)).cancel();
        for (Zombie zombie : fixture.zombies) verify(zombie).remove();
    }

    @Test void duplicateOrBackwardsServerTickAlsoFailsWithoutCreditingWork() throws Throwable {
        for (int delta : new int[]{0, -1}) {
            Fixture fixture = new Fixture();
            fixture.prepare(32);
            assertTrue(fixture.run("start", "stable"));
            fixture.work(1);
            fixture.serverTick.addAndGet(delta);
            fixture.scheduled.getLast().run();
            String status = fixture.command.status();
            assertTrue(status.contains("prepared=false preparing=false running=false"));
            assertTrue(status.contains("workTicks=1 mutations=0"));
            assertTrue(status.contains("workLastServerTick=1235"));
            assertTrue(status.contains("failure=java.lang.IllegalStateException:_non-consecutive_server_tick:"));
        }
    }

    @Test void rejectsInvalidArgumentsAndConcurrentOperationsWithoutScheduling() throws Throwable {
        Fixture fixture = new Fixture();
        for (String[] args : List.of(new String[]{}, new String[]{"prepare", "0"}, new String[]{"prepare", "-1"},
            new String[]{"prepare", "16385"}, new String[]{"prepare", "bad"}, new String[]{"prepare", "16", "extra"},
            new String[]{"start", "other"}, new String[]{"start", "stable"}, new String[]{"status", "extra"},
            new String[]{"stop", "extra"})) assertFalse(fixture.run(args));
        verifyNoInteractions(fixture.factory);
        assertTrue(fixture.scheduled.isEmpty());
        assertTrue(fixture.run("prepare", "16"));
        assertFalse(fixture.run("prepare", "16"));
        assertFalse(fixture.run("start", "stable"));
        fixture.finishPreparation();
        assertTrue(fixture.run("start", "stable"));
        assertFalse(fixture.run("start", "churn"));
        assertFalse(fixture.run("prepare", "16"));
        assertTrue(fixture.command.status().contains("running=true mode=stable"));
    }

    @Test void explicitPropertyIsRequiredEvenForDirectInvocation() throws Throwable {
        Fixture fixture = new Fixture();
        System.clearProperty("lattice.equipmentWorkload");
        assertFalse(fixture.run("prepare"));
        verifyNoInteractions(fixture.factory);
        verify(fixture.sender).sendMessage(contains("-Dlattice.equipmentWorkload=true is required"));
    }

    @Test void bindingFailureIsReportedBeforeCreatingAnyEntityOrTicket() throws Throwable {
        Fixture fixture = new Fixture();
        when(fixture.factory.create()).thenThrow(new NoSuchMethodException("missing setCount"));
        assertFalse(fixture.run("prepare", "16"));
        assertTrue(fixture.command.status().contains("prepared=false preparing=false running=false"));
        assertTrue(fixture.command.status().contains("failure=java.lang.NoSuchMethodException:_missing_setCount"));
        assertTrue(fixture.zombies.isEmpty());
        assertTrue(fixture.chunks.isEmpty());
        assertTrue(fixture.scheduled.isEmpty());
    }

    @Test void failedEntityBindingCleansPreviouslyCreatedEntitiesAndOwnedTickets() throws Throwable {
        Fixture fixture = new Fixture();
        when(fixture.nativeAccess.bind(any(Zombie.class))).thenThrow(new IllegalStateException("cannot bind entity"));
        assertTrue(fixture.run("prepare", "32"));
        fixture.finishPreparation();
        assertEquals(1, fixture.zombies.size());
        verify(fixture.zombies.getFirst()).remove();
        for (Chunk chunk : fixture.chunks) verify(chunk).removePluginChunkTicket(fixture.plugin);
        assertTrue(fixture.command.status().contains("prepared=false preparing=false running=false"));
        assertTrue(fixture.command.status().contains("spawned=0 tickets=0 failure=java.lang.IllegalStateException:_cannot_bind_entity"));
        verify(fixture.sender).sendMessage(startsWith("equipmentworkload failed java.lang.IllegalStateException"));
    }

    @Test void partialFailedTickCountsOnlySuccessfulMutationsAndStops() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(32);
        doThrow(new IllegalStateException("write failed")).when(fixture.equipment.get(16))
            .mutate(EquipmentWorkloadCommand.Mutation.COMPONENT, true);
        assertTrue(fixture.run("start", "churn"));
        fixture.work(1);
        String status = fixture.command.status();
        assertTrue(status.contains("prepared=false preparing=false running=false"));
        assertTrue(status.contains("workTicks=0 mutations=1 countChanges=1 componentChanges=0 replacements=0"));
        assertTrue(status.contains("workLastServerTick=-1"));
        assertTrue(status.contains("failure=java.lang.IllegalStateException:_write_failed"));
        verify(fixture.tasks.get(1)).cancel();
        for (Zombie zombie : fixture.zombies) verify(zombie).remove();
        fixture.work(1);
        verify(fixture.equipment.getFirst()).mutate(EquipmentWorkloadCommand.Mutation.COUNT, true);
    }

    @Test void stopDuringAsyncLoadCannotRecreateFixtureWhenFutureCompletes() throws Throwable {
        Fixture fixture = new Fixture();
        CompletableFuture<Chunk> pending = new CompletableFuture<>();
        when(fixture.world.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenReturn(pending);
        assertTrue(fixture.run("prepare", "16"));
        fixture.scheduled.getFirst().run();
        assertTrue(fixture.run("stop"));
        Chunk late = mock(Chunk.class);
        pending.complete(late);
        fixture.scheduled.getFirst().run();
        verifyNoInteractions(late);
        verifyNoInteractions(fixture.nativeAccess);
        assertTrue(fixture.command.status().contains("prepared=false preparing=false running=false"));
    }

    @Test void asynchronousChunkFailureDoesNotBecomeReady() throws Throwable {
        Fixture fixture = new Fixture();
        when(fixture.world.getChunkAtAsync(anyInt(), anyInt(), eq(true)))
            .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("load failed")));
        assertTrue(fixture.run("prepare", "16"));
        fixture.scheduled.getFirst().run();
        assertTrue(fixture.command.status().contains("prepared=false preparing=false running=false"));
        assertTrue(fixture.command.status().contains("load_failed"));
        assertTrue(fixture.zombies.isEmpty());
    }

    @Test void shutdownRemovesOnlyOwnedTicketsAndIsIdempotent() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.preExistingTicket = true;
        fixture.prepare(32);
        assertTrue(fixture.run("start", "stable"));
        fixture.command.shutdown();
        fixture.command.shutdown();
        for (Zombie zombie : fixture.zombies) verify(zombie).remove();
        verify(fixture.chunks.getFirst(), never()).removePluginChunkTicket(fixture.plugin);
        for (int index = 1; index < fixture.chunks.size(); index++) verify(fixture.chunks.get(index)).removePluginChunkTicket(fixture.plugin);
        verify(fixture.tasks.get(1)).cancel();
        assertTrue(fixture.command.status().contains("prepared=false preparing=false running=false"));
        assertTrue(fixture.command.status().contains("spawned=0 tickets=0 failure=none"));
    }

    @Test void cleanupContinuesAfterFailureAndRetainsFailedOwnershipForRetry() throws Throwable {
        Fixture fixture = new Fixture();
        fixture.prepare(32);
        doThrow(new IllegalStateException("remove entity failed")).doNothing().when(fixture.zombies.getFirst()).remove();
        when(fixture.chunks.getFirst().removePluginChunkTicket(fixture.plugin))
            .thenThrow(new IllegalStateException("remove ticket failed")).thenReturn(true);
        fixture.command.shutdown();
        for (Zombie zombie : fixture.zombies) verify(zombie).remove();
        for (Chunk chunk : fixture.chunks) verify(chunk).removePluginChunkTicket(fixture.plugin);
        assertTrue(fixture.command.status().contains("spawned=1 tickets=1 failure=java.lang.IllegalStateException:_remove_entity_failed"));
        fixture.command.shutdown();
        verify(fixture.zombies.getFirst(), times(2)).remove();
        verify(fixture.chunks.getFirst(), times(2)).removePluginChunkTicket(fixture.plugin);
        assertTrue(fixture.command.status().contains("spawned=0 tickets=0"));
    }

    private static final class Fixture {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Server server = mock(Server.class);
        final World world = mock(World.class);
        final BukkitScheduler scheduler = mock(BukkitScheduler.class);
        final CommandSender sender = mock(CommandSender.class);
        final EquipmentWorkloadCommand.NativeAccessFactory factory = mock(EquipmentWorkloadCommand.NativeAccessFactory.class);
        final EquipmentWorkloadCommand.NativeAccess nativeAccess = mock(EquipmentWorkloadCommand.NativeAccess.class);
        final List<Zombie> zombies = new ArrayList<>();
        final List<EquipmentWorkloadCommand.NativeEquipment> equipment = new ArrayList<>();
        final List<AtomicInteger> ages = new ArrayList<>();
        final List<Chunk> chunks = new ArrayList<>();
        final List<Runnable> scheduled = new ArrayList<>();
        final List<BukkitTask> tasks = new ArrayList<>();
        final AtomicInteger serverTick = new AtomicInteger(1234);
        final AtomicLong worldGameTime = new AtomicLong(6000);
        final EquipmentWorkloadCommand command;
        boolean preExistingTicket;

        Fixture() throws Throwable {
            when(plugin.getServer()).thenReturn(server);
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(server.getWorlds()).thenReturn(List.of(world));
            when(server.getCurrentTick()).thenAnswer(ignored -> serverTick.get());
            when(world.getGameTime()).thenAnswer(ignored -> worldGameTime.get());
            when(server.getScheduler()).thenReturn(scheduler);
            when(world.getEnvironment()).thenReturn(World.Environment.NORMAL);
            when(world.getMinHeight()).thenReturn(-64);
            when(world.getMaxHeight()).thenReturn(320);
            Block air = mock(Block.class);
            when(air.isEmpty()).thenReturn(true);
            when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(air);
            when(factory.create()).thenReturn(nativeAccess);
            when(world.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenAnswer(invocation -> {
                Chunk chunk = mock(Chunk.class);
                when(chunk.addPluginChunkTicket(plugin)).thenReturn(!preExistingTicket || !chunks.isEmpty());
                chunks.add(chunk);
                return CompletableFuture.completedFuture(chunk);
            });
            when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong())).thenAnswer(invocation -> {
                scheduled.add(invocation.getArgument(1));
                BukkitTask task = mock(BukkitTask.class);
                tasks.add(task);
                return task;
            });
            when(world.spawn(any(Location.class), eq(Zombie.class), eq(CreatureSpawnEvent.SpawnReason.CUSTOM), eq(false), any()))
                .thenAnswer(invocation -> {
                    Zombie zombie = mock(Zombie.class);
                    when(zombie.isValid()).thenReturn(true);
                    // Runtime IDs deliberately differ from the fixture index modulo three.
                    when(zombie.getEntityId()).thenReturn(901 + zombies.size());
                    zombies.add(zombie);
                    Consumer<Zombie> setup = invocation.getArgument(4);
                    setup.accept(zombie);
                    return zombie;
                });
            when(nativeAccess.bind(any(Zombie.class))).thenAnswer(invocation -> {
                EquipmentWorkloadCommand.NativeEquipment bound = mock(EquipmentWorkloadCommand.NativeEquipment.class);
                AtomicInteger age = new AtomicInteger(100);
                when(bound.tickAge()).thenAnswer(ignored -> age.get());
                equipment.add(bound);
                ages.add(age);
                return bound;
            });
            command = new EquipmentWorkloadCommand(plugin, factory, zombie -> {});
        }

        boolean run(String... args) { return command.execute(sender, "equipmentworkload", args); }

        void prepare(int count) throws Throwable {
            assertTrue(run("prepare", Integer.toString(count)));
            finishPreparation();
            assertTrue(command.status().contains("prepared=true preparing=false"));
        }

        void finishPreparation() throws Throwable {
            for (int step = 0; step < 1_000 && command.status().contains("preparing=true"); step++) scheduled.getFirst().run();
            assertFalse(command.status().contains("preparing=true"));
        }

        void work(int ticks) {
            for (int tick = 0; tick < ticks; tick++) {
                serverTick.incrementAndGet();
                worldGameTime.incrementAndGet();
                scheduled.getLast().run();
            }
        }
    }
}
