package com.latticemc.lattice.bridge;

import com.latticemc.lattice.nativelib.NativeEntityQuery;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EntityGetter;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

public final class NativeGoalQuerySupport {
    private static final int MIN_NATIVE_CANDIDATES = 8;
    private static final ThreadLocal<Scratch> QUERY_SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private NativeGoalQuerySupport() {}

    public static <T extends LivingEntity> @Nullable T findNearestEntity(LivingEntity source,
                                                                         ServerLevel level,
                                                                         List<? extends T> candidates,
                                                                         TargetingConditions targetingConditions,
                                                                         AABB area,
                                                                         double x,
                                                                         double y,
                                                                         double z) {
        return findNearestEntityNullableSource(source, level, candidates, targetingConditions, area, x, y, z);
    }

    public static <T extends LivingEntity> @Nullable T findNearestEntityNullableSource(@Nullable LivingEntity source,
                                                                                       ServerLevel level,
                                                                                       List<? extends T> candidates,
                                                                                       TargetingConditions targetingConditions,
                                                                                       AABB area,
                                                                                       double x,
                                                                                       double y,
                                                                                       double z) {
        if (!NativeEntityQuery.isAvailable() || candidates.size() < MIN_NATIVE_CANDIDATES) {
            return lattice$findNearestEntityFallback(level, source, candidates, targetingConditions, x, y, z);
        }

        final Scratch scratch = acquireScratch();
        try {
            scratch.fill(candidates);
            final int matches = scratch.query(area.minX, area.minY, area.minZ, area.maxX, area.maxY, area.maxZ,
                    source != null ? NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC
                            : NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC,
                    source != null ? source.getId() : -1, x, y, z);
            for (int i = 0; i < matches; ++i) {
                final T candidate = scratch.result(i);
                if (candidate != null && targetingConditions.test(level, source, candidate)) {
                    return candidate;
                }
            }
            return null;
        } finally {
            scratch.release();
        }
    }

    public static <T extends LivingEntity> List<T> sortByDistance(LivingEntity source,
                                                                  List<? extends T> candidates,
                                                                  AABB area,
                                                                  double x,
                                                                  double y,
                                                                  double z,
                                                                  Predicate<? super T> filter,
                                                                  NativeEntityQuery.PredicateKind predicateKind) {
        if (!NativeEntityQuery.isAvailable() || candidates.size() < MIN_NATIVE_CANDIDATES) {
            return lattice$sortByDistanceFallback(candidates, x, y, z, filter);
        }

        final Scratch scratch = acquireScratch();
        try {
            scratch.fill(candidates);
            final int matches = scratch.query(area.minX, area.minY, area.minZ, area.maxX, area.maxY, area.maxZ,
                    predicateKind, source.getId(), x, y, z);
            final List<T> sorted = new ObjectArrayList<>(matches);
            for (int i = 0; i < matches; ++i) {
                final T candidate = scratch.result(i);
                if (candidate != null && filter.test(candidate)) {
                    sorted.add(candidate);
                }
            }
            return sorted;
        } finally {
            scratch.release();
        }
    }

    public static @Nullable Player findNearestPlayer(EntityGetter level,
                                                     double x,
                                                     double y,
                                                     double z,
                                                     double range,
                                                     Predicate<? super Player> filter) {
        final List<? extends Player> players = level.players();
        if (!NativeEntityQuery.isAvailable() || players.size() < MIN_NATIVE_CANDIDATES) {
            return lattice$findNearestPlayerFallback(players, x, y, z, range, filter);
        }

        final Scratch scratch = acquireScratch();
        try {
            scratch.fill(players);
            // Normalize the corners the same way as AABB.ofSize, including negative ranges.
            final double halfSize = range * 2.0 / 2.0;
            final int matches = scratch.query(
                    Math.min(x - halfSize, x + halfSize), Math.min(y - halfSize, y + halfSize), Math.min(z - halfSize, z + halfSize),
                    Math.max(x - halfSize, x + halfSize), Math.max(y - halfSize, y + halfSize), Math.max(z - halfSize, z + halfSize),
                    NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC, -1, x, y, z);
            final double maxDistanceSq = range * range;
            for (int i = 0; i < matches; ++i) {
                final Player player = scratch.result(i);
                if (player != null && player.distanceToSqr(x, y, z) < maxDistanceSq && filter.test(player)) {
                    return player;
                }
            }
            return null;
        } finally {
            scratch.release();
        }
    }

    private static Scratch acquireScratch() {
        Scratch scratch = QUERY_SCRATCH.get();
        // A targeting predicate can reenter the query before the caller has consumed its results.
        while (scratch.inUse) {
            if (scratch.next == null) scratch.next = new Scratch();
            scratch = scratch.next;
        }
        scratch.inUse = true;
        return scratch;
    }

    private static final class Scratch {
        private final Int2ObjectOpenHashMap<LivingEntity> byId = new Int2ObjectOpenHashMap<>();
        private Scratch next;
        private boolean inUse;
        private int count;
        private int[] entityIds;
        private int[] entityTypeIds;
        private double[] positions;
        private double[] aabbs;
        private boolean[] alive;
        private boolean[] spectator;
        private int[] outputIds;
        private double[] outputDistances;

