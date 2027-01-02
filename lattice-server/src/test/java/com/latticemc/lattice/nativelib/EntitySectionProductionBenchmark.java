package com.latticemc.lattice.nativelib;

import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.dfl.DefaultEntityLookup;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import sun.misc.Unsafe;

/**
 * Full Moonrise section entry, automatic backend selection, result materialization and consumption.
 *
 * <p>Arguments: {@code [256,257,512] [clustered|index|both] [hot|mixed|both]}.
 * Defaults: {@code 256 clustered both}. Counts are a comma-separated subset, not a range.
 * Use separate JVMs with {@code -Dlattice.disable=true}, or native enabled with
 * {@code -Dlattice.disableEntityFfm=true/false}; this class never changes selector properties.
 * Require {@code -Dlattice.entitySectionProductionBenchmark.backend=java|jni|ffm}
 * to reject an unexpected backend before measuring.
 * Java 21 can run the Java/JNI modes; FFM capability requires the production Java 25 artifact.
 *
 * <p>Timed queries have no predicate or cap. Clustered bounds naturally reject the spatial
 * index. Production admits FFM only at exactly 256 entities with storage stride 256;
 * 257/512 use the Java loop when FFM is available. JNI retains its production threshold.
 * Earlier logs admitting FFM at counts {@code >=256} describe the old candidate, not this gate.
 * The index shape retains the spatial index, which must win even when native/FFM is available. Before timing,
 * all three sizes and both shapes check ordered entity identity, predicate call order, exclusion,
 * touching faces, and limited-query caps against one Java reference using real entity getters.
 *
 * <p>Entities are normally constructed concrete Entity subclasses, without mocks. Unsafe is
 * used only during setup to allocate a ServerLevel shell. Only its default false client flag
 * and normally installed DefaultEntityLookup are read. That lookup inherits the exact
 * EntityLookup.updateEntityBoundingBox/getChunk methods also used by ServerEntityLookup.
 * No world tick, entity registration, section migration or ServerLevel service is modeled.
 * Entity construction uses the established null-world fixture's no-op setPos override.
 *
 * <p>Hot measures a retained cache. Mixed includes four real setBoundingBox calls per query,
 * including fresh caller AABBs, the setter's allocations and the complete inherited lookup/section cache update.
 * Index cases also move two nonmatching entities between distant cells, exercising relinking.
 * All matching entities remain in one cell, preserving result order. The fixture is
 * monomorphic and confined to one section. Both models exclude cold world/entity construction,
 * initial index/plane creation and add/remove operations; neither is a full lifecycle estimate.
 * The Java reference is a correctness oracle, not a separately timed column or fallback kernel.
 *
 * <p>Each case calibrates to at least 200ms thread CPU, warms up five times, recalibrates,
 * then reports nine samples of at least 100ms CPU plus raw wall time and allocation counters.
 * Coarse Windows CPU ticks (often 15.625ms) are never accepted as short scored samples.
 * A sample over five seconds is rejected, never shortened and scored. Query phases vary
 * within and between samples; every sample has a hard ordered-result checksum check.
 * Use {@code -Dlattice.entitySectionProductionBenchmark.reverse=true} to reverse case order.
 * Keep this benchmark class/dependencies fixed when replacing the production JAR.
 * Compilation and execution are the integrating runner's responsibility.
 */
public final class EntitySectionProductionBenchmark {
    private static final int PHASES = 32;
    private static final int WARMUPS = 5;
    private static final int SAMPLES = 9;
    private static final int UPDATES = 4;
    private static final long CALIBRATION_CPU_NS = 200_000_000L;
    private static final long MIN_CPU_NS = 100_000_000L;
    private static final long MAX_WALL_NS = 5_000_000_000L;
    private static final int MAX_ITERATIONS = 20_000_000;
    private static final AABB HIT = new AABB(.1875, 1.25, .1875, .3125, 1.375, .3125);
    private static final AABB TOUCH = new AABB(.375, 1.25, .1875, .5, 1.375, .3125);
    private static final AABB MISS = new AABB(.625, 1.25, .1875, .75, 1.375, .3125);
    private static final AABB FAR_A = new AABB(4.25, 1.25, 4.25, 4.5, 1.375, 4.5);
    private static final AABB FAR_B = new AABB(5.25, 1.25, 5.25, 5.5, 1.375, 5.5);
    private static final Predicate<Entity> FILTER = entity -> (entity.getId() & 3) != 0;
    private static volatile long blackhole;

