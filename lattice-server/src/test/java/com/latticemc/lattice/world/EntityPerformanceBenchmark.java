package com.latticemc.lattice.world;

import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import net.minecraft.core.Vec3i;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Isolated kernels, not an MSPT or production allocation benchmark. */
public final class EntityPerformanceBenchmark {
    private static volatile long sink;
    private static final Object[] ESCAPES = new Object[1024];
    private static final int ITERATIONS = Integer.getInteger("entityPerf.iterations", 262144);

    private EntityPerformanceBenchmark() {}

    public static void main(final String[] args) {
        final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);
        final int warmup = Integer.getInteger("entityPerf.warmup", 12);
        final int samples = Integer.getInteger("entityPerf.samples", 15);
        final boolean reverse = Boolean.getBoolean("entityPerf.reverse");
        if (warmup < 1 || samples < 3 || ITERATIONS < 1024) throw new IllegalArgumentException("Invalid benchmark sizes");
        System.out.printf(Locale.ROOT, "java=%s vm=%s iterations=%d warmup=%d samples=%d reverse=%s%n",
            System.getProperty("java.version"), System.getProperty("java.vm.name"), ITERATIONS, warmup, samples, reverse);
        System.out.println("scenario,arm,sample,ns-per-operation,bytes-per-operation,checksum");
        for (int interval : new int[] {1, 8, 64}) {
            measure(bean, "codec-setBase-" + interval, new CodecKernel(interval, false), new CodecKernel(interval, true),
                warmup, samples, reverse);
            measure(bean, "codec-encode-then-update-" + interval,
                new CodecPostUpdateKernel(interval, false), new CodecPostUpdateKernel(interval, true),
                warmup, samples, reverse);
        }
        for (int moving : new int[] {0, 1, 8}) {
            for (int y : new int[] {0, 1}) {
                measure(bean, "pickup-moving-" + moving + "-reachY-" + y,
                    new PickupKernel(moving, y, false), new PickupKernel(moving, y, true), warmup, samples, reverse);
            }
        }
        measure(bean, "visible-unread-empty", new VisibleKernel(false), new VisibleKernel(true),
            warmup, samples, reverse);
        for (int queries : new int[] {0, 1, 8}) {
            measure(bean, "visible-cache-mirror-queries-" + queries,
                new VisibilityCacheMirror(queries, false), new VisibilityCacheMirror(queries, true),
                warmup, samples, reverse);
        }
        System.out.println("entity-performance-complete parity=passed sink=" + sink);
    }

    private static void measure(final ThreadMXBean bean, final String name, final Kernel baseline, final Kernel fixed,
        final int warmup, final int samples, final boolean reverse) {
        final long expected = baseline.run();
        if (fixed.run() != expected) throw new AssertionError(name + " parity mismatch");
        final long thread = Thread.currentThread().threadId();
        for (int sample = -warmup; sample < samples; ++sample) {
            final boolean fixedFirst = ((sample & 1) == 0) ^ reverse;
            for (int offset = 0; offset < 2; ++offset) {
                final boolean useFixed = fixedFirst ^ (offset != 0);
                final Kernel kernel = useFixed ? fixed : baseline;
                final long beforeBytes = bean.getThreadAllocatedBytes(thread);
                final long before = System.nanoTime();
                final long checksum = kernel.run();
                final long elapsed = System.nanoTime() - before;
                final long allocated = bean.getThreadAllocatedBytes(thread) - beforeBytes;
                sink = checksum;
                if (checksum != expected) throw new AssertionError(name + " checksum mismatch");
                if (sample >= 0) {
                    System.out.printf(Locale.ROOT, "%s,%s,%d,%.3f,%.3f,%d%n", name,
                        useFixed ? "fixed" : "baseline", sample, (double) elapsed / ITERATIONS,
                        (double) allocated / ITERATIONS, checksum);
                }
            }
        }
    }

    private interface Kernel {
        long run();
    }

    private static final class CodecKernel implements Kernel {
        private final Vec3[] values = new Vec3[1024];
        private final VecDeltaCodec fixedCodec = new VecDeltaCodec();
        private final int interval;
        private final boolean fixed;

        CodecKernel(final int interval, final boolean fixed) {
            this.interval = interval;
            this.fixed = fixed;
            for (int i = 0; i < this.values.length; ++i) {
                this.values[i] = new Vec3((i * 17 % 317) - 158.125, (i * 23 % 127) - 64.75, (i * 31 % 257) - 128.5);
            }
        }

        @Override
        public long run() {
            long checksum = 0;
            Vec3 base = Vec3.ZERO;
            this.fixedCodec.setBase(base);
            for (int i = 0; i < ITERATIONS; ++i) {
                if (i % this.interval == 0) {
                    base = this.values[(i + 17) & 1023];
                    if (this.fixed) this.fixedCodec.setBase(base);
                }
                final Vec3 value = this.values[i & 1023];
                if (this.fixed) {
                    checksum += this.fixedCodec.encodeX(value) + this.fixedCodec.encodeY(value) + this.fixedCodec.encodeZ(value);
                } else {
                    checksum += Math.round(value.x * 4096.0) - Math.round(base.x * 4096.0);
                    checksum += Math.round(value.y * 4096.0) - Math.round(base.y * 4096.0);
                    checksum += Math.round(value.z * 4096.0) - Math.round(base.z * 4096.0);
                }
            }
            return checksum;
        }
    }

    private static final class PickupKernel implements Kernel {
        private final AABB[] bounds = new AABB[1024];
        private final PickupQueryBounds cache = new PickupQueryBounds();
        private final Vec3i reach;
        private final int moving;
        private final boolean fixed;

        PickupKernel(final int moving, final int y, final boolean fixed) {
            this.moving = moving;
            this.reach = new Vec3i(1, y, 1);
            this.fixed = fixed;
            for (int i = 0; i < this.bounds.length; ++i) {
                final double x = moving == 0 ? 0 : i / (double) moving;
                this.bounds[i] = new AABB(x, 0, -x, x + 1, 2, 1 - x);
            }
        }

        @Override
        public long run() {
            long checksum = 0;
            for (int i = 0; i < ITERATIONS; ++i) {
                final AABB source = this.bounds[(this.moving == 8 ? i / 8 : i) & 1023];
                final AABB query = this.fixed ? this.cache.get(source, this.reach)
                    : source.inflate(this.reach.getX(), this.reach.getY(), this.reach.getZ());
                ESCAPES[i & 1023] = query;
                checksum += Double.doubleToRawLongBits(query.minX) ^ Double.doubleToRawLongBits(query.maxY);
            }
            return checksum;
        }
    }

    private static final class CodecPostUpdateKernel implements Kernel {
        private final Vec3[] values = new Vec3[1024];
        private final VecDeltaCodec codec = new VecDeltaCodec();
        private final int interval;
        private final boolean fixed;

        CodecPostUpdateKernel(final int interval, final boolean fixed) {
            this.interval = interval;
            this.fixed = fixed;
            for (int i = 0; i < this.values.length; ++i) {
                this.values[i] = new Vec3((i * 17 % 317) - 158.125, (i * 23 % 127) - 64.75, (i * 31 % 257) - 128.5);
            }
        }

        @Override
        public long run() {
            long checksum = 0;
            Vec3 base = Vec3.ZERO;
            this.codec.setBase(base);
            for (int i = 0; i < ITERATIONS; ++i) {
                final Vec3 value = this.values[i & 1023];
                final long x;
                final long y;
                final long z;
                if (this.fixed) {
                    x = this.codec.encodeX(value);
                    y = this.codec.encodeY(value);
                    z = this.codec.encodeZ(value);
                } else {
                    x = Math.round(value.x * 4096.0) - Math.round(base.x * 4096.0);
                    y = Math.round(value.y * 4096.0) - Math.round(base.y * 4096.0);
                    z = Math.round(value.z * 4096.0) - Math.round(base.z * 4096.0);
                }
                checksum += x + y + z;
                if (i % this.interval == 0) {
                    base = value;
                    if (this.fixed) this.codec.setBaseFromEncodedDelta(value, x, y, z);
                }
            }
            return checksum;
        }
    }

    /** Replay of the cache mechanics only; no world/LOS or Mockito cost is timed. */
    private static final class VisibilityCacheMirror implements Kernel {
        private final List<LivingEntity> candidates = java.util.Arrays.asList(new LivingEntity[16]);
        private final int queries;
        private final boolean fixed;

        VisibilityCacheMirror(final int queries, final boolean fixed) {
            this.queries = queries;
            this.fixed = fixed;
        }

        @Override
        public long run() {
            long checksum = 0;
            for (int i = 0; i < ITERATIONS; ++i) {
                if (this.fixed) {
                    final DeferredVisible mirror = new DeferredVisible(this.candidates, target -> true);
                    ESCAPES[i & 1023] = mirror;
                    for (int j = 0; j < this.queries; ++j) if (mirror.test(null)) ++checksum;
                } else {
                    final EagerVisible mirror = new EagerVisible(this.candidates, target -> true);
                    ESCAPES[i & 1023] = mirror;
                    for (int j = 0; j < this.queries; ++j) if (mirror.lineOfSightTest.test(null)) ++checksum;
                }
            }
            return checksum;
        }
    }

    private static final class EagerVisible {
        final List<LivingEntity> nearbyEntities;
        final Predicate<LivingEntity> lineOfSightTest;

        EagerVisible(final List<LivingEntity> candidates, final Predicate<LivingEntity> source) {
            this.nearbyEntities = candidates;
            final Object2BooleanOpenHashMap<LivingEntity> map = new Object2BooleanOpenHashMap<>(candidates.size());
            final Predicate<LivingEntity> predicate = target -> source.test(target);
            this.lineOfSightTest = target -> map.computeIfAbsent(target, predicate);
        }
    }

    private static final class DeferredVisible {
        final List<LivingEntity> nearbyEntities;
        final Predicate<LivingEntity> lineOfSightTest;
        Object2BooleanOpenHashMap<LivingEntity> cache;

        DeferredVisible(final List<LivingEntity> candidates, final Predicate<LivingEntity> source) {
            this.nearbyEntities = candidates;
            this.lineOfSightTest = target -> source.test(target);
        }

        boolean test(final LivingEntity target) {
            if (this.cache == null) this.cache = new Object2BooleanOpenHashMap<>(this.nearbyEntities.size());
            return this.cache.computeIfAbsent(target, this.lineOfSightTest);
        }
    }

    private static final class VisibleKernel implements Kernel {
        private final boolean fixed;

        VisibleKernel(final boolean fixed) {
            this.fixed = fixed;
        }

        @Override
        public long run() {
            for (int i = 0; i < ITERATIONS; ++i) {
                ESCAPES[i & 1023] = this.fixed
                    ? new NearestVisibleLivingEntities(null, null, List.of())
                    : new OriginalVisible(null, null, List.of());
            }
            return ITERATIONS;
        }
    }

    private static final class OriginalVisible {
        final List<LivingEntity> nearbyEntities;
        final Predicate<LivingEntity> lineOfSightTest;

        OriginalVisible(final ServerLevel level, final LivingEntity entity, final List<LivingEntity> nearbyEntities) {
            this.nearbyEntities = nearbyEntities;
            final Object2BooleanOpenHashMap<LivingEntity> map = new Object2BooleanOpenHashMap<>(nearbyEntities.size());
            final Predicate<LivingEntity> predicate = target -> Sensor.isEntityTargetable(level, entity, target);
            this.lineOfSightTest = target -> map.computeIfAbsent(target, predicate);
        }
    }
}
