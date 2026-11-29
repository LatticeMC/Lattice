package net.minecraft.world.entity;

import com.sun.management.ThreadMXBean;
import io.papermc.paper.event.entity.EntityEquipmentChangedEvent;
import io.papermc.paper.plugin.manager.PaperPluginManagerImpl;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.function.IntFunction;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import sun.misc.Unsafe;

/**
 * 装备追踪的独立生产路径微基准。一个 scan op 是一次真实 detectEquipmentUpdates，
 * mutation op 包括该 tick 的可选变更。global case 的 op 以名称及 metadata 为准。
 * 准备、反射链接、世界/事件夹具初始化均不计时，测量区间没有 Mockito。
 * baseline 必须显式指定 baselineJar；新追踪 API 只在准备阶段通过 MethodHandle 使用。
 */
public final class LeavesEquipmentTrackingBenchmark {
    private static final String PREFIX = "leavesEquipBench.";
    private static final int ESCAPE_MASK = 1023;
    private static final Object[] ESCAPES = new Object[ESCAPE_MASK + 1];
    private static final Unsafe UNSAFE = unsafe();
    private static final Component NAME_A = Component.literal("equipment-benchmark-a");
    private static final Component NAME_B = Component.literal("equipment-benchmark-b");
    private static volatile long sink;
    private static MethodHandle setTracking;
    private static EventEnvironment events;
    private static AttributeSupplier attributeSupplier;

    private LeavesEquipmentTrackingBenchmark() {
    }

    @FunctionalInterface
    private interface Batch {
        long run();
    }

    private record Case(String name, IntFunction<Batch> prepare) {
    }

