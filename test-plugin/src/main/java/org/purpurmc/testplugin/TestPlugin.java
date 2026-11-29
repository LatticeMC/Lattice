package org.purpurmc.testplugin;

import java.util.Locale;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

public class TestPlugin extends JavaPlugin implements Listener {
    private PathfinderBenchmarkCommand pathfinderBenchmark;
    private ItemBenchmarkCommand itemBenchmark;
    private EntityActivationBenchmarkCommand entityActivationBenchmark;
    private EntityStressCommand entityStress;
    private VisibilityBenchmarkCommand visibilityBenchmark;
    private BrainPoiBenchmarkCommand brainPoiBenchmark;
    private EquipmentWorkloadCommand equipmentWorkload;

    @Override
    public void onEnable() {
        this.getServer().getPluginManager().registerEvents(this, this);
        this.pathfinderBenchmark = new PathfinderBenchmarkCommand(this);
        this.itemBenchmark = new ItemBenchmarkCommand(this);
        this.entityActivationBenchmark = new EntityActivationBenchmarkCommand(this);
        this.entityStress = new EntityStressCommand(this);
        this.getServer().getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onEntityRemove(final EntityRemoveEvent event) {
                TestPlugin.this.entityStress.recordRemoval(event);
            }
        }, this);
        this.visibilityBenchmark = new VisibilityBenchmarkCommand(this, this.entityStress);
        this.getServer().getCommandMap().register(
            this.getName().toLowerCase(Locale.ROOT),
            this.pathfinderBenchmark
        );
        this.getServer().getCommandMap().register(
            this.getName().toLowerCase(Locale.ROOT),
            this.itemBenchmark
        );
        this.getServer().getCommandMap().register(
            this.getName().toLowerCase(Locale.ROOT),
            this.entityActivationBenchmark
        );
        this.getServer().getCommandMap().register(
            this.getName().toLowerCase(Locale.ROOT),
            this.entityStress
        );
        this.getServer().getCommandMap().register(
            this.getName().toLowerCase(Locale.ROOT),
            this.visibilityBenchmark
        );
        if (Boolean.getBoolean("lattice.schedulingBenchmark")) {
            final SchedulingBenchmarkCommand benchmark = new SchedulingBenchmarkCommand(this);
            this.getServer().getCommandMap().register(this.getName().toLowerCase(Locale.ROOT), benchmark);
            this.getServer().getPluginManager().registerEvents(benchmark, this);
        }
        if (Boolean.getBoolean("lattice.brainPoiBenchmark")) {
            this.brainPoiBenchmark = new BrainPoiBenchmarkCommand(this);
            this.getServer().getCommandMap().register(this.getName().toLowerCase(Locale.ROOT), this.brainPoiBenchmark);
            this.getServer().getPluginManager().registerEvents(this.brainPoiBenchmark, this);
        }
        if (Boolean.getBoolean("lattice.equipmentWorkload")) {
            this.equipmentWorkload = new EquipmentWorkloadCommand(this);
            this.getServer().getCommandMap().register(this.getName().toLowerCase(Locale.ROOT), this.equipmentWorkload);
        }
    }

    @EventHandler
    public void onPlayerJoin(final PlayerJoinEvent event) {
        if (this.entityActivationBenchmark != null) {
            this.entityActivationBenchmark.onPlayerJoin(event);
        }
    }

    @Override
    public void onDisable() {
        if (this.equipmentWorkload != null) this.equipmentWorkload.shutdown();
        if (this.brainPoiBenchmark != null) this.brainPoiBenchmark.shutdown();
        if (this.pathfinderBenchmark != null) {
            this.pathfinderBenchmark.shutdown();
        }
        if (this.itemBenchmark != null) {
            this.itemBenchmark.shutdown();
        }
        if (this.entityActivationBenchmark != null) {
            this.entityActivationBenchmark.shutdown();
        }
        if (this.entityStress != null) {
            this.entityStress.shutdown();
        }
    }
}
