package org.purpurmc.testplugin;

import java.util.Collections;
import java.util.Locale;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.plugin.java.JavaPlugin;

/** Validates that a visibility A/B trial has the requested runtime and workload. */
final class VisibilityBenchmarkCommand extends Command {
    private final JavaPlugin plugin;
    private final EntityStressCommand entityStress;

    VisibilityBenchmarkCommand(final JavaPlugin plugin, final EntityStressCommand entityStress) {
        super(
            "visibilitybench",
            "Validates an entity-visibility benchmark trial",
            "/visibilitybench check <on|off> <players> <zombies> <villagers>",
            Collections.emptyList()
        );
        this.plugin = plugin;
        this.entityStress = entityStress;
    }

    @Override
    public boolean execute(final CommandSender sender, final String label, final String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("status")) {
            sender.sendMessage("VISIBILITY_BENCH"
                + " enabled=" + Boolean.getBoolean("lattice.nativeEntityVisibilityPrefilter")
                + " minimumPlayers=" + Math.max(0,
                    Integer.getInteger("lattice.nativeEntityVisibilityMinPlayers", 16))
                + " onlinePlayers=" + this.plugin.getServer().getOnlinePlayers().size()
                + " liveEntities=" + this.entityStress.benchmarkLiveCount()
                + this.entityStress.benchmarkPopulationStatus()
                + " nativeAvailable=" + nativeVisibilityAvailable());
            return true;
        }
        if (args.length != 5 || !args[0].equalsIgnoreCase("check")) {
            sender.sendMessage(this.getUsage());
            return false;
        }

        final boolean expectedEnabled;
        final int expectedPlayers;
        final int expectedZombies;
        final int expectedVillagers;
        try {
            expectedEnabled = switch (args[1].toLowerCase(Locale.ROOT)) {
                case "on" -> true;
                case "off" -> false;
                default -> throw new IllegalArgumentException("expected on or off");
            };
            expectedPlayers = positiveInt(args[2], "players");
            expectedZombies = nonNegativeInt(args[3], "zombies");
            expectedVillagers = nonNegativeInt(args[4], "villagers");
        } catch (final IllegalArgumentException exception) {
            sender.sendMessage("Visibilitybench error: " + exception.getMessage());
            return false;
        }

        final boolean enabled = Boolean.getBoolean("lattice.nativeEntityVisibilityPrefilter");
        final int minimumPlayers = Math.max(0,
            Integer.getInteger("lattice.nativeEntityVisibilityMinPlayers", 16));
        final int onlinePlayers = this.plugin.getServer().getOnlinePlayers().size();
        final int liveEntities = this.entityStress.benchmarkLiveCount();
        final int liveZombies = this.entityStress.benchmarkLiveCount(EntityType.ZOMBIE);
        final int liveVillagers = this.entityStress.benchmarkLiveCount(EntityType.VILLAGER);
        final String populationStatus = this.entityStress.benchmarkPopulationStatus();
        final boolean nativeAvailable = nativeVisibilityAvailable();
        final boolean ready = enabled == expectedEnabled
            && onlinePlayers == expectedPlayers
            && liveEntities == expectedZombies + expectedVillagers
            && liveZombies == expectedZombies
            && liveVillagers == expectedVillagers
            && (!enabled || (onlinePlayers >= minimumPlayers && nativeAvailable));

        sender.sendMessage(
            "VISIBILITY_BENCH ready=" + ready
                + " enabled=" + enabled
                + " expectedEnabled=" + expectedEnabled
                + " minimumPlayers=" + minimumPlayers
                + " onlinePlayers=" + onlinePlayers
                + " liveEntities=" + liveEntities
                + populationStatus
                + " expectedZombies=" + expectedZombies
                + " expectedVillagers=" + expectedVillagers
                + " nativeAvailable=" + nativeAvailable
        );
        return ready;
    }

    private static int positiveInt(final String value, final String name) {
        final int parsed = nonNegativeInt(value, name);
        if (parsed == 0) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
        return parsed;
    }

    private static int nonNegativeInt(final String value, final String name) {
        try {
            final int parsed = Integer.parseInt(value);
            if (parsed < 0) {
                throw new IllegalArgumentException(name + " must be >= 0");
            }
            return parsed;
        } catch (final NumberFormatException exception) {
            throw new IllegalArgumentException(name + " must be an integer: " + value);
        }
    }

    private static boolean nativeVisibilityAvailable() {
        try {
            final Class<?> visibility = Class.forName("com.latticemc.lattice.nativelib.NativeEntityVisibility");
            return (boolean) visibility.getMethod("isAvailable").invoke(null);
        } catch (final ReflectiveOperationException | LinkageError exception) {
            return false;
        }
    }
}
