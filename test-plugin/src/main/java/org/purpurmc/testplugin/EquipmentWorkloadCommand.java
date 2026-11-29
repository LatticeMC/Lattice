package org.purpurmc.testplugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Zombie;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** 专用四层 superflat 对照世界中的确定性装备负载，不修改方块、游戏规则或生产实现。 */
final class EquipmentWorkloadCommand extends Command {
    static final int DEFAULT_COUNT = 512;
    static final int MAX_COUNT = 16_384;
    static final int COLUMNS = 64;
    static final int STRIDE = 16;
    private static final int SPAWN_BATCH = 16;
    private static final int MAX_PREPARE_TICKS = 7_200;
    private final JavaPlugin plugin;
    private final NativeAccessFactory accessFactory;
    private final Consumer<Zombie> setup;
    private final List<Zombie> owned = new ArrayList<>();
    private final List<Entry> entries = new ArrayList<>();
    private final List<Chunk> tickets = new ArrayList<>();
    private final List<ChunkPosition> chunkPlan = new ArrayList<>();
    private BukkitTask preparation;
    private BukkitTask workload;
    private CompletableFuture<Chunk> pendingChunk;
    private NativeAccess access;
    private World world;
    private CommandSender reporter;
    private boolean prepared;
    private boolean running;
    private String mode = "none";
    private String failure = "none";
    private int targetCount;
    private int chunkCursor;
    private int prepareTicks;
    private long workTicks;
    private int workLastServerTick = -1;
    private long mutations;
    private long countChanges;
    private long componentChanges;
    private long replacements;

    EquipmentWorkloadCommand(JavaPlugin plugin) {
        this(plugin, MojmapAccess::new, EquipmentWorkloadCommand::configureZombie);
    }

    EquipmentWorkloadCommand(JavaPlugin plugin, NativeAccessFactory accessFactory, Consumer<Zombie> setup) {
        super("equipmentworkload", "Runs a deterministic equipment workload",
            "/equipmentworkload <prepare [count=512]|start stable|start churn|status|stop>", List.of());
        this.plugin = plugin;
        this.accessFactory = accessFactory;
        this.setup = setup;
    }

