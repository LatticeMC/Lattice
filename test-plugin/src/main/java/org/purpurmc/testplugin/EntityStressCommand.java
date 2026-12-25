package org.purpurmc.testplugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.UUID;
import org.bukkit.Chunk;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Zombie;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Fixed-shape entity workload over a square of plugin-ticketed (force-loaded)
 * chunks: a villager population (default 1000) that ticks AI every tick, plus an
 * optional zombie population, plus bot players driven over the network.
 *
 * <p>Defaults match the villager-movement scenario: 1000 villagers, 0 zombies, a
 * 24x24 chunk square, villagers held static (teleportTicks=0), and automatic
 * cleanup once the hold window elapses. Pass teleportTicks&gt;0 to make villagers
 * teleport around the square, or zombies&gt;0 to add a pathing population. Natural
 * mob spawning and the daylight cycle are pinned so the entity count stays
 * controlled; both game rules are restored on cleanup.</p>
 *
 * <p>The optional layout and game-rule arguments isolate dense push and loot
 * pickup workloads. Unspecified game rules remain unchanged. This command only
 * creates Bukkit entities. Test clients ("bots") must
 * connect through the normal network protocol, e.g.
 * {@code ActivationBenchBotRunner --bots 16}; this class never creates a
 * {@code ServerPlayer} itself.</p>
 */
final class EntityStressCommand extends Command {
    private static final int DEFAULT_ZOMBIES = 2000;
    private static final int DEFAULT_VILLAGERS = 1000;
    private static final int DEFAULT_CHUNK_SIDE = 48;
    private static final int DEFAULT_HOLD_SECONDS = 300;
    private static final int DEFAULT_TELEPORT_TICKS = 0;

    private static final int MAX_ENTITIES = 100_000;
    private static final int MAX_CHUNK_SIDE = 128;
    private static final int MAX_HOLD_SECONDS = 86_400;
    private static final int PREPARE_BATCH = 48;
    private static final long TICKS_PER_SECOND = 20L;

    private static final int PHASE_CHUNKS = 0;
    private static final int PHASE_ZOMBIES = 1;
    private static final int PHASE_VILLAGERS = 2;
    private static final int PHASE_ANIMALS = 3;
    private static final EntityType[] FARM_ANIMAL_TYPES = {
        EntityType.COW, EntityType.SHEEP, EntityType.PIG, EntityType.CHICKEN
    };

    private final JavaPlugin plugin;
    private final List<Entity> entities = new ArrayList<>();
    private final List<Villager> villagers = new ArrayList<>();
    private final List<Chunk> ticketedChunks = new ArrayList<>();
    private final Set<Long> ticketedChunkKeys = new HashSet<>();
    private final Set<UUID> workloadEntityIds = new HashSet<>();
    private final Map<EntityType, EnumMap<EntityRemoveEvent.Cause, Integer>> removals = new EnumMap<>(EntityType.class);

    private BukkitTask prepareTask;
    private BukkitTask teleportTask;
    private BukkitTask finishTask;

    private World world;
    private int chunkSide;
    private int minChunkX;
    private int minChunkZ;
    private int targetZombies;
    private int targetVillagers;
    private int targetAnimals;
    private int teleportTicks;
    private Integer targetCramming;
    private Boolean targetMobGriefing;
    private boolean pickupItems;
    private String layout;
    private long holdSeconds;
    private int spawnedZombies;
    private int spawnedVillagers;
    private int spawnedAnimals;

    private int phase;
    private int phaseIndex;

    private boolean prepared;
    private boolean running;
    private long startedAtNanos;
    private java.util.Random seededRandom;

    private boolean restoreMobSpawning;
    private boolean restoreDaylightCycle;
    private boolean restoreMobGriefing;
    private int restoreMaxEntityCramming;
    private boolean changedMobGriefing;
    private boolean changedMaxEntityCramming;
    private boolean clusteredVillagers;
    private boolean villagerAiEnabled;