    private EntitySectionProductionBenchmark() {}

    public static void main(String[] args) throws ReflectiveOperationException {
        if (args.length > 3) throw new IllegalArgumentException("Expected counts, shape, model");
        final int[] counts = args.length == 0 ? new int[] {256}
            : Arrays.stream(args[0].split(",")).mapToInt(Integer::parseInt).toArray();
        if (counts.length == 0 || counts.length > 3
            || Arrays.stream(counts).distinct().count() != counts.length) {
            throw new IllegalArgumentException("Select one to three distinct counts");
        }
        for (int count : counts) {
            if (count != 256 && count != 257 && count != 512) {
                throw new IllegalArgumentException("Supported counts: 256,257,512");
            }
        }
        final String shape = args.length > 1 ? args[1] : "clustered";
        final String model = args.length > 2 ? args[2] : "both";
        if (!List.of("clustered", "index", "both").contains(shape)
            || !List.of("hot", "mixed", "both").contains(model)) {
            throw new IllegalArgumentException("Invalid shape or model");
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        LatticeNative.ensureLoaded();
        if (LatticeNative.VERIFY) {
            throw new IllegalStateException("Disable lattice.verify for performance measurements");
        }
        if (!Boolean.getBoolean("lattice.disable") && !LatticeNative.isLoaded()) {
            throw new IllegalStateException("Native loading failed: " + LatticeNative.failureReason());
        }
        if (!field(ChunkEntitySlices.class, "SPATIAL_AABB_ENABLED").getBoolean(null)) {
            throw new IllegalStateException("Production spatial index must remain enabled");
        }
        final boolean available = NativeAabbQuery.isAvailable();
        final boolean ffm = NativeAabbQuery.hasFfmBackend();
        final String expectedBackend = System.getProperty("lattice.entitySectionProductionBenchmark.backend");
        final String actualBackend = ffm ? "ffm" : available ? "jni" : "java";
        if (expectedBackend == null || !expectedBackend.equals(actualBackend)) {
            throw new IllegalStateException("Expected explicit backend=" + expectedBackend + ", actual=" + actualBackend);
        }
        final ThreadMXBean bean = measurementBean();
        final Unsafe allocator = allocator();
        emit("env java=%s native-loaded=%b aabb-available=%b ffm-capability=%b disable=%s disableEntityFfm=%s nativeAabbQuery=%s native-path=%s",
            Runtime.version(), LatticeNative.isLoaded(), available, ffm,
            System.getProperty("lattice.disable", "false"),
            System.getProperty("lattice.disableEntityFfm", "false"),
            System.getProperty("lattice.nativeAabbQuery", "true"),
            System.getProperty("lattice.native.path", "(bundled)"));
        emit("classes section=%s benchmark=%s cpu=%s",
            ChunkEntitySlices.class.getProtectionDomain().getCodeSource().getLocation(),
            EntitySectionProductionBenchmark.class.getProtectionDomain().getCodeSource().getLocation(),
            LatticeNative.cpuSummary());
        emit("boundary=section-getEntities+clear+ordered-consumption mixed-updates=%d cold-construction=excluded initial-cache-build=excluded",
            UPDATES);
        emit("timing warmups=%d samples=%d calibration-cpu-ns=%d minimum-cpu-ns=%d maximum-wall-ns=%d",
            WARMUPS, SAMPLES, CALIBRATION_CPU_NS, MIN_CPU_NS, MAX_WALL_NS);

        // Parity is mandatory even when the selected timing matrix is a single case.
        for (int count : new int[] {256, 257, 512}) {
            for (boolean indexed : new boolean[] {false, true}) {
                final Fixture fixture = new Fixture(allocator, count, indexed);
                fixture.verify();
                fixture.reportRoute(available, ffm);
            }
        }
        final List<Probe> probes = new ArrayList<>();
        for (int count : counts) {
            for (boolean indexed : new boolean[] {false, true}) {
                if (indexed && shape.equals("clustered") || !indexed && shape.equals("index")) continue;
                for (boolean mixed : new boolean[] {false, true}) {
                    if (mixed && model.equals("hot") || !mixed && model.equals("mixed")) continue;
                    probes.add(new Probe(new Fixture(allocator, count, indexed), mixed));
                }
            }
        }
        if (Boolean.getBoolean("lattice.entitySectionProductionBenchmark.reverse")) {
            java.util.Collections.reverse(probes);
        }
        for (Probe probe : probes) {
            probe.fixture.verify();
            probe.fixture.reportRoute(available, ffm);
            measure(probe, bean);
        }
        emit("done blackhole=%d", blackhole);
    }

    private static void measure(Probe probe, ThreadMXBean bean) throws ReflectiveOperationException {
        probe.prepare();
        int iterations = calibrate(probe, bean, 256, "calibrate-before");
        for (int round = 0; round < WARMUPS; ++round) {
            checkedSample(probe, bean, iterations, round, "warmup", false);
        }
        iterations = calibrate(probe, bean, iterations, "calibrate-after");
        final double[] cpu = new double[SAMPLES];
        final double[] wall = new double[SAMPLES];
        final double[] bytes = new double[SAMPLES];
        for (int round = 0; round < SAMPLES; ++round) {
            final Sample sample = checkedSample(probe, bean, iterations, round, "measure", true);
            cpu[round] = (double) sample.cpu / iterations;
            wall[round] = (double) sample.wall / iterations;
            bytes[round] = (double) sample.bytes / iterations;
        }
        Arrays.sort(cpu);
        Arrays.sort(wall);
        Arrays.sort(bytes);
        emit("summary case=%s iterations=%d cpu-p50-ns/op=%.3f cpu-p90-ns/op=%.3f wall-p50-ns/op=%.3f wall-p90-ns/op=%.3f bytes-p50/op=%.3f",
            probe.name(), iterations, cpu[4], cpu[8], wall[4], wall[8], bytes[4]);
        probe.fixture.verify();
    }

    private static int calibrate(Probe probe, ThreadMXBean bean, int initial, String stage) {
        int iterations = initial;
        for (int round = 0; round < 12; ++round) {
            final Sample sample = checkedSample(probe, bean, iterations, round, stage, false);
            if (sample.cpu >= CALIBRATION_CPU_NS) return iterations;
            final double estimate = sample.cpu > 0 ? (double) CALIBRATION_CPU_NS / sample.cpu
                : 2.0 * CALIBRATION_CPU_NS / Math.max(1L, sample.wall);
            final int next = (int) Math.min(MAX_ITERATIONS,
                Math.ceil(iterations * Math.min(16.0, Math.max(1.5, estimate * 1.25))));
            if (next <= iterations) break;
            iterations = next;
        }
        throw new IllegalStateException("CPU calibration failed: " + probe.name());
    }

    private static Sample checkedSample(Probe probe, ThreadMXBean bean, int iterations,
                                        int round, String stage, boolean scored) {
        final int seed = (round * 11 + (scored ? 7 : 19)) & (PHASES - 1);
        final long expected = probe.expected(iterations, seed);
        probe.fixture.reset();
        final long threadId = Thread.currentThread().threadId();
        final long beforeBytes = bean.getThreadAllocatedBytes(threadId);
        final long beforeCpu = bean.getCurrentThreadCpuTime();
        final long start = System.nanoTime();
        long checksum = 0;
        for (int base = 0; base < iterations; base += 64) {
            final int end = Math.min(iterations, base + 64);
            for (int operation = base; operation < end; ++operation) {
                final int phase = (operation + seed) & (PHASES - 1);
                if (probe.mixed) probe.fixture.update(phase);
                probe.fixture.query(phase, null, false, Integer.MAX_VALUE, false);
                checksum = checksum * 31 + consume(probe.fixture.into, false);
            }
            if (System.nanoTime() - start > MAX_WALL_NS) {
                throw new IllegalStateException("Sample exceeded 5s, no score: " + probe.name());
            }
        }
        final long wall = System.nanoTime() - start;
        final long cpu = bean.getCurrentThreadCpuTime() - beforeCpu;
        final long bytes = bean.getThreadAllocatedBytes(threadId) - beforeBytes;
        if (beforeCpu < 0 || beforeBytes < 0 || cpu < 0 || bytes < 0 || wall > MAX_WALL_NS) {
            throw new IllegalStateException("Invalid sample counters: " + probe.name());
        }
        if (checksum != expected) {
            throw new AssertionError("Timed checksum mismatch: " + probe.name()
                + " expected=" + expected + " actual=" + checksum);
        }
        if (scored && cpu < MIN_CPU_NS) {
            throw new IllegalStateException("CPU sample below 100ms; no summary: " + probe.name());
        }
        blackhole ^= checksum;
        emit("sample case=%s stage=%s round=%d seed=%d iterations=%d wall-ns=%d cpu-ns=%d bytes=%d checksum=%016x",
            probe.name(), stage, round, seed, iterations, wall, cpu, bytes, checksum);
        return new Sample(wall, cpu, bytes);
    }

    private static long consume(List<Entity> entities, boolean capped) {
        long hash = capped ? 1231 : 1237;
        for (int index = 0; index < entities.size(); ++index) {
            hash = hash * 31 + entities.get(index).getId();
        }
        return hash * 31 + entities.size();
    }

    private static ThreadMXBean measurementBean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
            || !bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread CPU/allocation counters required");
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        return bean;
    }

