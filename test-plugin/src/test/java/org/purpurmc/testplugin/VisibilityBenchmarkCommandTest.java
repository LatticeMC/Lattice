package org.purpurmc.testplugin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

import java.util.List;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class VisibilityBenchmarkCommandTest {
    private final String previousEnabled = System.getProperty("lattice.nativeEntityVisibilityPrefilter");
    private final String previousMinimum = System.getProperty("lattice.nativeEntityVisibilityMinPlayers");

    @AfterEach
    void restoreProperties() {
        restore("lattice.nativeEntityVisibilityPrefilter", this.previousEnabled);
        restore("lattice.nativeEntityVisibilityMinPlayers", this.previousMinimum);
    }

    @Test
    void acceptsMatchingDisabledTrialWithoutNativeLibrary() {
        System.setProperty("lattice.nativeEntityVisibilityPrefilter", "false");
        System.setProperty("lattice.nativeEntityVisibilityMinPlayers", "16");

        final VisibilityBenchmarkCommand command = command(16, 900);
        assertTrue(command.execute(mock(CommandSender.class), "visibilitybench",
            new String[]{"check", "off", "16", "500", "400"}));
    }

    @Test
    void statusReportsCurrentModeAndLoad() {
        System.setProperty("lattice.nativeEntityVisibilityPrefilter", "true");
        System.setProperty("lattice.nativeEntityVisibilityMinPlayers", "16");

        final CommandSender sender = mock(CommandSender.class);
        assertTrue(command(16, 900).execute(sender, "visibilitybench", new String[]{"status"}));
        org.mockito.Mockito.verify(sender).sendMessage(org.mockito.ArgumentMatchers.contains(
            "enabled=true minimumPlayers=16 onlinePlayers=16 liveEntities=900"));
    }

    @Test
    void rejectsMismatchedModePlayersOrEntityCount() {
        System.setProperty("lattice.nativeEntityVisibilityPrefilter", "false");
        System.setProperty("lattice.nativeEntityVisibilityMinPlayers", "16");

        final VisibilityBenchmarkCommand command = command(15, 899);
        final CommandSender sender = mock(CommandSender.class);
        assertFalse(command.execute(sender, "visibilitybench", new String[]{"check", "on", "15", "500", "400"}));
        assertFalse(command.execute(sender, "visibilitybench", new String[]{"check", "off", "16", "499", "401"}));
        assertFalse(command.execute(sender, "visibilitybench", new String[]{"check", "off", "15", "500", "400"}));
    }

    @Test
    void rejectsInvalidArguments() {
        final VisibilityBenchmarkCommand command = command(16, 900);
        final CommandSender sender = mock(CommandSender.class);
        assertFalse(command.execute(sender, "visibilitybench", new String[]{"check", "maybe", "16", "500", "400"}));
        assertFalse(command.execute(sender, "visibilitybench", new String[]{"check", "off", "0", "500", "400"}));
    }

    private static VisibilityBenchmarkCommand command(int players, int entities) {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Server server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        final List<Player> online = java.util.stream.IntStream.range(0, players)
            .mapToObj(ignored -> mock(Player.class))
            .toList();
        doReturn(java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(online)))
            .when(server).getOnlinePlayers();

        final EntityStressCommand entityStress = mock(EntityStressCommand.class);
        when(entityStress.benchmarkLiveCount()).thenReturn(entities);
        when(entityStress.benchmarkLiveCount(EntityType.ZOMBIE)).thenReturn(500);
        when(entityStress.benchmarkLiveCount(EntityType.VILLAGER)).thenReturn(400);
        when(entityStress.benchmarkPopulationStatus()).thenReturn(" liveZombies=500 liveVillagers=400 removals=none");
        return new VisibilityBenchmarkCommand(plugin, entityStress);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