    EntityStressCommand(final JavaPlugin plugin) {
        super(
            "entitystress",
            "Runs a fixed-shape entity workload and cleans up automatically",
            "/entitystress <start|status|stop> "
                + "[zombies=2000] [villagers=1000] [chunkSide=24] [holdSeconds=300] "
                + "[teleportTicks=0] [spread|cluster|cluster-ai|cluster-static] "
                + "[maxCramming] [mobGriefing=true|false] [pickupItems=true|false] [animals=0]",
            Collections.emptyList()
        );
        this.plugin = plugin;
    }

    @Override
    public boolean execute(final CommandSender sender, final String commandLabel, final String[] args) {
        if (args.length == 0) {
            sender.sendMessage(this.getUsage());
            return false;
        }
        try {
            return switch (args[0].toLowerCase(Locale.ROOT)) {
                case "start" -> this.start(sender, args);
                case "status" -> this.status(sender);
                case "stop" -> this.stop(sender);
                default -> {
                    sender.sendMessage(this.getUsage());
                    yield false;
                }
            };
        } catch (final IllegalArgumentException exception) {
            sender.sendMessage("Entitystress error: " + exception.getMessage());
            return false;
        }
    }

    private boolean start(final CommandSender sender, final String[] args) {
        if (args.length > 11) {
            sender.sendMessage(this.getUsage());
            return false;
        }
        final int zombies = args.length >= 2 ? nonNegativeInt(args[1], "zombies") : DEFAULT_ZOMBIES;
        final int requestedVillagers = args.length >= 3 ? nonNegativeInt(args[2], "villagers") : DEFAULT_VILLAGERS;
        final int side = args.length >= 4 ? positiveInt(args[3], "chunkSide") : DEFAULT_CHUNK_SIDE;
        final long hold = args.length >= 5 ? positiveLong(args[4], "holdSeconds") : DEFAULT_HOLD_SECONDS;
        final int teleport = args.length >= 6 ? nonNegativeInt(args[5], "teleportTicks") : DEFAULT_TELEPORT_TICKS;
        final String layout = args.length >= 7 ? args[6].toLowerCase(Locale.ROOT) : "spread";
        final Integer maxCramming = args.length >= 8 && !args[7].equalsIgnoreCase("default")
            ? nonNegativeInt(args[7], "maxCramming")
            : null;
        final Boolean mobGriefing = args.length >= 9 && !args[8].equalsIgnoreCase("default")
            ? parseBoolean(args[8], "mobGriefing")
            : null;
        final boolean pickupItems = args.length >= 10 && parseBoolean(args[9], "pickupItems");
        final int animals = args.length >= 11 ? nonNegativeInt(args[10], "animals") : 0;

        if (zombies > MAX_ENTITIES || requestedVillagers > MAX_ENTITIES || animals > MAX_ENTITIES
            || (long) zombies + requestedVillagers + animals > MAX_ENTITIES) {
            throw new IllegalArgumentException("entity counts must be <= " + MAX_ENTITIES);
        }
        if (side > MAX_CHUNK_SIDE) {
            throw new IllegalArgumentException("chunkSide must be <= " + MAX_CHUNK_SIDE);
        }
        if (!layout.equals("spread") && !layout.equals("cluster")
            && !layout.equals("cluster-ai") && !layout.equals("cluster-static")) {
            throw new IllegalArgumentException("layout must be spread, cluster, cluster-ai, or cluster-static");
        }
        if (hold > MAX_HOLD_SECONDS) {
            throw new IllegalArgumentException("holdSeconds must be <= " + MAX_HOLD_SECONDS);
        }

        this.stopInternal();

        final Long seed = Long.getLong("lattice.entityStressSeed");
        this.seededRandom = seed == null ? null : new java.util.Random(seed);

        this.world = this.plugin.getServer().getWorlds().getFirst();
        this.targetZombies = zombies;
        this.targetVillagers = requestedVillagers;
        this.targetAnimals = animals;
        this.chunkSide = side;
        this.holdSeconds = hold;
        this.teleportTicks = teleport;
        this.clusteredVillagers = layout.startsWith("cluster");
        this.targetCramming = maxCramming;
        this.targetMobGriefing = mobGriefing;
        this.pickupItems = pickupItems;
        this.layout = layout;
        this.villagerAiEnabled = layout.equals("cluster-ai");
        this.spawnedZombies = 0;
        this.spawnedVillagers = 0;
        this.spawnedAnimals = 0;
        this.phase = PHASE_CHUNKS;
        this.phaseIndex = 0;
        this.prepared = false;
        this.running = false;

        final Location spawn = this.world.getSpawnLocation();
        final int half = side / 2;
        this.minChunkX = (spawn.getBlockX() >> 4) - half;
        this.minChunkZ = (spawn.getBlockZ() >> 4) - half;

        this.pinGameRules();

        sender.sendMessage(
            "Entitystress preparing: zombies=" + zombies
                + " villagers=" + requestedVillagers
                + " animals=" + animals + " (cow/sheep/pig/chicken mix)"
                + " chunkSquare=" + side + "x" + side + " (" + ((long) side * side) + " chunks)"
                + " holdSeconds=" + hold
                + " teleportTicks=" + teleport
                + " layout=" + layout
                + " maxCramming=" + (maxCramming == null ? "unchanged" : maxCramming)
                + " mobGriefing=" + (mobGriefing == null ? "unchanged" : mobGriefing)
                + " pickupItems=" + pickupItems
                + " world=" + this.world.getName()
        );

        this.prepareTask = this.plugin.getServer().getScheduler()
            .runTaskTimer(this.plugin, this::prepareStep, 2L, 2L);
        return true;
    }

