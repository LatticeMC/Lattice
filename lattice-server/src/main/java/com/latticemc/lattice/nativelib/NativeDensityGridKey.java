package com.latticemc.lattice.nativelib;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

/** 仅用于无 chunk 外部绑定的 grid；直接检查原图，不调用会隐藏动态节点的 mapAll。 */
final class NativeDensityGridKey {
    private static final String DF = "net.minecraft.world.level.levelgen.DensityFunctions$";
    private static final Set<String> RECORDS = Set.of(
            DF + "Constant", DF + "Noise", DF + "Shift", DF + "ShiftA", DF + "ShiftB",
            DF + "ShiftedNoise", DF + "Mapped", DF + "Ap2", DF + "MulOrAdd",
            DF + "Clamp", DF + "RangeChoice", DF + "WeirdScaledSampler", DF + "YClampedGradient",
            DF + "FindTopSurface", DF + "Spline", DF + "Spline$Coordinate",
            "net.minecraft.util.CubicSpline$Constant", "net.minecraft.util.CubicSpline$Multipoint");
    private static final Set<String> WRAPPERS = Set.of(
            "net.minecraft.world.level.levelgen.NoiseChunk$Cache2D",
            "net.minecraft.world.level.levelgen.NoiseChunk$CacheOnce",
            "net.minecraft.world.level.levelgen.NoiseChunk$FlatCache");
    private record Component(MethodHandle accessor, Class<?> returnType) {}

