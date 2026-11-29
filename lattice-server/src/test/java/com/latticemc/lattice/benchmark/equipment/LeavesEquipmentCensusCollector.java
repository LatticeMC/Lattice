package com.latticemc.lattice.benchmark.equipment;

import java.io.BufferedWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.WeakHashMap;

/** 仅由测试 agent 注入调用；用实际方法调用计数，不以 CPU 样本或 Bukkit 事件推算频率。 */
public final class LeavesEquipmentCensusCollector {
    private static final String PREFIX = "lattice.equipmentCensus.";
    private static final Collector COLLECTOR = new Collector();
    private static final ThreadLocal<ArrayDeque<Frame>> STACK = ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<ArrayDeque<AttributeFrame>> ATTRIBUTE_STACK = ThreadLocal.withInitial(ArrayDeque::new);
    private static final Map<AttributeKey, AttributeSummary> ATTRIBUTE_BINS = new HashMap<>();
    private static final Map<String, String> SOURCES = new TreeMap<>();
    private static final ClassValue<Field> ATTRIBUTE_FIELDS = new ClassValue<>() {
        @Override
        protected Field computeValue(Class<?> type) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField("attributes");
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                    // AttributeMap 子类使用父类存储。
                }
            }
            throw new IllegalStateException("No AttributeMap.attributes field: " + type.getName());
        }
    };
    private static final WeakHashMap<Object, CachedIdentity> IDENTITIES = new WeakHashMap<>();
    private static Path output;
    private static Path phaseFile;
    private static String phase;
    private static int phaseTick = Integer.MIN_VALUE;
    private static Field currentTick;
    private static int maximumTicks;
    private static int firstCapturedTick = Integer.MIN_VALUE;
    private static String failure = "";
    private static int transformations;
    private static int active;
    private static int activeAttributes;
    private static boolean installed;

    private LeavesEquipmentCensusCollector() {
    }

    public static synchronized void install() {
        if (installed) throw new IllegalStateException("Census is already installed");
        output = Path.of(System.getProperty(PREFIX + "output", "")).toAbsolutePath();
        if (System.getProperty(PREFIX + "output", "").isBlank() || Files.exists(output)) {
            throw new IllegalArgumentException(PREFIX + "output must name a new directory");
        }
        String phasePath = System.getProperty(PREFIX + "phaseFile", "");
        phaseFile = phasePath.isBlank() ? null : Path.of(phasePath);
        phase = checkedPhase(System.getProperty(PREFIX + "phase", "startup"));
        maximumTicks = Integer.parseInt(System.getProperty(PREFIX + "maxTicks", "3000"));
        if (maximumTicks <= 0) throw new IllegalArgumentException("maxTicks must be positive");
        installed = true;
        Runtime.getRuntime().addShutdownHook(new Thread(LeavesEquipmentCensusCollector::dump, "equipment-census-dump"));
    }

    public static synchronized void transformed(String type, String location) {
        if (SOURCES.putIfAbsent(type, location) != null) recordFailure(new IllegalStateException("Duplicate transformation: " + type));
        transformations++;
        System.err.println("EQUIPMENT_CENSUS_TRANSFORM " + type + " " + location);
    }

    public static synchronized void transformFailed(Throwable error) {
        recordFailure(error);
    }

    public static synchronized void detectEnter(Object entity) {
        try {
            int tick = tick(entity);
            Tick row = !capture(tick) ? null
                : COLLECTOR.enter(identity(entity), tick, phase, !STACK.get().isEmpty());
            STACK.get().push(new Frame(entity, row));
            active++;
        } catch (Throwable error) {
            recordFailure(error);
            // 失败不改变服务端行为；占位 frame 保持正常/异常退出配对，整份 census 随之 invalid。
            STACK.get().push(new Frame(entity, null));
            active++;
        }
    }

    public static synchronized void attributeEnter(Object map, Object key) {
        try {
            int tick = tick(map);
            AttributeSummary row = null;
            boolean hit = false;
            if (capture(tick)) {
                hit = ((Map<?, ?>)ATTRIBUTE_FIELDS.get(map.getClass()).get(map)).get(key) != null;
                row = ATTRIBUTE_BINS.computeIfAbsent(new AttributeKey(phase, Math.floorDiv(tick, 100)), ignored -> new AttributeSummary());
                row.calls++;
                row.firstTick = Math.min(row.firstTick, tick);
                row.lastTick = Math.max(row.lastTick, tick);
                if (!ATTRIBUTE_STACK.get().isEmpty()) row.nestedCalls++;
            }
            ATTRIBUTE_STACK.get().push(new AttributeFrame(map, row, hit));
            activeAttributes++;
        } catch (Throwable error) {
            recordFailure(error);
            ATTRIBUTE_STACK.get().push(new AttributeFrame(map, null, false));
            activeAttributes++;
        }
    }

    public static synchronized void attributeReturn(Object map, Object returned) {
        attributeExit(map, returned, false);
    }

    public static synchronized void attributeFailed(Object map, Throwable error) {
        recordFailure(error);
        attributeExit(map, null, true);
    }

    private static void attributeExit(Object map, Object returned, boolean failed) {
        try {
            AttributeFrame frame = ATTRIBUTE_STACK.get().peek();
            if (frame == null || frame.map != map) throw new IllegalStateException("Unpaired attribute census callback");
            ATTRIBUTE_STACK.get().pop();
            activeAttributes--;
            if (frame.row != null) {
                if (failed) frame.row.failed++;
                else if (frame.hit) {
                    if (returned == null) recordFailure(new IllegalStateException("Attribute cache hit returned null"));
                    frame.row.hits++;
                } else if (returned == null) frame.row.unsupportedNull++;
                else frame.row.missCreated++;
            }
        } catch (Throwable error) {
            recordFailure(error);
        }
    }

    public static synchronized void collectEnter(Object entity) {
        try {
            Frame frame = frame(entity);
            if (frame.row != null) frame.row.collectCalls++;
        } catch (Throwable error) {
            recordFailure(error);
        }
    }

    public static synchronized void collectReturn(Object entity, Object returned) {
        try {
            Tick row = frame(entity).row;
            if (row != null) {
                if (returned == null) row.noNetChange++;
                else if (((Map<?, ?>)returned).isEmpty()) row.emptyMap++;
                else row.changed++;
            }
        } catch (Throwable error) {
            recordFailure(error);
        }
    }

    public static synchronized void collectFailed(Object entity) {
        try {
            Tick row = frame(entity).row;
            if (row != null) row.collectFailed++;
        } catch (Throwable error) {
            recordFailure(error);
        }
    }

    public static synchronized void detectExit(Object entity, boolean failed) {
        try {
            Frame frame = frame(entity);
            STACK.get().pop();
            active--;
            if (failed && frame.row != null) frame.row.detectFailed++;
        } catch (Throwable error) {
            recordFailure(error);
        }
    }

    private static Frame frame(Object entity) {
        Frame frame = STACK.get().peek();
        if (frame == null || frame.entity != entity) throw new IllegalStateException("Unpaired equipment census callback");
        return frame;
    }

    private static int tick(Object entity) throws Exception {
        if (currentTick == null) {
            Class<?> server = Class.forName("net.minecraft.server.MinecraftServer", false, entity.getClass().getClassLoader());
            // public static field currentTick 与 CraftServer.getCurrentTick 使用同一来源。
            currentTick = server.getField("currentTick");
        }
        return currentTick.getInt(null);
    }

    private static Identity identity(Object entity) throws Exception {
        Object level = entity.getClass().getMethod("level").invoke(entity);
        UUID uuid = (UUID)entity.getClass().getMethod("getUUID").invoke(entity);
        CachedIdentity cached = IDENTITIES.get(entity);
        if (cached != null && cached.level == level && cached.identity.uuid.equals(uuid)) return cached.identity;
        Object world = level.getClass().getMethod("getWorld").invoke(level);
        String name = (String)world.getClass().getMethod("getName").invoke(world);
        UUID worldUuid = (UUID)world.getClass().getMethod("getUID").invoke(world);
        String type = entity.getClass().getMethod("getType").invoke(entity).toString();
        Identity result = new Identity(uuid, type, worldUuid, name);
        IDENTITIES.put(entity, new CachedIdentity(level, result));
        return result;
    }

    private static void refreshPhase(int tick) throws Exception {
        if (phaseFile != null && phaseTick != tick) {
            phase = checkedPhase(Files.readString(phaseFile, StandardCharsets.UTF_8).trim());
            phaseTick = tick;
        }
    }

    private static boolean capture(int tick) throws Exception {
        refreshPhase(tick);
        if (!phase.equals("off") && firstCapturedTick == Integer.MIN_VALUE) firstCapturedTick = tick;
        return !phase.equals("off") && (long)tick - firstCapturedTick < maximumTicks;
    }

    private static String checkedPhase(String value) {
        if (!value.matches("[a-zA-Z0-9_.-]{1,80}")) throw new IllegalArgumentException("Invalid census phase: " + value);
        return value;
    }

    private static void recordFailure(Throwable error) {
        if (failure.isEmpty()) {
            failure = error.toString().replace('\n', ' ').replace('\r', ' ');
            System.err.println("EQUIPMENT_CENSUS_INVALID " + failure);
            error.printStackTrace(System.err);
        }
    }

    private static synchronized void dump() {
        try {
            COLLECTOR.finish();
            Files.createDirectory(output);
            COLLECTOR.write(output);
            long attributeCalls = writeAttributes();
            boolean valid = failure.isEmpty() && transformations == 2 && SOURCES.size() == 2
                && SOURCES.containsKey("net/minecraft/world/entity/LivingEntity")
                && SOURCES.containsKey("net/minecraft/world/entity/ai/attributes/AttributeMap")
                && active == 0 && activeAttributes == 0 && COLLECTOR.detectCalls > 0;
            String status = "valid=" + valid + "\ntransformations=" + transformations + "\nactive=" + active
                + "\ndetectCalls=" + COLLECTOR.detectCalls + "\ncollectCalls=" + COLLECTOR.collectCalls
                + "\nattributeCalls=" + attributeCalls + "\nactiveAttributes=" + activeAttributes
                + "\nsource.LivingEntity=" + SOURCES.get("net/minecraft/world/entity/LivingEntity")
                + "\nsource.AttributeMap=" + SOURCES.get("net/minecraft/world/entity/ai/attributes/AttributeMap")
                + "\nfailure=" + failure + "\n"
                + "binTicks=100\nmaxTicks=" + maximumTicks + "\nfirstCapturedTick=" + firstCapturedTick + "\n"
                + "limits=Exact method frequencies in a local scenario only; instrumentation overhead invalidates CPU/MSPT comparisons; no inference about production dirty-tick share.\n";
            Files.writeString(output.resolve("status.properties"), status, StandardOpenOption.CREATE_NEW);
            System.err.println("EQUIPMENT_CENSUS_COMPLETE valid=" + valid + " output=" + output);
        } catch (Throwable error) {
            error.printStackTrace(System.err);
        }
    }

    private static long writeAttributes() throws Exception {
        List<Map.Entry<AttributeKey, AttributeSummary>> rows = new ArrayList<>(ATTRIBUTE_BINS.entrySet());
        rows.sort(Comparator.comparing((Map.Entry<AttributeKey, AttributeSummary> row) -> row.getKey().phase)
            .thenComparingInt(row -> row.getKey().bin));
        long calls = 0;
        try (BufferedWriter writer = Files.newBufferedWriter(output.resolve("attribute-tick-bins.csv"), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW)) {
            writer.write("phase,tickBin,firstTick,lastTick,calls,hits,missCreated,unsupportedNull,failed,nestedCalls\n");
            for (Map.Entry<AttributeKey, AttributeSummary> row : rows) {
                AttributeSummary value = row.getValue();
                calls += value.calls;
                if (value.calls != value.hits + value.missCreated + value.unsupportedNull + value.failed) {
                    recordFailure(new IllegalStateException("Unclosed attribute calls"));
                }
                writer.write(row.getKey().phase + "," + row.getKey().bin + "," + value.firstTick + "," + value.lastTick + ","
                    + value.calls + "," + value.hits + "," + value.missCreated + "," + value.unsupportedNull + ","
                    + value.failed + "," + value.nestedCalls + "\n");
            }
        }
        return calls;
    }

    private record AttributeKey(String phase, int bin) {
    }

    private record AttributeFrame(Object map, AttributeSummary row, boolean hit) {
    }

    private static final class AttributeSummary {
        int firstTick = Integer.MAX_VALUE, lastTick = Integer.MIN_VALUE;
        long calls, hits, missCreated, unsupportedNull, failed, nestedCalls;
    }

    private record Frame(Object entity, Tick row) {
    }

    private record CachedIdentity(Object level, Identity identity) {
    }

    record Identity(UUID uuid, String type, UUID worldUuid, String world) {
    }

    static final class Tick {
        final Identity identity;
        final int tick;
        final String phase;
        long detectCalls, collectCalls, noNetChange, emptyMap, changed, collectFailed, detectFailed, nestedDetect;

        Tick(Identity identity, int tick, String phase) {
            this.identity = identity;
            this.tick = tick;
            this.phase = phase;
        }

    }

    /** 纯 JDK 计数核心；每个 UUID/阶段/100 tick 区段一行，失败与重入保留独立计数。 */
    static final class Collector {
        private final Map<Identity, Tick> pending = new HashMap<>();
        private final Map<Key, Summary> summaries = new HashMap<>();
        private long detectCalls, collectCalls;

        Tick enter(Identity identity, int tick, String phase, boolean nested) {
            Tick previous = this.pending.get(identity);
            if (previous == null || previous.tick != tick || !previous.phase.equals(phase)) {
                if (previous != null) flush(previous);
                previous = new Tick(identity, tick, phase);
                this.pending.put(identity, previous);
            }
            previous.detectCalls++;
            if (nested) previous.nestedDetect++;
            return previous;
        }

        private void flush(Tick tick) {
            this.detectCalls += tick.detectCalls;
            this.collectCalls += tick.collectCalls;
            Key key = new Key(tick.identity, tick.phase, Math.floorDiv(tick.tick, 100));
            this.summaries.computeIfAbsent(key, ignored -> new Summary()).add(tick);
        }

        void finish() {
            this.pending.values().forEach(this::flush);
            this.pending.clear();
        }

        void write(Path directory) throws Exception {
            List<Map.Entry<Key, Summary>> rows = new ArrayList<>(this.summaries.entrySet());
            rows.sort(Comparator.comparing((Map.Entry<Key, Summary> row) -> row.getKey().identity.worldUuid.toString())
                .thenComparing(row -> row.getKey().identity.uuid.toString()).thenComparingInt(row -> row.getKey().bin));
            try (BufferedWriter writer = Files.newBufferedWriter(directory.resolve("entity-tick-bins.csv"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW)) {
                writer.write("worldUuid,world,entityUuid,entityType,phase,tickBin,firstTick,lastTick,entityTicks,detectCalls,collectCalls,collectNull,collectEmpty,collectNonempty,collectFailed,detectFailed,nestedDetectCalls,collectTicks,noCollectTicks,nullOnlyTicks,nonemptyTicks,failedTicks,multipleDetectTicks\n");
                for (Map.Entry<Key, Summary> row : rows) {
                    Key key = row.getKey();
                    Summary value = row.getValue();
                    writer.write(key.identity.worldUuid + "," + quote(key.identity.world) + "," + key.identity.uuid + ","
                        + quote(key.identity.type) + "," + key.phase + "," + key.bin + "," + value.csv() + "\n");
                }
            }
        }
    }

    private record Key(Identity identity, String phase, int bin) {
    }

    private static final class Summary {
        int firstTick = Integer.MAX_VALUE, lastTick = Integer.MIN_VALUE;
        long entityTicks, detectCalls, collectCalls, collectNull, collectEmpty, collectNonempty,
            collectFailed, detectFailed, nestedDetectCalls, collectTicks, noCollectTicks, nullOnlyTicks,
            nonemptyTicks, failedTicks, multipleDetectTicks;

        void add(Tick tick) {
            this.firstTick = Math.min(this.firstTick, tick.tick);
            this.lastTick = Math.max(this.lastTick, tick.tick);
            this.entityTicks++;
            this.detectCalls += tick.detectCalls;
            this.collectCalls += tick.collectCalls;
            this.collectNull += tick.noNetChange;
            this.collectEmpty += tick.emptyMap;
            this.collectNonempty += tick.changed;
            this.collectFailed += tick.collectFailed;
            this.detectFailed += tick.detectFailed;
            this.nestedDetectCalls += tick.nestedDetect;
            if (tick.collectCalls > 0) this.collectTicks++;
            else this.noCollectTicks++;
            if (tick.changed > 0) this.nonemptyTicks++;
            if (tick.collectCalls > 0 && tick.changed == 0 && tick.collectFailed == 0) this.nullOnlyTicks++;
            if (tick.collectFailed > 0 || tick.detectFailed > 0) this.failedTicks++;
            if (tick.detectCalls > 1) this.multipleDetectTicks++;
        }

        String csv() {
            return this.firstTick + "," + this.lastTick + "," + this.entityTicks + "," + this.detectCalls + ","
                + this.collectCalls + "," + this.collectNull + "," + this.collectEmpty + "," + this.collectNonempty + ","
                + this.collectFailed + "," + this.detectFailed + "," + this.nestedDetectCalls + "," + this.collectTicks + ","
                + this.noCollectTicks + "," + this.nullOnlyTicks + "," + this.nonemptyTicks + "," + this.failedTicks + "," + this.multipleDetectTicks;
        }
    }

    private static String quote(String value) {
        return '"' + value.replace("\"", "\"\"") + '"';
    }
}