    private void prepareStep() {
        if (this.prepareTask == null) {
            return;
        }
        for (int batch = 0; batch < PREPARE_BATCH; batch++) {
            switch (this.phase) {
                case PHASE_CHUNKS -> {
                    final long total = (long) this.chunkSide * this.chunkSide;
                    if (this.phaseIndex >= total) {
                        this.phase = PHASE_ZOMBIES;
                        this.phaseIndex = 0;
                        continue;
                    }
                    this.ticketChunk(this.phaseIndex);
                    this.phaseIndex++;
                }
                case PHASE_ZOMBIES -> {
                    if (this.phaseIndex >= this.targetZombies) {
                        this.phase = PHASE_VILLAGERS;
                        this.phaseIndex = 0;
                        continue;
                    }
                    this.spawnZombie(this.phaseIndex);
                    this.phaseIndex++;
                }
                default -> {
                    if (this.phaseIndex >= this.targetVillagers) {
                        this.phase = PHASE_ANIMALS;
                        this.phaseIndex = 0;
                        return;
                    }
                    this.spawnVillager();
                    this.phaseIndex++;
                }
                case PHASE_ANIMALS -> {
                    if (this.phaseIndex >= this.targetAnimals) {
                        this.finishPreparation();
                        return;
                    }
                    this.spawnFarmAnimal(this.phaseIndex);
                    this.phaseIndex++;
                }
            }
        }
    }

    private void finishPreparation() {
        this.prepareTask.cancel();
        this.prepareTask = null;
        this.prepared = true;
        this.running = true;
        this.startedAtNanos = System.nanoTime();

        final long holdTicks = this.holdSeconds * TICKS_PER_SECOND;
        if (this.teleportTicks > 0) {
            this.teleportTask = this.plugin.getServer().getScheduler()
                .runTaskTimer(this.plugin, this::teleportVillagers, this.teleportTicks, this.teleportTicks);
        }
        this.finishTask = this.plugin.getServer().getScheduler()
            .runTaskLater(this.plugin, this::finish, holdTicks);

        this.plugin.getLogger().info(
            "Entitystress started: " + this.describe()
        );
        this.plugin.getServer().broadcastMessage(
            "Entitystress started: zombies=" + this.spawnedZombies
                + " villagers=" + this.spawnedVillagers
                + " animals=" + this.spawnedAnimals
                + " chunks=" + this.ticketedChunks.size()
                + " holdSeconds=" + this.holdSeconds
        );
    }