    private static final ClassValue<Component[]> COMPONENTS = new ClassValue<>() {
        @Override protected Component[] computeValue(Class<?> type) {
            var components = type.getRecordComponents();
            Component[] accessors = new Component[components.length];
            try {
                var lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup());
                for (int i = 0; i < accessors.length; i++) {
                    var component = components[i];
                    Class<?> result = component.getType();
                    Class<?> signature = result == double.class || result == float.class || result == int.class ? result : Object.class;
                    var accessor = lookup.unreflect(component.getAccessor()).asType(MethodType.methodType(signature, Object.class));
                    accessors[i] = new Component(accessor, signature);
                }
            } catch (IllegalAccessException error) {
                throw new IllegalStateException("Cannot inspect native grid key for " + type.getName(), error);
            }
            return accessors;
        }
    };

    private final Object[] objects;
    private final long[] bits;
    private final int size;
    private final int hash;

    private NativeDensityGridKey(Object[] objects, long[] bits, int size, int hash) {
        this.objects = objects;
        this.bits = bits;
        this.size = size;
        this.hash = hash;
    }

    static NativeDensityGridKey create(DensityFunction function) {
        try (Builder probe = new Builder().open(function)) {
            return probe == null ? null : probe.snapshot();
        }
    }

    static String rejectionReason(DensityFunction function) throws ReflectiveOperationException {
        Builder builder = new Builder();
        return builder.visit(function, 0) ? "eligible" : builder.reason;
    }

    @Override public int hashCode() { return hash; }
    @Override public boolean equals(Object other) {
        if (!(other instanceof NativeDensityGridKey key) || hash != key.hash || size != key.size) return false;
        for (int i = 0; i < size; i++) {
            if (objects[i] != key.objects[i] || bits[i] != key.bits[i]) return false;
        }
        return true;
    }

    private enum Scalar { REFERENCE, DOUBLE, FLOAT, INTEGER }

    static final class Builder implements AutoCloseable {
        private static final int INITIAL_CAPACITY = 64;
        private static final int MAX_PARTS = 65_536;
        // 对象列只含类型标记、枚举、标量标签和采样器，全部按身份比较。
        // 保留实际采样器也为原生程序中的 sampler 提供强生命周期锚点。
        private Object[] objects = new Object[INITIAL_CAPACITY];
        private long[] bits = new long[INITIAL_CAPACITY];
        private int size;
        private int hash = 1;
        private String reason = "key-budget-or-cycle";
        private IdentityHashMap<DensityFunction, Integer> references = new IdentityHashMap<>();
        private final IdentityHashMap<DensityFunction, Boolean> active = new IdentityHashMap<>();
        private boolean busy;

        Builder open(DensityFunction function) {
            if (busy) return new Builder().open(function);
            busy = true;
            boolean accepted = false;
            try {
                accepted = visit(function, 0);
                return accepted ? this : null;
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Cannot inspect native grid key", error);
            } finally {
                if (!accepted) close();
            }
        }

        // 临时键只传给线程私有映射的 get。只有未命中时才复制并保留快照。
        NativeDensityFunction lookup(Map<NativeDensityGridKey, NativeDensityFunction> entries) {
            return entries.get(new NativeDensityGridKey(objects, bits, size, hash));
        }

        NativeDensityGridKey snapshot() {
            return new NativeDensityGridKey(Arrays.copyOf(objects, size), Arrays.copyOf(bits, size), size, hash);
        }

        @Override public void close() {
            if (size > 8192) {
                objects = new Object[INITIAL_CAPACITY];
                bits = new long[INITIAL_CAPACITY];
                references = new IdentityHashMap<>();
            } else {
                Arrays.fill(objects, 0, size, null);
                references.clear();
            }
            active.clear();
            size = 0;
            hash = 1;
            busy = false;
        }

        private void append(Object object, long rawBits) {
            if (size == objects.length) {
                int capacity = Math.min(MAX_PARTS, objects.length * 2);
                objects = Arrays.copyOf(objects, capacity);
                bits = Arrays.copyOf(bits, capacity);
            }
            objects[size] = object;
            bits[size++] = rawBits;
            hash = 31 * (31 * hash + System.identityHashCode(object)) + Long.hashCode(rawBits);
        }

        private boolean visit(Object value, int depth) throws ReflectiveOperationException {
            if (value == null || depth > 256 || size >= MAX_PARTS) return false;
            Class<?> type = value.getClass();
            String name = type.getName();
            // 只接受固定返回 1/0 的静态 singleton；NoiseChunk 的动态 blend 仍拒绝。
            if (name.equals(DF + "BlendAlpha") || name.equals(DF + "BlendOffset")) {
                append(value, 0);
                return true;
            }
            if (value instanceof DensityFunction function) {
                if (!RECORDS.contains(name) && !WRAPPERS.contains(name)) { reason = name; return false; }
                if (active.containsKey(function)) return false;
                Integer previous = references.get(function);
                if (previous != null) {
                    append(Scalar.REFERENCE, previous);
                    return true;
                }
                references.put(function, references.size());
                active.put(function, Boolean.TRUE);
                boolean accepted;
                if (WRAPPERS.contains(name)) {
                    append(type, 0);
                    accepted = visit(((DensityFunctions.MarkerOrMarked) function).wrapped(), depth + 1);
                } else {
                    accepted = record(value, depth);
                }
                active.remove(function);
                return accepted;
            }
            if (value instanceof DensityFunction.NoiseHolder noise) {
                if (noise.noise() == null) return false;
                append(noise.noise(), 0);
                return true;
            }
            if (value instanceof Double number) append(Scalar.DOUBLE, Double.doubleToRawLongBits(number));
            else if (value instanceof Float number) append(Scalar.FLOAT, Float.floatToRawIntBits(number));
            else if (value instanceof Integer number) append(Scalar.INTEGER, number);
            else if (value instanceof Enum<?>) append(value, 0);
            else if (value instanceof float[] array) {
                if (array.length > MAX_PARTS - size - 2) return false;
                append(float[].class, 0);
                append(Scalar.INTEGER, array.length);
                for (float number : array) append(Scalar.FLOAT, Float.floatToRawIntBits(number));
            } else if (value instanceof List<?> list) {
                if (list.size() > MAX_PARTS - size - 2) return false;
                append(List.class, 0);
                append(Scalar.INTEGER, list.size());
                for (Object item : list) if (!visit(item, depth + 1)) return false;
            } else if (value instanceof Holder.Direct<?> holder) {
                append(Holder.Direct.class, 0);
                return visit(holder.value(), depth + 1);
            } else if (RECORDS.contains(name)) {
                return record(value, depth);
            } else { reason = name; return false; }
            return true;
        }

        private boolean record(Object value, int depth) throws ReflectiveOperationException {
            append(value.getClass(), 0);
            for (Component component : COMPONENTS.get(value.getClass())) {
                if (!visitComponent(component, value, depth + 1)) return false;
            }
            return true;
        }

        private boolean visitComponent(Component component, Object value, int depth) throws ReflectiveOperationException {
            if (depth > 256 || size >= MAX_PARTS) return false;
            MethodHandle accessor = component.accessor();
            Class<?> type = component.returnType();
            try {
                if (type == double.class) append(Scalar.DOUBLE, Double.doubleToRawLongBits((double) accessor.invokeExact(value)));
                else if (type == float.class) append(Scalar.FLOAT, Float.floatToRawIntBits((float) accessor.invokeExact(value)));
                else if (type == int.class) append(Scalar.INTEGER, (int) accessor.invokeExact(value));
                else return visit((Object) accessor.invokeExact(value), depth);
                return true;
            } catch (RuntimeException | Error error) {
                throw error;
            } catch (Throwable error) {
                throw new ReflectiveOperationException(error);
            }
        }
    }
}