    static Unsafe allocator() throws ReflectiveOperationException {
        final Field field = field(Unsafe.class, "theUnsafe");
        return (Unsafe) field.get(null);
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static Object read(Object object, String name) throws ReflectiveOperationException {
        return field(object.getClass(), name).get(object);
    }

    private static void emit(String format, Object... args) {
        Bootstrap.realStdoutPrintln("ENTITY_SECTION_PRODUCTION " + String.format(Locale.ROOT, format, args));
    }

    private record Sample(long wall, long cpu, long bytes) {}

    private static final class Probe {
        final Fixture fixture;
        final boolean mixed;
        final long[] phaseChecksums = new long[PHASES];

        Probe(Fixture fixture, boolean mixed) {
            this.fixture = fixture;
            this.mixed = mixed;
        }

        String name() {
            return this.fixture.name() + (this.mixed ? "-mixed" : "-hot");
        }

        void prepare() {
            this.fixture.reset();
            for (int phase = 0; phase < PHASES; ++phase) {
                if (this.mixed) this.fixture.update(phase);
                final ArrayList<Entity> expected = new ArrayList<>();
                this.fixture.reference(phase, null, false, Integer.MAX_VALUE, expected);
                this.fixture.query(phase, null, false, Integer.MAX_VALUE, false);
                assertOrder(expected, this.fixture.into, this.name() + " phase=" + phase);
                this.phaseChecksums[phase] = consume(expected, false);
            }
            this.fixture.reset();
        }

        long expected(int iterations, int seed) {
            long result = 0;
            for (int operation = 0; operation < iterations; ++operation) {
                result = result * 31 + this.phaseChecksums[(operation + seed) & (PHASES - 1)];
            }
            return result;
        }
    }

    static final class Fixture {
        final FixtureEntity[] entities;
        final AABB[] initial;
        final AABB[] queries = new AABB[PHASES];
        final boolean indexed;
        final ChunkEntitySlices slice;
        final ArrayList<Entity> into;

        Fixture(Unsafe allocator, int count, boolean indexed) throws ReflectiveOperationException {
            this.indexed = indexed;
            this.entities = new FixtureEntity[count];
            this.initial = new AABB[count];
            this.into = new ArrayList<>(count + 1);
            final ServerLevel world = (ServerLevel) allocator.allocateInstance(ServerLevel.class);
            final DefaultEntityLookup lookup = new DefaultEntityLookup(world);
            world.moonrise$setEntityLookup(lookup);
            if (world.isClientSide()) throw new AssertionError("Expected server fixture");
            this.slice = new ChunkEntitySlices(world, 0, 0, FullChunkStatus.ENTITY_TICKING, null, 0, 0);
            lookup.addChunk(0, 0, this.slice);
            for (int phase = 0; phase < PHASES; ++phase) {
                this.queries[phase] = new AABB(.125, 1.125, .125,
                    (phase & 1) == 0 ? .375 : .4375, 1.5, .375);
            }
            for (int index = 0; index < count; ++index) {
                final FixtureEntity entity = new FixtureEntity(index + 1);
                entity.setLevel(world);
                entity.moonrise$setSectionX(0);
                entity.moonrise$setSectionY(0);
                entity.moonrise$setSectionZ(0);
                final AABB box;
                if (index == 1) {
                    box = TOUCH;
                } else if (index < count / 8 || index >= count - 2) {
                    box = HIT;
                } else if (!indexed) {
                    box = MISS;
                } else {
                    final int x = 2 + index % 14;
                    final int z = 2 + index / 14 % 14;
                    box = new AABB(x + .25, 1.25, z + .25, x + .5, 1.375, z + .5);
                }
                entity.setBoundingBox(box);
                this.entities[index] = entity;
                this.initial[index] = box;
                if (!this.slice.addEntity(entity, 0)) throw new AssertionError("Duplicate fixture entity");
            }
            this.query(0, null, false, Integer.MAX_VALUE, false);
        }

        String name() {
            return "n" + this.entities.length + (this.indexed ? "-index" : "-clustered");
        }

        void reset() {
            for (int index = 0; index < this.entities.length; ++index) {
                this.entities[index].setBoundingBox(this.initial[index]);
            }
        }

        void update(int phase) {
            for (int mover = 0; mover < UPDATES; ++mover) {
                final int index = mover < 2 ? 2 + mover : this.entities.length / 2 + mover - 2;
                final boolean first = ((phase + mover) & 2) == 0;
                final AABB box = this.indexed && mover >= 2 ? first ? FAR_A : FAR_B : first ? HIT : MISS;
                this.entities[index].setBoundingBox(new AABB(
                    box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ));
            }
        }

        boolean query(int phase, Predicate<Entity> predicate, boolean limited, int cap, boolean prefix) {
            this.into.clear();
            if (prefix) this.into.add(this.entities[0]);
            if (limited) {
                return this.slice.getEntities(this.entities[0], this.queries[phase], this.into, predicate, cap);
            }
            this.slice.getEntities(this.entities[0], this.queries[phase], this.into, predicate);
            return false;
        }

        boolean reference(int phase, Predicate<Entity> predicate, boolean limited, int cap, List<Entity> result) {
            for (Entity entity : this.entities) {
                if (entity == this.entities[0] || !entity.getBoundingBox().intersects(this.queries[phase])) continue;
                if (predicate != null && !predicate.test(entity)) continue;
                result.add(entity);
                if (limited && result.size() >= cap) return true;
            }
            return false;
        }

        void verify() {
            this.reset();
            for (int phase = 0; phase < PHASES; ++phase) {
                this.update(phase);
                for (boolean filtered : new boolean[] {false, true}) {
                    for (int requestedCap : new int[] {1, 8, this.entities.length + 1, Integer.MAX_VALUE, -1}) {
                        final boolean limited = requestedCap >= 0;
                        final int cap = limited ? requestedCap : Integer.MAX_VALUE;
                        for (boolean prefix : new boolean[] {false, true}) {
                            final ArrayList<Entity> expected = new ArrayList<>();
                            if (prefix) expected.add(this.entities[0]);
                            final ArrayList<Integer> expectedCalls = new ArrayList<>();
                            final ArrayList<Integer> actualCalls = new ArrayList<>();
                            final Predicate<Entity> referencePredicate = !filtered ? null : entity -> {
                                expectedCalls.add(entity.getId());
                                return FILTER.test(entity);
                            };
                            final Predicate<Entity> productionPredicate = !filtered ? null : entity -> {
                                actualCalls.add(entity.getId());
                                return FILTER.test(entity);
                            };
                            final boolean expectedCap = this.reference(phase, referencePredicate, limited, cap, expected);
                            final boolean actualCap = this.query(phase, productionPredicate, limited, cap, prefix);
                            final String context = this.name() + " phase=" + phase + " cap=" + cap + " limited=" + limited
                                + " filtered=" + filtered + " prefix=" + prefix;
                            if (actualCap != expectedCap || !actualCalls.equals(expectedCalls)) {
                                throw new AssertionError("Cap/predicate parity failed: " + context);
                            }
                            assertOrder(expected, this.into, context);
                        }
                    }
                }
            }
            this.reset();
            this.query(0, null, false, Integer.MAX_VALUE, false);
            emit("parity case=%s phases=%d ordered-identity=pass cap-predicate-trace=pass real-updates=pass",
                this.name(), PHASES);
        }

        void reportRoute(boolean available, boolean ffm) throws ReflectiveOperationException {
            this.query(0, null, false, Integer.MAX_VALUE, false);
            final Object collection = read(this.slice, "allEntities");
            final Object section = ((Object[]) read(collection, "entitiesBySection"))[0];
            final boolean grid = read(section, "spatialAabbs") != null;
            final boolean rejected = (boolean) read(section, "spatialAabbRejected");
            final boolean plane = read(section, "aabbs") != null;
            final int stride = ((Object[]) read(section, "storage")).length;
            final boolean ffmShape = this.entities.length == 256 && stride == 256;
            final boolean expectedPlane = !this.indexed && available && (!ffm || ffmShape);
            if (grid != this.indexed || rejected == this.indexed || plane != expectedPlane
                || this.slice.hasNativeAabbCache() != (grid || plane)) {
                throw new AssertionError("Unexpected production selector: " + this.name()
                    + " grid=" + grid + " rejected=" + rejected + " plane=" + plane
                    + " expected-plane=" + expectedPlane + " stride=" + stride);
            }
            final String route = grid ? "spatial-index" : plane ? ffm ? "ffm" : "jni" : "java-linear";
            emit("route case=%s route=%s grid=%b grid-rejected=%b plane=%b count=%d stride=%d ffm-256-critical-eligible=%b",
                this.name(), route, grid, rejected, plane, this.entities.length, stride,
                plane && ffm && ffmShape);
        }
    }

    private static void assertOrder(List<Entity> expected, List<Entity> actual, String context) {
        if (expected.size() != actual.size()) {
            throw new AssertionError("Result size mismatch: " + context
                + " expected=" + expected.size() + " actual=" + actual.size());
        }
        for (int index = 0; index < expected.size(); ++index) {
            if (expected.get(index) != actual.get(index)) {
                throw new AssertionError("Result identity/order mismatch: " + context + " index=" + index);
            }
        }
    }

    static final class FixtureEntity extends Entity {
        FixtureEntity(int id) {
            super(EntityType.PIG, null);
            this.setId(id);
        }

        @Override
        public void setPos(double x, double y, double z) {
            // Constructor-only fixture hook; timed bounds updates use the final production setter.
        }

        @Override
        protected void defineSynchedData(SynchedEntityData.Builder builder) {}

        @Override
        public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
            return false;
        }

        @Override
        protected void readAdditionalSaveData(ValueInput input) {}

        @Override
        protected void addAdditionalSaveData(ValueOutput output) {}
    }
}