        private void fill(List<? extends LivingEntity> candidates) {
            final int candidateCount = candidates.size();
            if (this.entityIds == null || this.entityIds.length < candidateCount) {
                final int capacity = Math.max(candidateCount, this.entityIds == null
                        ? MIN_NATIVE_CANDIDATES : this.entityIds.length + (this.entityIds.length >> 1));
                // Keep the old set usable if one of the allocations fails.
                final int[] newEntityIds = new int[capacity];
                final int[] newEntityTypeIds = new int[capacity];
                final double[] newPositions = new double[capacity * NativeEntityQuery.POSITION_STRIDE];
                final double[] newAabbs = new double[capacity * NativeEntityQuery.AABB_STRIDE];
                final boolean[] newAlive = new boolean[capacity];
                final boolean[] newSpectator = new boolean[capacity];
                final int[] newOutputIds = new int[capacity];
                final double[] newOutputDistances = new double[capacity * 2];
                this.byId.ensureCapacity(capacity);
                this.entityIds = newEntityIds;
                this.entityTypeIds = newEntityTypeIds;
                this.positions = newPositions;
                this.aabbs = newAabbs;
                this.alive = newAlive;
                this.spectator = newSpectator;
                this.outputIds = newOutputIds;
                this.outputDistances = newOutputDistances;
            }
            for (int i = candidateCount - 1; i >= 0; --i) {
                final LivingEntity entity = candidates.get(i);
                final AABB box = entity.getBoundingBox();
                this.byId.put(entity.getId(), entity);
                this.set(this.count++, entity.getId(), BuiltInRegistries.ENTITY_TYPE.getId(entity.getType()),
                        entity.getX(), entity.getY(), entity.getZ(),
                        box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, entity.isAlive(), entity.isSpectator());
            }
        }

        private int query(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                          NativeEntityQuery.PredicateKind predicateKind, int excludedId, double x, double y, double z) {
            return NativeEntityQuery.queryInto(minX, minY, minZ, maxX, maxY, maxZ,
                    this.entityIds, this.entityTypeIds, this.positions, this.aabbs, this.alive, this.spectator, this.count,
                    null, predicateKind, excludedId, true, 0, x, y, z, this.outputIds, this.outputDistances);
        }

        @SuppressWarnings("unchecked")
        private <T extends LivingEntity> @Nullable T result(int index) {
            return (T) this.byId.get(this.outputIds[index]);
        }

        private void release() {
            this.byId.clear();
            this.count = 0;
            this.inUse = false;
        }

        private void set(int index, int id, int typeId,
                         double x, double y, double z,
                         double bbMinX, double bbMinY, double bbMinZ,
                         double bbMaxX, double bbMaxY, double bbMaxZ,
                         boolean isAlive, boolean isSpectator) {
            this.entityIds[index] = id;
            this.entityTypeIds[index] = typeId;
            final int positionBase = index * NativeEntityQuery.POSITION_STRIDE;
            this.positions[positionBase] = x;
            this.positions[positionBase + 1] = y;
            this.positions[positionBase + 2] = z;
            final int boxBase = index * NativeEntityQuery.AABB_STRIDE;
            this.aabbs[boxBase] = bbMinX;
            this.aabbs[boxBase + 1] = bbMinY;
            this.aabbs[boxBase + 2] = bbMinZ;
            this.aabbs[boxBase + 3] = bbMaxX;
            this.aabbs[boxBase + 4] = bbMaxY;
            this.aabbs[boxBase + 5] = bbMaxZ;
            this.alive[index] = isAlive;
            this.spectator[index] = isSpectator;
        }

    }

    private static <T extends LivingEntity> @Nullable T lattice$findNearestEntityFallback(ServerLevel level,
                                                                                           @Nullable LivingEntity source,
                                                                                           List<? extends T> candidates,
                                                                                           TargetingConditions targetingConditions,
                                                                                           double x,
                                                                                           double y,
                                                                                           double z) {
        double nearestDistance = -1.0;
        T nearest = null;
        for (T candidate : candidates) {
            if (!targetingConditions.test(level, source, candidate)) continue;
            final double distance = candidate.distanceToSqr(x, y, z);
            if (nearestDistance == -1.0 || distance < nearestDistance) {
                nearestDistance = distance;
                nearest = candidate;
            }
        }
        return nearest;
    }

    private static <T extends LivingEntity> List<T> lattice$sortByDistanceFallback(List<? extends T> candidates,
                                                                                    double x,
                                                                                    double y,
                                                                                    double z,
                                                                                    Predicate<? super T> filter) {
        final List<T> sorted = new ArrayList<>(candidates.size());
        for (T candidate : candidates) {
            if (filter.test(candidate)) {
                sorted.add(candidate);
            }
        }
        sorted.sort(Comparator.comparingDouble(candidate -> candidate.distanceToSqr(x, y, z)));
        return sorted;
    }

    private static @Nullable Player lattice$findNearestPlayerFallback(List<? extends Player> players,
                                                                      double x,
                                                                      double y,
                                                                      double z,
                                                                      double range,
                                                                      Predicate<? super Player> filter) {
        final double maxDistanceSq = range * range;
        double nearestDistance = -1.0;
        Player nearest = null;
        for (Player player : players) {
            if (!filter.test(player)) continue;
            final double distance = player.distanceToSqr(x, y, z);
            if (distance >= maxDistanceSq) continue;
            if (nearestDistance == -1.0 || distance < nearestDistance) {
                nearestDistance = distance;
                nearest = player;
            }
        }
        return nearest;
    }
}