    @Override
    public boolean execute(CommandSender sender, String label, String[] args) {
        try {
            if (args.length == 0) throw new IllegalArgumentException(getUsage());
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "prepare" -> {
                    if (args.length > 2) throw new IllegalArgumentException(getUsage());
                    prepare(sender, args.length == 2 ? parseCount(args[1]) : DEFAULT_COUNT);
                }
                case "start" -> {
                    if (args.length != 2 || (!args[1].equals("stable") && !args[1].equals("churn"))) {
                        throw new IllegalArgumentException("mode must be stable or churn");
                    }
                    start(sender, args[1]);
                }
                case "status" -> {
                    if (args.length != 1) throw new IllegalArgumentException(getUsage());
                    sender.sendMessage(status());
                }
                case "stop" -> {
                    if (args.length != 1) throw new IllegalArgumentException(getUsage());
                    stopWork();
                    if (preparation != null) {
                        cancelPreparation();
                        try { cleanupOwned(); }
                        catch (RuntimeException error) { fail(error); throw error; }
                    }
                    sender.sendMessage(status());
                }
                default -> throw new IllegalArgumentException(getUsage());
            }
            return true;
        } catch (Throwable error) {
            rethrowFatal(error);
            sender.sendMessage("failed " + error);
            return false;
        }
    }

    static int parseCount(String text) {
        final int count;
        try {
            count = Integer.parseInt(text);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("count must be an integer in 1.." + MAX_COUNT, error);
        }
        if (count < 1 || count > MAX_COUNT) throw new IllegalArgumentException("count must be in 1.." + MAX_COUNT);
        return count;
    }

    static int firstIndex(long tick) { return (int) (tick % STRIDE); }
    static Mutation mutationFor(int fixtureIndex) { return Mutation.values()[Math.floorMod(fixtureIndex, 3)]; }
    static double x(int index) { return 512.5 + index % COLUMNS * 2; }
    static double z(int index) { return 512.5 + index / COLUMNS * 2; }

    private void prepare(CommandSender sender, int count) throws Throwable {
        if (prepared || preparation != null || running || !owned.isEmpty() || !tickets.isEmpty()) {
            throw new IllegalStateException("workload already exists; stop and reuse it, or restart the dedicated server");
        }
        if (!Boolean.getBoolean("lattice.equipmentWorkload")) {
            throw new IllegalStateException("-Dlattice.equipmentWorkload=true is required");
        }
        if (plugin.getServer().getWorlds().isEmpty()) throw new IllegalStateException("main world is unavailable");
        world = plugin.getServer().getWorlds().getFirst();
        if (world.getEnvironment() != World.Environment.NORMAL || world.getMinHeight() > -60 || world.getMaxHeight() <= -58) {
            throw new IllegalStateException("main overworld must contain the fixed y=-60 fixture");
        }
        reporter = sender;
        targetCount = count;
        failure = "none";
        mode = "none";
        chunkCursor = 0;
        prepareTicks = 0;
        chunkPlan.clear();
        // One chunk of ticketed border keeps the entire grid inside the ticking footprint.
        int maxChunkX = ((int) x(Math.min(count, COLUMNS) - 1)) >> 4;
        int maxChunkZ = ((int) z(count - 1)) >> 4;
        for (int cz = 31; cz <= maxChunkZ + 1; cz++) {
            for (int cx = 31; cx <= maxChunkX + 1; cx++) chunkPlan.add(new ChunkPosition(cx, cz));
        }
        try {
            access = accessFactory.create(); // Resolve every server binding before fixture creation.
            preparation = plugin.getServer().getScheduler().runTaskTimer(plugin, this::prepareTick, 1L, 1L);
            sender.sendMessage("equipmentworkload preparing count=" + count + " center="
                + (x(0) + x(Math.min(count, COLUMNS) - 1)) / 2 + ",-60," + (z(0) + z(count - 1)) / 2);
        } catch (Throwable error) {
            fail(error);
            throw error;
        }
    }

    private void prepareTick() {
        if (preparation == null) return;
        try {
            if (++prepareTicks > MAX_PREPARE_TICKS) throw new IllegalStateException("preparation exceeded 7200 ticks");
            if (chunkCursor < chunkPlan.size()) {
                if (pendingChunk == null) {
                    ChunkPosition position = chunkPlan.get(chunkCursor);
                    pendingChunk = world.getChunkAtAsync(position.x(), position.z(), true);
                }
                if (!pendingChunk.isDone()) return;
                Chunk chunk = pendingChunk.join();
                if (chunk == null) throw new IllegalStateException("async chunk load returned null");
                // A plugin already owning this ticket is responsible for removing its original ticket.
                if (chunk.addPluginChunkTicket(plugin)) tickets.add(chunk);
                pendingChunk = null;
                chunkCursor++;
                return;
            }
            for (int batch = 0; batch < SPAWN_BATCH && owned.size() < targetCount; batch++) {
                int index = owned.size();
                int bx = (int) x(index), bz = (int) z(index);
                if (!world.getBlockAt(bx, -60, bz).isEmpty() || !world.getBlockAt(bx, -59, bz).isEmpty()) {
                    throw new IllegalStateException("fixture requires air at " + bx + ",-60," + bz);
                }
                Zombie zombie = world.spawn(new Location(world, x(index), -60, z(index)), Zombie.class,
                    CreatureSpawnEvent.SpawnReason.CUSTOM, false, setup);
                owned.add(zombie); // Retain cleanup ownership even if native binding fails.
                if (!zombie.isValid() || zombie.isDead()) throw new IllegalStateException("fixture spawn was rejected at index " + index);
                NativeEquipment equipment = access.bind(zombie);
                entries.add(new Entry(zombie, equipment, mutationFor(index), equipment.tickAge()));
            }
            if (owned.size() == targetCount) {
                prepared = true;
                cancelPreparation();
                reporter.sendMessage("equipmentworkload ready count=" + entries.size());
            }
        } catch (Throwable error) {
            fail(error);
        }
    }

    private static void configureZombie(Zombie zombie) {
        zombie.setAdult();
        zombie.setAI(false);
        zombie.setPersistent(true);
        zombie.setRemoveWhenFarAway(false);
        zombie.setInvulnerable(true);
        zombie.setShouldBurnInDay(false);
        zombie.setFireTicks(0);
        zombie.setCollidable(false);
        zombie.setGravity(false);
        zombie.setSilent(true);
        zombie.setCanPickupItems(false);
        EntityEquipment equipment = zombie.getEquipment();
        if (equipment == null) throw new IllegalStateException("zombie has no equipment");
        equipment.setItemInMainHand(new ItemStack(Material.STONE, 1));
        equipment.setItemInOffHand(new ItemStack(Material.SHIELD, 1));
        equipment.setHelmet(new ItemStack(Material.IRON_HELMET, 1));
        equipment.setChestplate(new ItemStack(Material.IRON_CHESTPLATE, 1));
        equipment.setLeggings(new ItemStack(Material.IRON_LEGGINGS, 1));
        equipment.setBoots(new ItemStack(Material.IRON_BOOTS, 1));
    }

    private void start(CommandSender sender, String requestedMode) throws Throwable {
        if (!prepared || preparation != null) throw new IllegalStateException("prepare must finish before start");
        if (running) throw new IllegalStateException("workload is already running");
        reporter = sender;
        try {
            for (Entry entry : entries) {
                if (!entry.zombie.isValid() || entry.zombie.isDead()) throw new IllegalStateException("prepared entity is no longer alive");
                entry.ageBaseline = entry.equipment.tickAge();
            }
            workTicks = mutations = countChanges = componentChanges = replacements = 0;
            workLastServerTick = -1;
            failure = "none";
            mode = requestedMode;
            workload = plugin.getServer().getScheduler().runTaskTimer(plugin, this::workTick, 1L, 1L);
            running = true;
            sender.sendMessage("equipmentworkload started mode=" + mode + " count=" + entries.size());
        } catch (Throwable error) {
            fail(error);
            throw error;
        }
    }

    private void workTick() {
        if (!running) return;
        try {
            int serverTick = plugin.getServer().getCurrentTick();
            if (workTicks > 0 && serverTick != workLastServerTick + 1) {
                throw new IllegalStateException("non-consecutive server tick: previous=" + workLastServerTick + " current=" + serverTick);
            }
            if (mode.equals("churn")) {
                for (int index = firstIndex(workTicks); index < entries.size(); index += STRIDE) {
                    Entry entry = entries.get(index);
                    if (!entry.zombie.isValid() || entry.zombie.isDead()) throw new IllegalStateException("selected entity is no longer alive: " + index);
                    entry.equipment.mutate(entry.mutation, !entry.alternate);
                    entry.alternate = !entry.alternate;
                    switch (entry.mutation) {
                        case COUNT -> countChanges++;
                        case COMPONENT -> componentChanges++;
                        case REPLACE -> replacements++;
                    }
                    mutations++;
                }
            }
            workTicks++;
            workLastServerTick = serverTick;
        } catch (Throwable error) {
            fail(error);
        }
    }

    String status() throws Throwable {
        int alive = 0;
        long min = Long.MAX_VALUE, max = Long.MIN_VALUE, sum = 0;
        for (Zombie zombie : owned) if (zombie.isValid() && !zombie.isDead()) alive++;
        for (Entry entry : entries) {
            long delta = (long) entry.equipment.tickAge() - entry.ageBaseline;
            min = Math.min(min, delta);
            max = Math.max(max, delta);
            sum += delta;
        }
        if (entries.isEmpty()) min = max = 0;
        return "equipmentworkload prepared=" + prepared + " preparing=" + (preparation != null)
            + " running=" + running + " mode=" + mode + " count=" + targetCount + " alive=" + alive
            + " workTicks=" + workTicks + " mutations=" + mutations + " countChanges=" + countChanges
            + " componentChanges=" + componentChanges + " replacements=" + replacements
            + " workLastServerTick=" + workLastServerTick + " tick=" + plugin.getServer().getCurrentTick()
            + " worldGameTime=" + (world == null ? -1 : world.getGameTime()) + " entityTickAgeDeltaMin=" + min
            + " entityTickAgeDeltaMax=" + max + " entityTickAgeDeltaSum=" + sum
            + " spawned=" + owned.size() + " tickets=" + tickets.size() + " failure=" + failure;
    }

    private void stopWork() {
        running = false;
        if (workload != null) { workload.cancel(); workload = null; }
    }

    private void cancelPreparation() {
        if (preparation != null) { preparation.cancel(); preparation = null; }
        // Async loading has no callback that can recreate entities or add tickets after cancellation.
        pendingChunk = null;
    }

    private void cleanupOwned() {
        prepared = false;
        RuntimeException error = null;
        for (Iterator<Zombie> iterator = owned.iterator(); iterator.hasNext();) {
            try { iterator.next().remove(); iterator.remove(); }
            catch (RuntimeException failure) { error = collect(error, failure); }
        }
        entries.clear();
        for (Iterator<Chunk> iterator = tickets.iterator(); iterator.hasNext();) {
            try { iterator.next().removePluginChunkTicket(plugin); iterator.remove(); }
            catch (RuntimeException failure) { error = collect(error, failure); }
        }
        if (error != null) throw error;
    }

    private static RuntimeException collect(RuntimeException first, RuntimeException next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    private void fail(Throwable error) {
        rethrowFatal(error);
        stopWork();
        cancelPreparation();
        try { cleanupOwned(); } catch (RuntimeException cleanup) { if (cleanup != error) error.addSuppressed(cleanup); }
        failure = error.toString().replace(' ', '_');
        plugin.getLogger().log(Level.SEVERE, "Equipment workload failed", error);
        if (reporter != null) reporter.sendMessage("equipmentworkload failed " + error);
    }

    private static void rethrowFatal(Throwable error) {
        if (error instanceof VirtualMachineError fatal) throw fatal;
        if (error instanceof ThreadDeath death) throw death;
    }

    void shutdown() {
        stopWork();
        cancelPreparation();
        try { cleanupOwned(); }
        catch (RuntimeException error) {
            failure = error.toString().replace(' ', '_');
            plugin.getLogger().log(Level.SEVERE, "Equipment workload cleanup failed", error);
            if (reporter != null) reporter.sendMessage("equipmentworkload failed " + error);
        }
    }

    enum Mutation { COUNT, COMPONENT, REPLACE }
    private record ChunkPosition(int x, int z) {}
    interface NativeAccessFactory { NativeAccess create() throws Throwable; }
    interface NativeAccess { NativeEquipment bind(Zombie zombie) throws Throwable; }
    interface NativeEquipment {
        int tickAge() throws Throwable;
        void mutate(Mutation mutation, boolean alternate) throws Throwable;
    }

    private static final class Entry {
        final Zombie zombie;
        final NativeEquipment equipment;
        final Mutation mutation;
        int ageBaseline;
        boolean alternate;
        Entry(Zombie zombie, NativeEquipment equipment, Mutation mutation, int ageBaseline) {
            this.zombie = zombie;
            this.equipment = equipment;
            this.mutation = mutation;
            this.ageBaseline = ageBaseline;
        }
    }

    /** 仅使用 Paper/Leaf/Lattice 1.21.11 公共 Mojmap 成员；绑定失败直接使 prepare 失败。 */
    private static final class MojmapAccess implements NativeAccess {
        private final MethodHandle getHandle, getItem, setItem, getCount, setCount, setComponent, copy, tickAge;
        private final Object mainHand, customName, nameA, nameB;

        MojmapAccess() throws Throwable {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> living = Class.forName("net.minecraft.world.entity.LivingEntity");
            Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
            Class<?> slot = Class.forName("net.minecraft.world.entity.EquipmentSlot");
            Class<?> type = Class.forName("net.minecraft.core.component.DataComponentType");
            Class<?> component = Class.forName("net.minecraft.network.chat.Component");
            mainHand = slot.getField("MAINHAND").get(null);
            customName = Class.forName("net.minecraft.core.component.DataComponents").getField("CUSTOM_NAME").get(null);
            nameA = component.getMethod("literal", String.class).invoke(null, "equipment-workload-a");
            nameB = component.getMethod("literal", String.class).invoke(null, "equipment-workload-b");
            getHandle = lookup.unreflect(Class.forName("org.bukkit.craftbukkit.entity.CraftLivingEntity").getMethod("getHandle"))
                .asType(MethodType.methodType(Object.class, Object.class));
            getItem = lookup.unreflect(living.getMethod("getItemBySlot", slot))
                .asType(MethodType.methodType(Object.class, Object.class, Object.class));
            setItem = lookup.unreflect(living.getMethod("setItemSlot", slot, stack))
                .asType(MethodType.methodType(void.class, Object.class, Object.class, Object.class));
            getCount = lookup.unreflect(stack.getMethod("getCount"))
                .asType(MethodType.methodType(int.class, Object.class));
            setCount = lookup.unreflect(stack.getMethod("setCount", int.class))
                .asType(MethodType.methodType(void.class, Object.class, int.class));
            setComponent = lookup.unreflect(stack.getMethod("set", type, Object.class))
                .asType(MethodType.methodType(Object.class, Object.class, Object.class, Object.class));
            copy = lookup.unreflect(stack.getMethod("copy"))
                .asType(MethodType.methodType(Object.class, Object.class));
            tickAge = lookup.unreflectGetter(Class.forName("net.minecraft.world.entity.Entity").getField("tickCount"))
                .asType(MethodType.methodType(int.class, Object.class));
        }

        @Override
        public NativeEquipment bind(Zombie zombie) throws Throwable {
            Object handle = (Object) getHandle.invokeExact((Object) zombie);
            Object first = (Object) getItem.invokeExact(handle, mainHand);
            if ((int) getCount.invokeExact(first) != 1) throw new IllegalStateException("initial mainhand count must equal 1");
            Object ignored = (Object) setComponent.invokeExact(first, customName, nameA);
            Object second = (Object) copy.invokeExact(first); // Setup only; never copied in the measured loop.
            setCount.invokeExact(second, 2);
            ignored = (Object) setComponent.invokeExact(second, customName, nameB);
            return new NativeEquipment() {
                @Override public int tickAge() throws Throwable { return (int) tickAge.invokeExact(handle); }
                @Override public void mutate(Mutation mutation, boolean alternate) throws Throwable {
                    Object expected = mutation == Mutation.REPLACE && !alternate ? second : first;
                    if ((Object) getItem.invokeExact(handle, mainHand) != expected) {
                        throw new IllegalStateException("mainhand identity changed outside the workload");
                    }
                    switch (mutation) {
                        case COUNT -> setCount.invokeExact(first, alternate ? 2 : 1);
                        case COMPONENT -> {
                            Object previous = (Object) setComponent.invokeExact(first, customName, alternate ? nameB : nameA);
                        }
                        case REPLACE -> setItem.invokeExact(handle, mainHand, alternate ? second : first);
                    }
                }
            };
        }
    }
}
