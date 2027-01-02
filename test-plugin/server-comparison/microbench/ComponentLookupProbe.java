package com.latticemc.microbench;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.enchantment.ItemEnchantments;

/** 真实物品条目重建的隔离初筛。性能结果不构成生产语义验收。 */
public final class ComponentLookupProbe {
    private static final int BATCH_SIZE = 1024;
    private static final long ACCESS_SEED = 0x4c415454494345L;
    private static final boolean KEY_GATED = Boolean.getBoolean("lattice.micro.component.key-gate");
    private static final Field KEY = field("key");
    private static final Field CAPACITY = field("n");
    private static DataComponentType<?>[] fallbackKeys;

    private ComponentLookupProbe() {}

    public static void main(String[] args) throws Throwable {
        if (args.length != 5) {
            throw new IllegalArgumentException("Expected variant scenario warmups samples durationMs");
        }
        String variant = args[0];
        if (!variant.equals("baseline") && !variant.equals("candidate")) {
            throw new IllegalArgumentException("Unknown variant: " + variant);
        }
        String scenario = args[1];
        if (!Set.of("prototype-enchantments", "prototype-max-stack", "fallback", "patched-empty").contains(scenario)) {
            throw new IllegalArgumentException("Unknown scenario: " + scenario);
        }
        int warmups = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        int durationMs = Integer.parseInt(args[4]);
        if (warmups < 1 || samples < 1 || durationMs < 1) {
            throw new IllegalArgumentException("warmups, samples and durationMs must be positive");
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            fallbackKeys = new DataComponentType<?>[] {
                DataComponents.ITEM_NAME, DataComponents.DAMAGE,
                DataComponents.CUSTOM_DATA, DataComponents.ATTRIBUTE_MODIFIERS
            };
            selfCheck();
            List<Item> items = new ArrayList<>();
            BuiltInRegistries.ITEM.forEach(items::add);
            if (items.isEmpty()) throw new AssertionError("Item registry is empty");
            Reference2ObjectMap<DataComponentType<?>, Object>[] maps = maps(items, variant);
            AccessSchedule access = new AccessSchedule(maps.length);
            printLayout(items, maps, variant, scenario, access.indices.length);
            MicroProbeSupport.Batch workload;
            switch (scenario) {
                case "prototype-enchantments" -> workload = () -> enchantments(maps, access);
                case "prototype-max-stack" -> workload = () -> maxStack(maps, access);
                case "fallback" -> workload = () -> fallback(maps, access);
                case "patched-empty" -> {
                    PatchedDataComponentMap[] patched = new PatchedDataComponentMap[maps.length];
                    for (int i = 0; i < maps.length; i++) {
                        patched[i] = new PatchedDataComponentMap(new ProbeComponentMap(maps[i]));
                    }
                    workload = () -> patchedEmpty(patched, access);
                }
                default -> throw new AssertionError(scenario);
            }
            MicroProbeSupport.run(variant, scenario, warmups, samples, durationMs, BATCH_SIZE, workload);
        } finally {
            org.apache.logging.log4j.LogManager.shutdown();
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Reference2ObjectMap<DataComponentType<?>, Object>[] maps(List<Item> items, String variant) throws Exception {
        Reference2ObjectMap<DataComponentType<?>, Object>[] selected = new Reference2ObjectMap[items.size()];
        for (int i = 0; i < items.size(); i++) {
            Reference2ObjectArrayMap<DataComponentType<?>, Object> entries = new Reference2ObjectArrayMap<>();
            for (var entry : items.get(i).components()) entries.put(entry.type(), entry.value());
            Reference2ObjectMap<DataComponentType<?>, Object> baseline;
            Reference2ObjectMap<DataComponentType<?>, Object> candidate;
            if (entries.size() < 8) {
                baseline = new Reference2ObjectArrayMap<>(entries);
                candidate = new Reference2ObjectArrayMap<>(entries);
            } else {
                Map<DataComponentType<?>, Object> source = entries;
                baseline = new Reference2ObjectOpenHashMap<>(source);
                candidate = hotMap(source, DataComponents.ENCHANTMENTS, DataComponents.MAX_STACK_SIZE);
            }
            checkEquivalent(baseline, candidate);
            for (var entry : items.get(i).components()) {
                if (baseline.get(entry.type()) != entry.value()) throw new AssertionError("Original value identity changed");
            }
            selected[i] = variant.equals("baseline") ? baseline : candidate;
        }
        return selected;
    }

    private static <K, V> Reference2ObjectOpenHashMap<K, V> hotMap(
            Map<? extends K, ? extends V> source, K first, K second) {
        return KEY_GATED ? new KeyGateMap<>(source, first) : new BucketMap<>(source, first, second);
    }

    private static long enchantments(Reference2ObjectMap<DataComponentType<?>, Object>[] maps, AccessSchedule access) {
        int start = access.next();
        long sum = 0;
        for (int j = 0; j < BATCH_SIZE; j++) {
            Object value = maps[access.indices[start + j]].get(DataComponents.ENCHANTMENTS);
            sum += consume(value);
        }
        return sum;
    }

    private static long maxStack(Reference2ObjectMap<DataComponentType<?>, Object>[] maps, AccessSchedule access) {
        int start = access.next();
        long sum = 0;
        for (int j = 0; j < BATCH_SIZE; j++) {
            Object value = maps[access.indices[start + j]].get(DataComponents.MAX_STACK_SIZE);
            sum += consume(value);
        }
        return sum;
    }

    private static long fallback(Reference2ObjectMap<DataComponentType<?>, Object>[] maps, AccessSchedule access) {
        int start = access.next();
        long sum = 0;
        for (int j = 0; j < BATCH_SIZE; j++) {
            Object value = maps[access.indices[start + j]].get(fallbackKeys[j & 3]);
            sum += consume(value);
        }
        return sum;
    }

    private static long patchedEmpty(PatchedDataComponentMap[] maps, AccessSchedule access) {
        int start = access.next();
        long sum = 0;
        for (int j = 0; j < BATCH_SIZE; j++) {
            Object value = maps[access.indices[start + j]].get(DataComponents.ENCHANTMENTS);
            sum += consume(value);
        }
        return sum;
    }

    // 消费每次返回对象身份及已知内容。计时包括此成本，不能解释为纯 get 耗时。
    private static long consume(Object value) {
        long identity = Integer.toUnsignedLong(System.identityHashCode(value));
        long content = value instanceof Integer integer ? integer.longValue()
            : value instanceof ItemEnchantments enchantments ? enchantments.size() : 0;
        return identity * 31 + content + (value == null ? 1 : 7);
    }

    private static void printLayout(List<Item> items, Reference2ObjectMap<DataComponentType<?>, Object>[] maps,
                                    String variant, String scenario, int accesses) throws Exception {
        Map<Integer, Integer> histogram = new TreeMap<>();
        int openMaps = 0;
        long capacity = 0;
        long enchantmentProbes = 0;
        long maxStackProbes = 0;
        int maxEnchantmentProbes = 0;
        int maxMaxStackProbes = 0;
        int enchantmentPresent = 0;
        int maxStackPresent = 0;
        long fallbackPresent = 0;
        long[] fallbackByKey = new long[fallbackKeys.length];
        for (var map : maps) {
            histogram.merge(map.size(), 1, Integer::sum);
            if (map.containsKey(DataComponents.ENCHANTMENTS)) enchantmentPresent++;
            if (map.containsKey(DataComponents.MAX_STACK_SIZE)) maxStackPresent++;
            for (int i = 0; i < fallbackKeys.length; i++) {
                if (map.containsKey(fallbackKeys[i])) { fallbackByKey[i]++; fallbackPresent++; }
            }
            if (map instanceof Reference2ObjectOpenHashMap<?, ?> open) {
                openMaps++;
                capacity += CAPACITY.getInt(open);
                int enchantment = probes(open, DataComponents.ENCHANTMENTS);
                int maxStack = probes(open, DataComponents.MAX_STACK_SIZE);
                enchantmentProbes += enchantment;
                maxStackProbes += maxStack;
                maxEnchantmentProbes = Math.max(maxEnchantmentProbes, enchantment);
                maxMaxStackProbes = Math.max(maxMaxStackProbes, maxStack);
            }
        }
        StringBuilder sizes = new StringBuilder("{");
        for (var entry : histogram.entrySet()) {
            if (sizes.length() > 1) sizes.append(',');
            sizes.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
        }
        sizes.append('}');
        MicroProbeSupport.layout("{\"probe\":\"component-lookup\",\"variant\":\"" + variant
            + "\",\"scenario\":\"" + scenario + "\",\"strategy\":\"" + (KEY_GATED ? "single-key-gated" : "two-buckets") + "\",\"itemCount\":" + items.size()
            + ",\"openMaps\":" + openMaps + ",\"arrayMaps\":" + (maps.length - openMaps)
            + ",\"totalCapacity\":" + capacity + ",\"loadFactor\":0.75,\"sizeHistogram\":" + sizes
            + ",\"enchantmentsPresent\":" + enchantmentPresent + ",\"maxStackPresent\":" + maxStackPresent
            + ",\"enchantmentsProbeSum\":" + enchantmentProbes + ",\"enchantmentsProbeMax\":" + maxEnchantmentProbes
            + ",\"maxStackProbeSum\":" + maxStackProbes + ",\"maxStackProbeMax\":" + maxMaxStackProbes
            + ",\"fallbackPresentPairs\":" + fallbackPresent + ",\"fallbackPairs\":" + (4L * maps.length)
            + ",\"fallbackPresentByKey\":[" + fallbackByKey[0] + "," + fallbackByKey[1] + "," + fallbackByKey[2] + "," + fallbackByKey[3] + "]"
            + ",\"fallbackKeys\":[\"item_name\",\"damage\",\"custom_data\",\"attribute_modifiers\"]"
            + ",\"operationsPerBatch\":1024,\"accessCount\":" + accesses + ",\"accessSeed\":" + ACCESS_SEED
            + ",\"input\":\"rebuilt-from-real-item-prototype-iteration\""
            + ",\"layoutParityChecked\":true,\"mutationSelfChecksPassed\":true"
            + ",\"probeMetricsScope\":\"underlying-super-get-buckets-including-final-slot\""
            + ",\"consumption\":\"identityHashCode-plus-Integer-or-enchantment-content\""
            + ",\"identityHashCodeCallsPerLookup\":1,\"checksumComparableAcrossJvms\":false"
            + ",\"timingIncludesConsumption\":true,\"pureGetTiming\":false,\"productionSemanticAcceptance\":false"
            + ",\"distribution\":\"equal-item-weight-sensitivity-coverage-not-online-frequency\""
            + ",\"limitation\":\"reconstruction-can-differ-from-original-Properties-builder-insertion-order;patched-empty-uses-probe-DataComponentMap-wrapper\"}");
    }

    // 仅在计时外反射读取实际 fastutil 布局。探测数包含最终命中或空桶。
    private static int probes(Reference2ObjectOpenHashMap<?, ?> map, Object query) throws Exception {
        Object[] keys = (Object[])KEY.get(map);
        int mask = CAPACITY.getInt(map) - 1;
        int slot = HashCommon.mix(System.identityHashCode(query)) & mask;
        int count = 1;
        while (keys[slot] != null && keys[slot] != query) {
            slot = (slot + 1) & mask;
            count++;
        }
        return count;
    }

    private static Field field(String name) {
        try {
            Field field = Reference2ObjectOpenHashMap.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static void selfCheck() throws Exception {
        Object[] collision = new Object[4];
        int found = 0;
        while (found < collision.length) {
            Object key = new Object();
            if ((HashCommon.mix(System.identityHashCode(key)) & 7) == 0) collision[found++] = key;
        }
        Reference2ObjectArrayMap<Object, Object> entries = new Reference2ObjectArrayMap<>();
        for (Object key : collision) entries.put(key, new Object());
        entries.put(null, new Object());
        Object nullValueKey = new Object();
        entries.put(nullValueKey, null);
        Reference2ObjectOpenHashMap<Object, Object> baseline = new Reference2ObjectOpenHashMap<>(entries);
        Reference2ObjectOpenHashMap<Object, Object> candidate = hotMap(entries, collision[2], collision[3]);
        Object defaultValue = new Object();
        baseline.defaultReturnValue(defaultValue);
        candidate.defaultReturnValue(defaultValue);
        checkEquivalent(baseline, candidate);
        Object absent = new Object();
        if (candidate.get(absent) != defaultValue || candidate.get(nullValueKey) != null) throw new AssertionError("Default return semantics");
        Reference2ObjectOpenHashMap<Object, Object> missingFirst = hotMap(entries, absent, collision[3]);
        missingFirst.defaultReturnValue(defaultValue);
        checkEquivalent(baseline, missingFirst);
        Reference2ObjectOpenHashMap<Object, Object> missingBoth = hotMap(entries, null, absent);
        missingBoth.defaultReturnValue(defaultValue);
        checkEquivalent(baseline, missingBoth);
        if (missingBoth.get(absent) != defaultValue) throw new AssertionError("Missing cached slots");
        Object replacement = new Object();
        baseline.put(collision[2], replacement); candidate.put(collision[2], replacement);
        checkEquivalent(baseline, candidate);
        baseline.remove(collision[0]); candidate.remove(collision[0]);
        checkEquivalent(baseline, candidate);
        baseline.remove(collision[2]); candidate.remove(collision[2]);
        checkEquivalent(baseline, candidate);
        int beforeGrowth = CAPACITY.getInt(baseline);
        for (int i = 0; i < 128; i++) {
            Object key = new Object();
            Object value = new Object();
            baseline.put(key, value); candidate.put(key, value);
        }
        if (CAPACITY.getInt(baseline) <= beforeGrowth) throw new AssertionError("Rehash was not exercised");
        checkEquivalent(baseline, candidate);
        baseline.clear(); candidate.clear();
        baseline.trim(); candidate.trim();
        checkEquivalent(baseline, candidate);
        if (candidate.get(collision[3]) != defaultValue || candidate.get(null) != defaultValue) throw new AssertionError("Clear or null fallback");
        Object afterTrim = new Object();
        baseline.put(collision[3], afterTrim); candidate.put(collision[3], afterTrim);
        checkEquivalent(baseline, candidate);
    }

    private static void checkEquivalent(Reference2ObjectMap<?, ?> baseline, Reference2ObjectMap<?, ?> candidate) throws Exception {
        if (baseline.size() != candidate.size() || baseline.hashCode() != candidate.hashCode() || !baseline.equals(candidate)) {
            throw new AssertionError("Map contents differ");
        }
        Iterator<?> left = baseline.keySet().iterator();
        Iterator<?> right = candidate.keySet().iterator();
        while (left.hasNext()) {
            Object key = left.next();
            if (!right.hasNext() || key != right.next() || baseline.get(key) != candidate.get(key)) {
                throw new AssertionError("Iteration order or value identity differs");
            }
        }
        if (right.hasNext() || baseline.get(null) != candidate.get(null)) throw new AssertionError("Null key differs");
        if (baseline instanceof Reference2ObjectOpenHashMap<?, ?> && candidate instanceof Reference2ObjectOpenHashMap<?, ?>) {
            Object[] leftKeys = (Object[])KEY.get(baseline);
            Object[] rightKeys = (Object[])KEY.get(candidate);
            if (CAPACITY.getInt(baseline) != CAPACITY.getInt(candidate) || leftKeys.length != rightKeys.length) {
                throw new AssertionError("Capacity differs");
            }
            for (int i = 0; i < leftKeys.length; i++) {
                if (leftKeys[i] != rightKeys[i]) throw new AssertionError("Bucket layout differs");
            }
        }
    }

    /** 非目标键仅执行身份门控。命中后仍核验当前数组，避免缓存值或数组失效。 */
    private static final class KeyGateMap<K, V> extends Reference2ObjectOpenHashMap<K, V> {
        private final K cachedKey;
        private final int cachedIndex;

        KeyGateMap(Map<? extends K, ? extends V> source, K cachedKey) {
            super(source);
            this.cachedKey = cachedKey;
            int found = -1;
            if (cachedKey != null) {
                for (int i = 0; i < key.length; i++) {
                    if (key[i] == cachedKey) {
                        found = i;
                        break;
                    }
                }
            }
            this.cachedIndex = found;
        }

        @Override
        public V get(Object query) {
            if (query == cachedKey) {
                int index = cachedIndex;
                if (index >= 0 && index < key.length && key[index] == query) return value[index];
            }
            return super.get(query);
        }
    }

    /** 只保存两个下标。当前数组与当前值始终从父类读取。 */
    private static final class BucketMap<K, V> extends Reference2ObjectOpenHashMap<K, V> {
        private final int firstIndex;
        private final int secondIndex;

        BucketMap(Map<? extends K, ? extends V> source, K first, K second) {
            super(source);
            firstIndex = locate(first);
            secondIndex = locate(second);
        }

        private int locate(Object query) {
            if (query != null) {
                for (int i = 0; i < key.length; i++) if (key[i] == query) return i;
            }
            return -1;
        }

        @Override
        public V get(Object query) {
            if (query != null) {
                int index = firstIndex;
                if (index >= 0 && index < key.length && key[index] == query) return value[index];
                index = secondIndex;
                if (index >= 0 && index < key.length && key[index] == query) return value[index];
            }
            return super.get(query);
        }
    }

    private record ProbeComponentMap(Reference2ObjectMap<DataComponentType<?>, Object> map) implements DataComponentMap {
        @SuppressWarnings("unchecked")
        @Override
        public <T> T get(DataComponentType<? extends T> component) { return (T)map.get(component); }
        @Override
        public Set<DataComponentType<?>> keySet() { return map.keySet(); }
        @Override
        public int size() { return map.size(); }
    }

    private static final class AccessSchedule {
        final int[] indices;
        private int cursor;

        AccessSchedule(int itemCount) {
            indices = new int[Math.multiplyExact(itemCount, BATCH_SIZE)];
            for (int i = 0; i < indices.length; i++) indices[i] = i % itemCount;
            Random random = new Random(ACCESS_SEED);
            for (int i = indices.length - 1; i > 0; i--) {
                int target = random.nextInt(i + 1);
                int value = indices[i]; indices[i] = indices[target]; indices[target] = value;
            }
        }

        int next() {
            int start = cursor;
            cursor += BATCH_SIZE;
            if (cursor == indices.length) cursor = 0;
            return start;
        }
    }
}