    private void teleportVillagers() {
        if (!this.running) {
            return;
        }
        for (final Villager villager : this.villagers) {
            if (!villager.isValid()) {
                continue;
            }
            final Location target = this.randomLocation();
            try {
                villager.teleport(target);
            } catch (final RuntimeException exception) {
                this.plugin.getLogger().log(Level.WARNING, "Entitystress could not teleport a villager", exception);
            }
        }
    }

    private void finish() {
        this.plugin.getLogger().info("Entitystress finished: " + this.describe());
        this.stopInternal();
    }

    private boolean status(final CommandSender sender) {
        sender.sendMessage("Entitystress " + this.describe());
        return true;
    }

    private boolean stop(final CommandSender sender) {
        this.stopInternal();
        sender.sendMessage("Entitystress stopped and cleaned up");
        return true;
    }

    void shutdown() {
        this.stopInternal();
    }

    // ------------------------------------------------------------ preparation

    private void ticketChunk(final int index) {
        final int cx = this.minChunkX + (index % this.chunkSide);
        final int cz = this.minChunkZ + (index / this.chunkSide);
        final Chunk chunk = this.world.getChunkAt(cx, cz);
        final long key = (((long) chunk.getX()) << 32) ^ (chunk.getZ() & 0xffffffffL);
        if (this.ticketedChunkKeys.add(key)) {
            // Tickets are keyed by plugin. Only remove a ticket this workload
            // actually added, preserving an already-registered one.
            if (chunk.addPluginChunkTicket(this.plugin)) {
                this.ticketedChunks.add(chunk);
            }
        }
    }

    private void spawnZombie(final int index) {
        final Location location = this.locationFor(index);
        final Entity entity = this.world.spawnEntity(
            location, EntityType.ZOMBIE, CreatureSpawnEvent.SpawnReason.CUSTOM
        );
        if (!(entity instanceof Zombie zombie)) {
            entity.remove();
            throw new IllegalStateException("ZOMBIE spawn did not create a Zombie");
        }
        // Keep the population stable for the whole hold window: no despawn,
        // and immune to every damage source (cramming, falls, drowning) so the
        // entity count cannot drift while the measurement is running.
        zombie.setRemoveWhenFarAway(false);
        zombie.setInvulnerable(true);
        if (this.layout.equals("cluster-static")) {
            zombie.setAI(false);
        }
        if (this.pickupItems) {
            zombie.setCanPickupItems(true);
        }
        this.entities.add(zombie);
        this.workloadEntityIds.add(zombie.getUniqueId());
        this.spawnedZombies++;
    }

    private void spawnVillager() {
        final Location location = this.clusteredVillagers
            ? this.clusterLocation(this.spawnedVillagers)
            : this.randomLocation();
        final Entity entity = this.world.spawnEntity(
            location, EntityType.VILLAGER, CreatureSpawnEvent.SpawnReason.CUSTOM
        );
        if (!(entity instanceof Villager villager)) {
            entity.remove();
            throw new IllegalStateException("VILLAGER spawn did not create a Villager");
        }
        villager.setInvulnerable(true);
        villager.setRemoveWhenFarAway(false);
        if (this.pickupItems) {
            villager.setCanPickupItems(true);
        }
        if (this.clusteredVillagers && !this.villagerAiEnabled) {
            villager.setAI(false);
        }
        this.entities.add(villager);
        this.workloadEntityIds.add(villager.getUniqueId());
        this.villagers.add(villager);
        this.spawnedVillagers++;
    }

