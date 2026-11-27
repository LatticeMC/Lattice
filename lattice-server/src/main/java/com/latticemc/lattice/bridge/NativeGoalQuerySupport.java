package com.latticemc.lattice.bridge;

import com.latticemc.lattice.nativelib.NativeEntityQuery;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

        final Map<Integer, T> byId = new HashMap<>(candidates.size());
        final Columns columns = new Columns(candidates.size());
        int columnCount = 0;
        for (int i = candidates.size() - 1; i >= 0; --i) {
            final T entity = candidates.get(i);
            final AABB box = entity.getBoundingBox();
            byId.put(entity.getId(), entity);
            columns.set(columnCount++,
                    entity.getId(),
                    BuiltInRegistries.ENTITY_TYPE.getId(entity.getType()),
                    entity.getX(), entity.getY(), entity.getZ(),
                    box.minX, box.minY, box.minZ,
                    box.maxX, box.maxY, box.maxZ,
                    entity.isAlive(),
                    entity.isSpectator());
        }

        final int[] nearestIds = NativeEntityQuery.queryAll(
                area.minX, area.minY, area.minZ,
                area.maxX, area.maxY, area.maxZ,
                columns.trimToSize(columnCount).entityIds, columns.entityTypeIds,
                columns.positions, columns.aabbs, columns.alive, columns.spectator,
                null,
                source != null ? NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC : NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC,
                source != null ? source.getId() : -1,
                true,
                x, y, z);
        for (int id : nearestIds) {
            final T candidate = byId.get(id);
            if (candidate != null && targetingConditions.test(level, source, candidate)) {
                return candidate;
            }
        }
        return null;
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

        final Map<Integer, T> byId = new HashMap<>(candidates.size());
        final Columns columns = new Columns(candidates.size());
        int columnCount = 0;
        for (int i = candidates.size() - 1; i >= 0; --i) {
            final T entity = candidates.get(i);
            final AABB box = entity.getBoundingBox();
            byId.put(entity.getId(), entity);
            columns.set(columnCount++,
                    entity.getId(),
                    BuiltInRegistries.ENTITY_TYPE.getId(entity.getType()),
                    entity.getX(), entity.getY(), entity.getZ(),
                    box.minX, box.minY, box.minZ,
                    box.maxX, box.maxY, box.maxZ,
                    entity.isAlive(),
                    entity.isSpectator());
        }

        final int[] nearestIds = NativeEntityQuery.queryAll(
                area.minX, area.minY, area.minZ,
                area.maxX, area.maxY, area.maxZ,
                columns.trimToSize(columnCount).entityIds, columns.entityTypeIds,
                columns.positions, columns.aabbs, columns.alive, columns.spectator,
                null,
                predicateKind,
                source.getId(),
                true,
                x, y, z);
        final List<T> sorted = new ArrayList<>(nearestIds.length);
        for (int id : nearestIds) {
            final T candidate = byId.get(id);
            if (candidate != null && filter.test(candidate)) {
                sorted.add(candidate);
            }
        }
        return sorted;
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

        final AABB area = AABB.ofSize(new net.minecraft.world.phys.Vec3(x, y, z), range * 2.0, range * 2.0, range * 2.0);
        final Map<Integer, Player> byId = new HashMap<>(players.size());
        final Columns columns = new Columns(players.size());
        int columnCount = 0;
        for (int i = players.size() - 1; i >= 0; --i) {
            final Player player = players.get(i);
            final AABB box = player.getBoundingBox();
            byId.put(player.getId(), player);
            columns.set(columnCount++,
                    player.getId(),
                    BuiltInRegistries.ENTITY_TYPE.getId(player.getType()),
                    player.getX(), player.getY(), player.getZ(),
                    box.minX, box.minY, box.minZ,
                    box.maxX, box.maxY, box.maxZ,
                    player.isAlive(),
                    player.isSpectator());
        }

        final int[] nearestIds = NativeEntityQuery.queryAll(
                area.minX, area.minY, area.minZ,
                area.maxX, area.maxY, area.maxZ,
                columns.trimToSize(columnCount).entityIds, columns.entityTypeIds,
                columns.positions, columns.aabbs, columns.alive, columns.spectator,
                null,
                NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC,
                -1,
                true,
                x, y, z);
        final double maxDistanceSq = range * range;
        for (int id : nearestIds) {
            final Player player = byId.get(id);
            if (player != null && player.distanceToSqr(x, y, z) < maxDistanceSq && filter.test(player)) {
                return player;
            }
        }
        return null;
    }

    private static final class Columns {
        private int[] entityIds;
        private int[] entityTypeIds;
        private double[] positions;
        private double[] aabbs;
        private boolean[] alive;
        private boolean[] spectator;

        private Columns(int capacity) {
            this.entityIds = new int[capacity];
            this.entityTypeIds = new int[capacity];
            this.positions = new double[capacity * NativeEntityQuery.POSITION_STRIDE];
            this.aabbs = new double[capacity * NativeEntityQuery.AABB_STRIDE];
            this.alive = new boolean[capacity];
            this.spectator = new boolean[capacity];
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

        private Columns trimToSize(int count) {
            if (count == this.entityIds.length) return this;
            this.entityIds = Arrays.copyOf(this.entityIds, count);
            this.entityTypeIds = Arrays.copyOf(this.entityTypeIds, count);
            this.positions = Arrays.copyOf(this.positions, count * NativeEntityQuery.POSITION_STRIDE);
            this.aabbs = Arrays.copyOf(this.aabbs, count * NativeEntityQuery.AABB_STRIDE);
            this.alive = Arrays.copyOf(this.alive, count);
            this.spectator = Arrays.copyOf(this.spectator, count);
            return this;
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