    private record Measurement(double ns, double cpuNs, double bytes, long checksum) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            throw new IllegalArgumentException("Use -DleavesEquipBench.case/warmup/samples/rounds/output/baselineJar");
        }
        int warmup = positive("warmup", 10);
        int samples = positive("samples", 9);
        int rounds = positive("rounds", 100_000);
        long minimumWarmup = System.getProperty(PREFIX + "warmup") == null ? 750_000_000L : 0L;
        ThreadMXBean bean = measurementBean();
        printSources();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        linkTracking();
        attributeSupplier = LivingEntity.createLivingAttributes().add(Attributes.ATTACK_DAMAGE).add(Attributes.ATTACK_SPEED).build();
        events = new EventEnvironment();
        List<Case> cases = new ArrayList<>();
        scanCases(cases);
        globalCases(cases);
        String filter = System.getProperty(PREFIX + "case", "all");
        List<Case> selected = cases.stream().filter(test -> selected(test.name(), filter)).toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("No cases match " + PREFIX + "case=" + filter);
        }
        metadata(warmup, minimumWarmup, samples, rounds, selected.size());
        String output = System.getProperty(PREFIX + "output");
        try (BufferedWriter csv = output == null ? null : Files.newBufferedWriter(Path.of(output), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            write(csv, "case,sample,ns_op,cpu_ns_op,bytes_op,checksum");
            for (Case test : selected) {
                benchmark(bean, test, rounds, warmup, minimumWarmup, samples, csv);
            }
        } finally {
            events.close();
            org.apache.logging.log4j.LogManager.shutdown();
        }
        System.err.println("LEAVES_EQUIP_SINK " + sink);
    }

    private static void metadata(int warmup, long minimumWarmup, int samples, int rounds, int cases) {
        System.err.printf(Locale.ROOT,
            "LEAVES_EQUIP_CONFIG variant=%s warmup_batches=%d minimum_warmup_ms=%d samples=%d rounds=%d cases=%d%n",
            System.getProperty(PREFIX + "baselineJar") == null ? "candidate" : "baseline", warmup,
            minimumWarmup / 1_000_000, samples, rounds, cases);
        System.err.println("LEAVES_EQUIP_LIMITS isolated microbenchmark; cannot infer production dirty-tick share or workload-weighted benefit");
        System.err.println("LEAVES_EQUIP_FIXTURE real LivingEntity.detectEquipmentUpdates/comparison/attribute handling/Bukkit copies/PaperEventManager/packet construction/snapshot update; no Mockito");
        System.err.println("LEAVES_EQUIP_FIXTURE Unsafe initializes only fields reached by this path; unenchanted equipment; full means all eight EquipmentSlot values occupied");
        System.err.println("LEAVES_EQUIP_FIXTURE Bukkit Server is a narrow JDK Proxy for getPluginManager/isPrimaryThread/isStopping; real no-listener PaperEventManager runs including its thread check; proxy check cost included");
        System.err.println("LEAVES_EQUIP_FIXTURE ServerLevel.getChunkSource is real; only ServerChunkCache.sendToTrackingPlayers is replaced by packet capture; tracking-player iteration, serialization and network I/O excluded");
        System.err.println("LEAVES_EQUIP_OP scan: one tick including scheduled mutation; pct uses evenly distributed deterministic ticks; one/full mutate MAINHAND only");
        System.err.println("LEAVES_EQUIP_OP scan.fleet-stable: one real detect call; deterministic rotation across 256 distinct prepared entities; shared event environment with zero events/packets; final snapshot validation/checksum excluded from timing");
        System.err.println("LEAVES_EQUIP_OP count-roundtrip: setCount(7),setCount(8),detect with no net diff; count-toggle/component-toggle/replace-prebuilt create a real diff on each selected tick");
        System.err.println("LEAVES_EQUIP_OP global roundtrip: two writes; equipment-lifecycle: ctor,set,clear; equipment-set-clear: two calls; ctor/copy escape-array stores included");
        System.err.println("LEAVES_EQUIP_LIMITS tracked global cases attach a real EntityEquipment owner before timing; untracked cases use detached standalone objects; baseline has no subscriptions");
    }

    private static void printSources() throws Exception {
        String baseline = System.getProperty(PREFIX + "baselineJar");
        Path expected = baseline == null ? null : Path.of(baseline).toRealPath();
        for (Class<?> type : List.of(LivingEntity.class, EntityEquipment.class, ItemStack.class, PatchedDataComponentMap.class)) {
            var source = type.getProtectionDomain().getCodeSource().getLocation();
            System.err.println("LEAVES_EQUIP_SOURCE " + type.getName() + " " + source);
            if (expected != null && !expected.equals(Path.of(source.toURI()).toRealPath())) {
                throw new IllegalStateException("Baseline class not loaded from " + expected + ": " + type.getName());
            }
        }
    }

    private static void linkTracking() throws ReflectiveOperationException {
        if (System.getProperty(PREFIX + "baselineJar") != null) {
            // 明确 baseline 且 printSources 核对来源后才允许不存在新 API。
            setTracking = null;
        } else {
            // candidate 缺 API 必须失败；不得把探测失败当作旧路径运行成功。
            setTracking = MethodHandles.publicLookup().findVirtual(EntityEquipment.class, "lattice$setTracking",
                MethodType.methodType(void.class, boolean.class));
        }
    }

    private static void tracking(EntityEquipment equipment, boolean enabled) {
        if (setTracking != null) {
            try {
                setTracking.invokeExact(equipment, enabled);
            } catch (Throwable failure) {
                throw new IllegalStateException("Cannot initialize equipment tracking", failure);
            }
        }
    }

    private enum Mutation {
        COUNT_ROUNDTRIP("count-roundtrip"), COUNT_TOGGLE("count-toggle"), COMPONENT_TOGGLE("component-toggle"),
        REPLACE_PREBUILT("replace-prebuilt");

        private final String label;

        Mutation(String label) {
            this.label = label;
        }
    }

    private static void scanCases(List<Case> cases) {
        for (String shape : List.of("empty", "one", "full")) {
            cases.add(new Case("scan.stable." + shape, count -> new ScanBatch(count, shape, null, 0)));
        }
        for (String shape : List.of("empty", "one", "full")) {
            cases.add(new Case("scan.fleet-stable." + shape + "/entities-256", count -> new FleetScanBatch(count, shape)));
        }
        for (String shape : List.of("one", "full")) {
            for (Mutation mutation : Mutation.values()) {
                for (int percent : new int[] {0, 1, 10, 50, 100}) {
                    cases.add(new Case("scan.mutation." + shape + "." + mutation.label + ".pct" + percent,
                        count -> new ScanBatch(count, shape, mutation, percent)));
                }
            }
        }
    }

    private static final class FleetScanBatch implements Batch {
        private static final int FLEET_SIZE = 256;
        private final int count;
        private final ScanBatch[] members = new ScanBatch[FLEET_SIZE];

        private FleetScanBatch(int count, String shape) {
            this.count = count;
            for (int i = 0; i < this.members.length; i++) {
                // 复用完整真实夹具的准备过程；不在计时循环中调用单实体 run 的断言和全槽检查。
                this.members[i] = new ScanBatch(0, shape, null, 0);
            }
            ESCAPES[0] = this.members;
            events.primaryChecks = 0;
        }

        @Override
        public long run() {
            for (int i = 0; i < this.count; i++) {
                this.members[i & (FLEET_SIZE - 1)].entity.detectEquipmentUpdates();
            }
            return this.count;
        }

        private long validateAndChecksum(long checksum) {
            // 整批完成后再读取所有最终快照与发送计数，校验不计入每次扫描的成本。
            if (events.primaryChecks != 0) {
                throw new IllegalStateException("Stable fleet unexpectedly dispatched events: " + events.primaryChecks);
            }
            for (int i = 0; i < this.members.length; i++) {
                ScanBatch member = this.members[i];
                if (member.source.packets != 0 || member.source.slotChecksum != 0) {
                    throw new IllegalStateException("Stable fleet unexpectedly sent equipment packets for entity " + i);
                }
                checksum = 31L * checksum + i + 17L * member.source.packets + member.source.slotChecksum;
                for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                    ItemStack current = member.equipment.get(slot);
                    ItemStack snapshot = member.previous.get(slot);
                    if (!ItemStack.matches(current, snapshot)) {
                        throw new IllegalStateException("Stable fleet snapshot disagrees for entity " + i + ": " + slot);
                    }
                    checksum = 31L * checksum + slot.ordinal() + snapshot.getCount();
                }
            }
            return checksum;
        }
    }

    private static final class ScanBatch implements Batch {
        private final int count;
        private final int percent;
        private final Mutation mutation;
        private final ScanEntity entity;
        private final EntityEquipment equipment;
        private final EnumMap<EquipmentSlot, ItemStack> previous = new EnumMap<>(EquipmentSlot.class);
        private final CaptureChunkSource source;
        private final ItemStack first;
        private final ItemStack replacement;

        private ScanBatch(int count, String shape, Mutation mutation, int percent) {
            this.count = count;
            this.percent = percent;
            this.mutation = mutation;
            this.entity = allocate(ScanEntity.class);
            this.equipment = new EntityEquipment();
            tracking(this.equipment, true);
            for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                this.previous.put(slot, ItemStack.EMPTY);
            }
            if (!shape.equals("empty")) {
                this.equipment.set(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 8));
            }
            if (shape.equals("full")) {
                this.equipment.set(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
                this.equipment.set(EquipmentSlot.FEET, new ItemStack(Items.LEATHER_BOOTS));
                this.equipment.set(EquipmentSlot.LEGS, new ItemStack(Items.LEATHER_LEGGINGS));
                this.equipment.set(EquipmentSlot.CHEST, new ItemStack(Items.LEATHER_CHESTPLATE));
                this.equipment.set(EquipmentSlot.HEAD, new ItemStack(Items.LEATHER_HELMET));
                this.equipment.set(EquipmentSlot.BODY, new ItemStack(Items.LEATHER_HORSE_ARMOR));
                this.equipment.set(EquipmentSlot.SADDLE, new ItemStack(Items.SADDLE));
            }
            this.first = this.equipment.get(EquipmentSlot.MAINHAND);
            this.replacement = new ItemStack(Items.DIRT, 8);
            if (mutation == Mutation.COMPONENT_TOGGLE) {
                this.first.set(DataComponents.CUSTOM_NAME, NAME_A);
            }
            for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                this.previous.put(slot, this.equipment.get(slot).copy());
            }
            setField(LivingEntity.class, "equipment", this.entity, this.equipment);
            setField(LivingEntity.class, "lastEquipmentItems", this.entity, this.previous);
            setField(LivingEntity.class, "attributes", this.entity, new AttributeMap(attributeSupplier, this.entity));
            ServerLevel level = allocate(ServerLevel.class);
            this.source = allocate(CaptureChunkSource.class);
            setField(ServerLevel.class, "chunkSource", level, this.source);
            setField(Entity.class, "level", this.entity, level);
            CraftLivingEntity bukkit = allocate(CraftLivingEntity.class);
            setField(CraftEntity.class, "entity", bukkit, this.entity);
            setField(Entity.class, "bukkitEntity", this.entity, bukkit);
            // 首次 scan 只建立 clean 状态，不把首 tick 初始化混入 steady-state。
            this.entity.detectEquipmentUpdates();
            if (this.source.packets != 0) {
                throw new IllegalStateException("Initial snapshot must match the equipment");
            }
            events.primaryChecks = 0;
        }

        @Override
        public long run() {
            int accumulator = 0;
            int mutations = 0;
            for (int i = 0; i < this.count; i++) {
                accumulator += this.percent;
                if (accumulator >= 100) {
                    accumulator -= 100;
                    mutations++;
                    switch (this.mutation) {
                        case COUNT_ROUNDTRIP -> {
                            this.first.setCount(7);
                            this.first.setCount(8);
                        }
                        case COUNT_TOGGLE -> this.first.setCount((mutations & 1) == 0 ? 8 : 7);
                        case COMPONENT_TOGGLE -> this.first.set(DataComponents.CUSTOM_NAME, (mutations & 1) == 0 ? NAME_A : NAME_B);
                        case REPLACE_PREBUILT -> this.equipment.set(EquipmentSlot.MAINHAND,
                            (mutations & 1) == 0 ? this.first : this.replacement);
                    }
                }
                this.entity.detectEquipmentUpdates();
            }
            long expectedPackets = this.mutation == null || this.mutation == Mutation.COUNT_ROUNDTRIP ? 0 : mutations;
            if (this.source.packets != expectedPackets || events.primaryChecks != expectedPackets) {
                throw new IllegalStateException("Production path mismatch: packets=" + this.source.packets
                    + ", events=" + events.primaryChecks + ", expected=" + expectedPackets);
            }
            long checksum = 31L * this.count + mutations + 17L * this.source.packets + this.source.slotChecksum;
            for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                ItemStack current = this.equipment.get(slot);
                if (!ItemStack.matches(current, this.previous.get(slot))) {
                    throw new IllegalStateException("Production equipment snapshot was not updated: " + slot);
                }
                checksum = 31L * checksum + current.getCount();
            }
            return checksum;
        }
    }

    /** 不覆盖被测方法、slot 读取、属性读取或 Bukkit entity 读取。构造体从不执行。 */
    private static final class ScanEntity extends LivingEntity {
        private ScanEntity() {
            super(EntityType.ARMOR_STAND, null);
        }

        @Override
        public HumanoidArm getMainArm() {
            return HumanoidArm.RIGHT;
        }

        @Override
        public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
            throw new AssertionError("Damage is outside the equipment benchmark path");
        }
    }

    /** 仅替换网络发送边界，实体扫描及包构造保持生产实现。 */
    private static final class CaptureChunkSource extends ServerChunkCache {
        private long packets;
        private long slotChecksum;

        private CaptureChunkSource() {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
        }

        @Override
        public void sendToTrackingPlayers(Entity entity, Packet<? super ClientGamePacketListener> packet) {
            if (!(packet instanceof ClientboundSetEquipmentPacket equipment)) {
                throw new IllegalStateException("Unexpected equipment packet: " + packet.getClass());
            }
            this.packets++;
            for (var slot : equipment.getSlots()) {
                this.slotChecksum += 31L * slot.getFirst().ordinal() + slot.getSecond().getCount();
            }
            ESCAPES[(int)this.packets & ESCAPE_MASK] = packet;
        }
    }

    /** 真实 PaperPluginManagerImpl -> PaperEventManager，无监听器，Server 只提供已核对的调用。 */
    private static final class EventEnvironment implements AutoCloseable {
        private final Server server;
        private long primaryChecks;

        private EventEnvironment() throws Exception {
            if (Bukkit.getServer() != null) {
                throw new IllegalStateException("Equipment benchmark requires its own isolated JVM with no Bukkit server");
            }
            if (EntityEquipmentChangedEvent.getHandlerList().getRegisteredListeners().length != 0) {
                throw new IllegalStateException("Equipment benchmark requires no registered event listeners");
            }
            PaperPluginManagerImpl manager = allocate(PaperPluginManagerImpl.class);
            this.server = (Server)Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[] {Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPluginManager" -> manager;
                    case "isPrimaryThread" -> {
                        this.primaryChecks++;
                        yield true;
                    }
                    case "isStopping" -> false;
                    case "toString" -> "EquipmentBenchmarkServer";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new AssertionError("Uninitialized Bukkit fixture method: " + method);
                });
            Class<?> eventManagerType = Class.forName("io.papermc.paper.plugin.manager.PaperEventManager");
            Constructor<?> constructor = eventManagerType.getDeclaredConstructor(Server.class);
            constructor.setAccessible(true);
            setField(PaperPluginManagerImpl.class, "paperEventManager", manager, constructor.newInstance(this.server));
            // Bukkit.setServer 还读取构建版本信息；隔离夹具只安装本次事件调用所需的 server。
            setField(Bukkit.class, "server", null, this.server);
        }

        @Override
        public void close() {
            if (Bukkit.getServer() != this.server) {
                throw new IllegalStateException("Bukkit server changed during the benchmark");
            }
            setField(Bukkit.class, "server", null, null);
        }
    }

    private static void globalCases(List<Case> cases) {
        cases.add(new Case("global.item-ctor", count -> () -> {
            long checksum = 0;
            for (int i = 0; i < count; i++) {
                ItemStack stack = new ItemStack(Items.STONE, 8);
                ESCAPES[i & ESCAPE_MASK] = stack;
                checksum += stack.getCount();
            }
            return checksum;
        }));
        cases.add(new Case("global.component-map-ctor", count -> () -> {
            long checksum = 0;
            for (int i = 0; i < count; i++) {
                PatchedDataComponentMap map = new PatchedDataComponentMap(Items.STONE.components());
                ESCAPES[i & ESCAPE_MASK] = map;
                checksum += map.getOrDefault(DataComponents.MAX_STACK_SIZE, 0);
            }
            return checksum;
        }));
        cases.add(new Case("global.equipment-ctor", count -> () -> {
            long checksum = 0;
            for (int i = 0; i < count; i++) {
                EntityEquipment equipment = new EntityEquipment();
                ESCAPES[i & ESCAPE_MASK] = equipment;
                checksum += equipment.isEmpty() ? 1 : 0;
            }
            return checksum;
        }));
        for (boolean tracked : new boolean[] {false, true}) {
            String label = tracked ? "tracked" : "untracked";
            cases.add(new Case("global.item-copy." + label, count -> {
                OwnedStack owned = new OwnedStack(tracked);
                owned.stack.set(DataComponents.CUSTOM_NAME, NAME_A);
                return () -> {
                    long checksum = 0;
                    for (int i = 0; i < count; i++) {
                        ItemStack copy = owned.stack.copy();
                        ESCAPES[i & ESCAPE_MASK] = copy;
                        checksum += copy.getCount();
                    }
                    return checksum;
                };
            }));
            cases.add(new Case("global.item-setCount-roundtrip." + label, count -> {
                OwnedStack owned = new OwnedStack(tracked);
                return () -> {
                    long checksum = 0;
                    for (int i = 0; i < count; i++) {
                        owned.stack.setCount(7);
                        owned.stack.setCount(8);
                        checksum += owned.stack.getCount();
                    }
                    return checksum;
                };
            }));
            cases.add(new Case("global.item-component-set-roundtrip." + label, count -> {
                OwnedStack owned = new OwnedStack(tracked);
                owned.stack.set(DataComponents.CUSTOM_NAME, NAME_A);
                return () -> {
                    long checksum = 0;
                    for (int i = 0; i < count; i++) {
                        owned.stack.set(DataComponents.CUSTOM_NAME, NAME_B);
                        owned.stack.set(DataComponents.CUSTOM_NAME, NAME_A);
                        checksum += owned.stack.get(DataComponents.CUSTOM_NAME) == NAME_A ? 1 : 0;
                    }
                    return checksum;
                };
            }));
            cases.add(new Case("global.component-map-set-roundtrip." + label, count -> {
                OwnedStack owned = new OwnedStack(tracked);
                PatchedDataComponentMap map = (PatchedDataComponentMap)owned.stack.getComponents();
                map.set(DataComponents.CUSTOM_NAME, NAME_A);
                return () -> {
                    long checksum = 0;
                    for (int i = 0; i < count; i++) {
                        map.set(DataComponents.CUSTOM_NAME, NAME_B);
                        map.set(DataComponents.CUSTOM_NAME, NAME_A);
                        checksum += map.get(DataComponents.CUSTOM_NAME) == NAME_A ? 1 : 0;
                    }
                    return checksum;
                };
            }));
            cases.add(new Case("global.equipment-set-clear." + label, count -> {
                EntityEquipment equipment = new EntityEquipment();
                tracking(equipment, tracked);
                ItemStack stack = new ItemStack(Items.STONE, 8);
                equipment.set(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
                return () -> {
                    long checksum = 0;
                    for (int i = 0; i < count; i++) {
                        equipment.set(EquipmentSlot.MAINHAND, stack);
                        checksum += equipment.get(EquipmentSlot.MAINHAND).getCount();
                        equipment.clear();
                    }
                    ESCAPES[0] = equipment;
                    return checksum;
                };
            }));
        }
        cases.add(new Case("global.equipment-lifecycle-detached", count -> {
            ItemStack stack = new ItemStack(Items.STONE, 8);
            return () -> {
                long checksum = 0;
                for (int i = 0; i < count; i++) {
                    // 生产默认构造策略也属于全局负担；这里不在计时中调用可选新 API。
                    EntityEquipment equipment = new EntityEquipment();
                    equipment.set(EquipmentSlot.MAINHAND, stack);
                    checksum += equipment.get(EquipmentSlot.MAINHAND).getCount();
                    equipment.clear();
                    ESCAPES[i & ESCAPE_MASK] = equipment;
                }
                return checksum;
            };
        }));
    }

    private static final class OwnedStack {
        private final ItemStack stack = new ItemStack(Items.STONE, 8);
        @SuppressWarnings("unused")
        private final EntityEquipment owner;

        private OwnedStack(boolean tracked) {
            if (tracked) {
                this.owner = new EntityEquipment();
                tracking(this.owner, true);
                this.owner.set(EquipmentSlot.MAINHAND, this.stack);
            } else {
                this.owner = null;
            }
        }
    }

    private static void benchmark(ThreadMXBean bean, Case test, int operations, int warmup,
                                  long minimumWarmup, int samples, BufferedWriter csv) throws IOException {
        long warmupStart = System.nanoTime();
        int warmed = 0;
        do {
            sink = test.prepare().apply(operations).run();
            warmed++;
        } while (warmed < warmup || System.nanoTime() - warmupStart < minimumWarmup);
        System.err.printf(Locale.ROOT, "LEAVES_EQUIP_CASE %s operations=%d warmup_batches=%d%n", test.name(), operations, warmed);
        double[] wall = new double[samples];
        double[] cpu = new double[samples];
        double[] bytes = new double[samples];
        Long checksum = null;
        for (int sample = 0; sample < samples; sample++) {
            Batch batch = test.prepare().apply(operations);
            Measurement measured = measure(bean, batch, operations);
            if (checksum != null && checksum.longValue() != measured.checksum()) {
                throw new IllegalStateException("Unstable checksum for " + test.name());
            }
            checksum = measured.checksum();
            wall[sample] = measured.ns();
            cpu[sample] = measured.cpuNs();
            bytes[sample] = measured.bytes();
            write(csv, row(test.name(), Integer.toString(sample), measured));
        }
        write(csv, row(test.name(), "median", new Measurement(median(wall), median(cpu), median(bytes), checksum)));
    }

    private static Measurement measure(ThreadMXBean bean, Batch batch, int operations) {
        long thread = Thread.currentThread().threadId();
        long startBytes = bean.getThreadAllocatedBytes(thread);
        long startCpu = bean.getCurrentThreadCpuTime();
        long start = System.nanoTime();
        long checksum = batch.run();
        long elapsed = System.nanoTime() - start;
        long cpu = bean.getCurrentThreadCpuTime() - startCpu;
        long bytes = bean.getThreadAllocatedBytes(thread) - startBytes;
        if (batch instanceof FleetScanBatch fleet) {
            checksum = fleet.validateAndChecksum(checksum);
        }
        sink = checksum;
        return new Measurement(elapsed / (double)operations, cpu / (double)operations, bytes / (double)operations, checksum);
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isThreadAllocatedMemorySupported() || !bean.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Current-thread CPU and allocation measurements must be supported");
        }
        bean.setThreadAllocatedMemoryEnabled(true);
        bean.setThreadCpuTimeEnabled(true);
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled()
            || bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) < 0 || bean.getCurrentThreadCpuTime() < 0) {
            throw new IllegalStateException("CPU/allocation measurement could not be enabled");
        }
        return bean;
    }

    private static int positive(String key, int fallback) {
        int value = Integer.parseInt(System.getProperty(PREFIX + key, Integer.toString(fallback)));
        if (value <= 0) {
            throw new IllegalArgumentException(PREFIX + key + " must be positive");
        }
        return value;
    }

    private static boolean selected(String name, String filter) {
        for (String prefix : filter.split(",")) {
            if (prefix.trim().equals("all") || name.startsWith(prefix.trim())) {
                return true;
            }
        }
        return false;
    }

    private static String row(String name, String sample, Measurement result) {
        return String.format(Locale.ROOT, "%s,%s,%.6f,%.6f,%.6f,%d", name, sample,
            result.ns(), result.cpuNs(), result.bytes(), result.checksum());
    }

    private static void write(BufferedWriter csv, String row) throws IOException {
        System.out.println(row);
        if (csv != null) {
            csv.write(row);
            csv.newLine();
            csv.flush();
        }
    }

    private static double median(double[] values) {
        Arrays.sort(values);
        return values[values.length / 2];
    }

    private static Unsafe unsafe() {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe)field.get(null);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static <T> T allocate(Class<T> type) {
        try {
            return type.cast(UNSAFE.allocateInstance(type));
        } catch (InstantiationException failure) {
            throw new IllegalStateException("Cannot allocate benchmark fixture " + type.getName(), failure);
        }
    }

    private static void setField(Class<?> owner, String name, Object instance, Object value) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(instance, value);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot initialize benchmark fixture " + owner.getName() + "." + name, failure);
        }
    }
}