    private void spawnFarmAnimal(final int index) {
        final EntityType type = FARM_ANIMAL_TYPES[index % FARM_ANIMAL_TYPES.length];
        final Location location = this.clusteredVillagers
            ? this.clusterLocation(index, this.targetAnimals)
            : this.locationFor(index);
        final Entity entity = this.world.spawnEntity(location, type, CreatureSpawnEvent.SpawnReason.CUSTOM);
        if (!(entity instanceof Ageable animal) || !(entity instanceof Mob mob)) {
            entity.remove();
            throw new IllegalStateException(type + " spawn did not create an adult-capable mob");
        }
        animal.setAdult();
        animal.setInvulnerable(true);
        mob.setRemoveWhenFarAway(false);
        if (this.pickupItems) {
            mob.setCanPickupItems(true);
        }
        this.entities.add(animal);
        this.workloadEntityIds.add(animal.getUniqueId());
        this.spawnedAnimals++;
    }

    private Location locationFor(final int index) {
        // Spread deterministically across the chunk square, one entity per
        // chunk before wrapping around, so the load is even rather than
        // clustered by spawn order.
        final int chunkCount = this.chunkSide * this.chunkSide;
        final int ci = index % chunkCount;
        final int cx = this.minChunkX + (ci % this.chunkSide);
        final int cz = this.minChunkZ + (ci / this.chunkSide);
        return this.locationInChunk(cx, cz);
    }

    private Location randomLocation() {
        final java.util.random.RandomGenerator random = this.seededRandom == null ? ThreadLocalRandom.current() : this.seededRandom;
        final int cx = this.minChunkX + random.nextInt(this.chunkSide);
        final int cz = this.minChunkZ + random.nextInt(this.chunkSide);
        return this.locationInChunk(cx, cz);
    }

    private Location clusterLocation(final int index) {
        return this.clusterLocation(index, this.targetVillagers);
    }

    private Location clusterLocation(final int index, final int population) {
        final int width = Math.max(1, (int) Math.ceil(Math.sqrt(population)));
        final double x = this.world.getSpawnLocation().getX() + (index % width - width / 2.0D) * 0.25D;
        final double z = this.world.getSpawnLocation().getZ() + (index / width - width / 2.0D) * 0.25D;
        final Location location = new Location(this.world, x, 0.0D, z);
        location.setY(this.world.getHighestBlockYAt(location) + 1);
        return location;
    }

    private Location locationInChunk(final int cx, final int cz) {
        final java.util.random.RandomGenerator random = this.seededRandom == null ? ThreadLocalRandom.current() : this.seededRandom;
        final double x = (cx << 4) + random.nextDouble() * 16.0D;
        final double z = (cz << 4) + random.nextDouble() * 16.0D;
        final Location location = new Location(this.world, x, 0.0D, z);
        location.setY(this.world.getHighestBlockYAt(location) + 1);
        return location;
    }

    private void pinGameRules() {
        final Boolean mobSpawning = this.world.getGameRuleValue(GameRule.DO_MOB_SPAWNING);
        final Boolean daylight = this.world.getGameRuleValue(GameRule.DO_DAYLIGHT_CYCLE);
        final Boolean mobGriefing = this.world.getGameRuleValue(GameRule.MOB_GRIEFING);
        final Integer cramming = this.world.getGameRuleValue(GameRule.MAX_ENTITY_CRAMMING);
        this.restoreMobSpawning = mobSpawning == null || mobSpawning;
        this.restoreDaylightCycle = daylight == null || daylight;
        this.restoreMobGriefing = mobGriefing == null || mobGriefing;
        this.restoreMaxEntityCramming = cramming == null ? 24 : cramming;

        // No natural spawns: the entity count must be exactly what we created.
        this.world.setGameRule(GameRule.DO_MOB_SPAWNING, false);
        // Freeze at night so zombies survive the whole hold window.
        this.world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        this.changedMobGriefing = this.targetMobGriefing != null;
        if (this.changedMobGriefing) {
            this.world.setGameRule(GameRule.MOB_GRIEFING, this.targetMobGriefing);
        }
        // Zombies path toward players and villagers and clump under the
        // configured cramming limit.
        this.changedMaxEntityCramming = this.targetCramming != null;
        if (this.changedMaxEntityCramming) {
            this.world.setGameRule(GameRule.MAX_ENTITY_CRAMMING, this.targetCramming);
        }
        this.world.setTime(18_000L);
        this.world.setStorm(false);
        this.world.setThundering(false);
    }

    private void restoreGameRules() {
        if (this.world == null) {
            return;
        }
        this.world.setGameRule(GameRule.DO_MOB_SPAWNING, this.restoreMobSpawning);
        this.world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, this.restoreDaylightCycle);
        if (this.changedMobGriefing) {
            this.world.setGameRule(GameRule.MOB_GRIEFING, this.restoreMobGriefing);
            this.changedMobGriefing = false;
        }
        if (this.changedMaxEntityCramming) {
            this.world.setGameRule(GameRule.MAX_ENTITY_CRAMMING, this.restoreMaxEntityCramming);
            this.changedMaxEntityCramming = false;
        }
    }

    // ---------------------------------------------------------------- cleanup

    private void stopInternal() {
        if (this.prepareTask != null) {
            this.prepareTask.cancel();
            this.prepareTask = null;
        }
        if (this.teleportTask != null) {
            this.teleportTask.cancel();
            this.teleportTask = null;
        }
        if (this.finishTask != null) {
            this.finishTask.cancel();
            this.finishTask = null;
        }

        for (final Entity entity : this.entities) {
            try {
                if (entity.isValid()) {
                    entity.remove();
                }
            } catch (final RuntimeException exception) {
                this.plugin.getLogger().log(Level.WARNING, "Entitystress could not remove a workload entity", exception);
            }
        }
        this.entities.clear();
        this.villagers.clear();
        this.workloadEntityIds.clear();
        this.removals.clear();

        for (final Chunk chunk : this.ticketedChunks) {
            try {
                chunk.removePluginChunkTicket(this.plugin);
            } catch (final RuntimeException exception) {
                this.plugin.getLogger().log(Level.WARNING, "Entitystress could not remove a chunk ticket", exception);
            }
        }
        this.ticketedChunks.clear();
        this.ticketedChunkKeys.clear();

        this.restoreGameRules();

        this.world = null;
        this.prepared = false;
        this.running = false;
        this.spawnedZombies = 0;
        this.spawnedVillagers = 0;
        this.spawnedAnimals = 0;
        this.phase = PHASE_CHUNKS;
        this.phaseIndex = 0;
        this.targetCramming = null;
        this.targetMobGriefing = null;
        this.pickupItems = false;
        this.layout = null;
    }

    // ----------------------------------------------------------------- report

    private String describe() {
        final String phaseName = this.prepareTask != null
            ? "preparing(" + this.phaseName() + " " + this.phaseIndex + ")"
            : this.prepared
                ? this.running ? "running" : "prepared"
                : "stopped";
        final double elapsed = this.running
            ? (System.nanoTime() - this.startedAtNanos) / 1_000_000_000.0D
            : 0.0D;
        return "phase=" + phaseName
            + " targetZombies=" + this.targetZombies
            + " spawnedZombies=" + this.spawnedZombies
            + " targetVillagers=" + this.targetVillagers
            + " spawnedVillagers=" + this.spawnedVillagers
            + " targetAnimals=" + this.targetAnimals
            + " spawnedAnimals=" + this.spawnedAnimals
            + " live=" + this.liveCount()
            + this.benchmarkPopulationStatus()
            + " worldEntities=" + (this.world == null ? 0 : this.world.getEntityCount())
            + " chunkSquare=" + this.chunkSide + "x" + this.chunkSide
            + " tickets=" + this.ticketedChunks.size()
            + " loadedChunks=" + this.loadedTicketedChunks()
            + " playersOnline=" + this.plugin.getServer().getOnlinePlayers().size()
            + " layout=" + (this.layout == null ? "spread" : this.layout)
            + " maxCramming=" + (this.targetCramming == null ? "unchanged" : this.targetCramming)
            + " mobGriefing=" + (this.targetMobGriefing == null ? "unchanged" : this.targetMobGriefing)
            + " pickupItems=" + this.pickupItems
            + " elapsedSeconds=" + String.format(Locale.ROOT, "%.3f", elapsed);
    }

    private String phaseName() {
        return switch (this.phase) {
            case PHASE_CHUNKS -> "chunks";
            case PHASE_ZOMBIES -> "zombies";
            case PHASE_VILLAGERS -> "villagers";
            default -> "animals";
        };
    }

    private int loadedTicketedChunks() {
        int loaded = 0;
        for (final Chunk chunk : this.ticketedChunks) {
            if (chunk.isLoaded()) {
                loaded++;
            }
        }
        return loaded;
    }

    private int liveCount() {
        int live = 0;
        for (final Entity entity : this.entities) {
            if (entity.isValid()) {
                live++;
            }
        }
        return live;
    }

    private int liveCount(final EntityType type) {
        int live = 0;
        for (final Entity entity : this.entities) {
            if (entity.getType() == type && entity.isValid()) {
                live++;
            }
        }
        return live;
    }

    private String removalSummary() {
        if (this.removals.isEmpty()) {
            return "none";
        }
        final StringBuilder summary = new StringBuilder();
        for (final Map.Entry<EntityType, EnumMap<EntityRemoveEvent.Cause, Integer>> entityEntry : this.removals.entrySet()) {
            for (final Map.Entry<EntityRemoveEvent.Cause, Integer> causeEntry : entityEntry.getValue().entrySet()) {
                if (!summary.isEmpty()) {
                    summary.append(',');
                }
                summary.append(entityEntry.getKey().name().toLowerCase(Locale.ROOT))
                    .append(':')
                    .append(causeEntry.getKey().name().toLowerCase(Locale.ROOT))
                    .append('=')
                    .append(causeEntry.getValue());
            }
        }
        return summary.toString();
    }

    int benchmarkLiveCount() {
        return this.liveCount();
    }

    int benchmarkLiveCount(final EntityType type) {
        return this.liveCount(type);
    }

    void recordRemoval(final EntityRemoveEvent event) {
        if (!this.workloadEntityIds.contains(event.getEntity().getUniqueId())) {
            return;
        }
        this.removals.computeIfAbsent(event.getEntityType(), ignored -> new EnumMap<>(EntityRemoveEvent.Cause.class))
            .merge(event.getCause(), 1, Integer::sum);
    }

    String benchmarkPopulationStatus() {
        return " liveZombies=" + this.liveCount(EntityType.ZOMBIE)
            + " liveVillagers=" + this.liveCount(EntityType.VILLAGER)
            + " liveCows=" + this.liveCount(EntityType.COW)
            + " liveSheep=" + this.liveCount(EntityType.SHEEP)
            + " livePigs=" + this.liveCount(EntityType.PIG)
            + " liveChickens=" + this.liveCount(EntityType.CHICKEN)
            + " removals=" + this.removalSummary();
    }

    // ------------------------------------------------------------------ parse

    private static int positiveInt(final String value, final String name) {
        final int parsed = parseInt(value, name);
        if (parsed <= 0) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
        return parsed;
    }

    private static int nonNegativeInt(final String value, final String name) {
        final int parsed = parseInt(value, name);
        if (parsed < 0) {
            throw new IllegalArgumentException(name + " must be >= 0");
        }
        return parsed;
    }

    private static long positiveLong(final String value, final String name) {
        final long parsed = parseLong(value, name);
        if (parsed <= 0L) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
        return parsed;
    }

    private static boolean parseBoolean(final String value, final String name) {
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException(name + " must be true or false: " + value);
    }

    private static int parseInt(final String value, final String name) {
        try {
            return Integer.parseInt(value);
        } catch (final NumberFormatException exception) {
            throw new IllegalArgumentException(name + " must be an integer: " + value);
        }
    }

    private static long parseLong(final String value, final String name) {
        try {
            return Long.parseLong(value);
        } catch (final NumberFormatException exception) {
            throw new IllegalArgumentException(name + " must be an integer: " + value);
        }
    }
}
