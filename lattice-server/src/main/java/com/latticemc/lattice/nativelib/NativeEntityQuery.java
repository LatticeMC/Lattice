package com.latticemc.lattice.nativelib;

import java.util.Arrays;

public final class NativeEntityQuery {
    public static final int POSITION_STRIDE = 3;
    public static final int AABB_STRIDE = 6;
    private static final int FFM_SORTED_MIN_CANDIDATES = 512;
    private static final int FFM_SORTED_MAX_CANDIDATES = 1024;
    private static final int BACKEND_UNAVAILABLE = -1;
    private static volatile boolean countedNativeQueryUnavailable;

    private NativeEntityQuery() {}

    public record EntitySnapshot(
            int id,
            int typeId,
            double x, double y, double z,
            double bbMinX, double bbMinY, double bbMinZ,
            double bbMaxX, double bbMaxY, double bbMaxZ,
            boolean isAlive,
            boolean isSpectator) {}

    public enum PredicateKind {
        NONE(0),
        IS_ALIVE(1),
        IS_ALIVE_NOT_SELF(2),
        IS_ALIVE_NOT_SPEC(3),
        IS_ALIVE_NOT_SELF_NOT_SPEC(4);

        private final int nativeId;

        PredicateKind(int nativeId) {
            this.nativeId = nativeId;
        }
    }

    public static boolean isAvailable() {
        LatticeNative.ensureLoaded();
        return LatticeNative.isLoaded();
    }

    /**
     * Returns all built-in matches. Use this entry point when a Java predicate
     * will filter the result, so truncation cannot hide an acceptable candidate.
     */
    public static int[] queryAll(double queryMinX, double queryMinY, double queryMinZ,
                                double queryMaxX, double queryMaxY, double queryMaxZ,
                                EntitySnapshot[] entities, int[] allowedTypeIds,
                                PredicateKind predicateKind, int excludedEntityId,
                                boolean sortByDistance, double refX, double refY, double refZ) {
        return query(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                entities, allowedTypeIds, predicateKind, excludedEntityId,
                sortByDistance, 0, refX, refY, refZ);
    }

    /**
     * Limits built-in matches before any caller-side filtering. Zero is unlimited;
     * positive limits are not suitable for subsequent Java predicates.
     */
    public static int[] query(double queryMinX, double queryMinY, double queryMinZ,
                              double queryMaxX, double queryMaxY, double queryMaxZ,
                              EntitySnapshot[] entities,
                              int[] allowedTypeIds,
                              PredicateKind predicateKind,
                              int excludedEntityId,
                              boolean sortByDistance,
                              int maxResults,
                              double refX, double refY, double refZ) {
        if (entities == null) throw new IllegalArgumentException("null entities");
        if (predicateKind == null) throw new IllegalArgumentException("null predicate kind");
        if (maxResults < 0) throw new IllegalArgumentException("negative max results");
        if (entities.length == 0) return new int[0];

        final int[] entityIds = new int[entities.length];
        final int[] entityTypeIds = new int[entities.length];
        final double[] positions = new double[entities.length * POSITION_STRIDE];
        final double[] aabbs = new double[entities.length * AABB_STRIDE];
        final boolean[] alive = new boolean[entities.length];
        final boolean[] spectator = new boolean[entities.length];
        for (int i = 0; i < entities.length; ++i) {
            final EntitySnapshot entity = entities[i];
            entityIds[i] = entity.id();
            entityTypeIds[i] = entity.typeId();
            int positionBase = i * POSITION_STRIDE;
            positions[positionBase] = entity.x();
            positions[positionBase + 1] = entity.y();
            positions[positionBase + 2] = entity.z();
            int boxBase = i * AABB_STRIDE;
            aabbs[boxBase] = entity.bbMinX();
            aabbs[boxBase + 1] = entity.bbMinY();
            aabbs[boxBase + 2] = entity.bbMinZ();
            aabbs[boxBase + 3] = entity.bbMaxX();
            aabbs[boxBase + 4] = entity.bbMaxY();
            aabbs[boxBase + 5] = entity.bbMaxZ();
            alive[i] = entity.isAlive();
            spectator[i] = entity.isSpectator();
        }

        return query(queryMinX, queryMinY, queryMinZ,
                queryMaxX, queryMaxY, queryMaxZ,
                entityIds, entityTypeIds, positions, aabbs, alive, spectator,
                allowedTypeIds, predicateKind, excludedEntityId,
                sortByDistance, maxResults, refX, refY, refZ);
    }

    /**
     * Returns all built-in matches from caller-owned column arrays. The arrays
     * are read during this call and are never retained by the query.
     */
    public static int[] queryAll(double queryMinX, double queryMinY, double queryMinZ,
                                 double queryMaxX, double queryMaxY, double queryMaxZ,
                                 int[] entityIds, int[] entityTypeIds,
                                 double[] positions, double[] aabbs,
                                 boolean[] alive, boolean[] spectator,
                                 int[] allowedTypeIds,
                                 PredicateKind predicateKind,
                                 int excludedEntityId,
                                 boolean sortByDistance,
                                 double refX, double refY, double refZ) {
        return query(queryMinX, queryMinY, queryMinZ,
                queryMaxX, queryMaxY, queryMaxZ,
                entityIds, entityTypeIds, positions, aabbs, alive, spectator,
                allowedTypeIds, predicateKind, excludedEntityId,
                sortByDistance, 0, refX, refY, refZ);
    }

    /**
     * Limits built-in matches before any caller-side filtering. Zero is unlimited;
     * positive limits are not suitable for subsequent Java predicates.
     */
    public static int[] query(double queryMinX, double queryMinY, double queryMinZ,
                              double queryMaxX, double queryMaxY, double queryMaxZ,
                              int[] entityIds, int[] entityTypeIds,
                              double[] positions, double[] aabbs,
                              boolean[] alive, boolean[] spectator,
                              int[] allowedTypeIds,
                              PredicateKind predicateKind,
                              int excludedEntityId,
                              boolean sortByDistance,
                              int maxResults,
                              double refX, double refY, double refZ) {
        validateEntityColumns(entityIds, entityTypeIds, positions, aabbs, alive, spectator,
                predicateKind, maxResults);
        if (entityIds.length == 0) return new int[0];

        final int outputCapacity = maxResults > 0 ? Math.min(maxResults, entityIds.length) : entityIds.length;
        if (outputCapacity == 0) return new int[0];

        final int[] outputIds = new int[outputCapacity];
        final double[] outputDistances = sortByDistance ? new double[outputCapacity * 2] : null;
        final int count;
        final boolean loaded = LatticeNative.isLoaded();
        final ForeignQuery foreign = loaded ? availableForeignQuery() : null;
        if (foreign != null && preferFfm(entityIds.length, sortByDistance, maxResults, outputCapacity)) {
            count = foreign.query(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                    entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityIds.length,
                    allowedTypeIds, predicateKind.nativeId, excludedEntityId, sortByDistance, maxResults,
                    refX, refY, refZ, outputIds, outputDistances);
        } else if (foreign == null && loaded) {
            count = nativeQuery(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                    entityIds, entityTypeIds, positions, aabbs, alive, spectator,
                    allowedTypeIds, predicateKind.nativeId, excludedEntityId, sortByDistance, maxResults,
                    refX, refY, refZ, outputIds, outputDistances);
        } else {
            if (!loaded) LatticeNative.logFallbackOnce("entity_query", "native entity query unavailable");
            count = javaQueryCounted(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                    entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityIds.length,
                    allowedTypeIds, predicateKind, excludedEntityId, sortByDistance, maxResults,
                    refX, refY, refZ, outputIds, outputDistances);
        }
        return count == outputIds.length ? outputIds : Arrays.copyOf(outputIds, count);
    }

    /**
     * Queries the populated prefix of reusable column arrays. Only the returned
     * number of entries in outputIds is valid. No input or output is retained.
     */
    public static int queryInto(double queryMinX, double queryMinY, double queryMinZ,
                                double queryMaxX, double queryMaxY, double queryMaxZ,
                                int[] entityIds, int[] entityTypeIds,
                                double[] positions, double[] aabbs,
                                boolean[] alive, boolean[] spectator, int entityCount,
                                int[] allowedTypeIds, PredicateKind predicateKind, int excludedEntityId,
                                boolean sortByDistance, int maxResults,
                                double refX, double refY, double refZ,
                                int[] outputIds, double[] outputDistances) {
        validateArrays(entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                predicateKind, sortByDistance, maxResults, outputIds, outputDistances);
        if (entityCount == 0 || outputIds.length == 0) return 0;
        if (LatticeNative.isLoaded()) {
            ForeignQuery foreign = availableForeignQuery();
            if (foreign != null && preferFfm(entityCount, sortByDistance, maxResults, outputIds.length)
                    && outputIds != entityIds && outputIds != entityTypeIds && outputIds != allowedTypeIds
                    && outputDistances != positions && outputDistances != aabbs) {
                return foreign.query(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                        entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                        allowedTypeIds, predicateKind.nativeId, excludedEntityId, sortByDistance, maxResults,
                        refX, refY, refZ, outputIds, outputDistances);
            }
            if (foreign == null && !countedNativeQueryUnavailable) {
                try {
                    return nativeQueryCounted(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                            entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                            allowedTypeIds, predicateKind.nativeId, excludedEntityId, sortByDistance, maxResults,
                            refX, refY, refZ, outputIds, outputDistances);
                } catch (UnsatisfiedLinkError e) {
                    countedNativeQueryUnavailable = true;
                    LatticeNative.logFallbackOnce("entity_query_counted", e.getMessage());
                }
            }
        } else {
            LatticeNative.logFallbackOnce("entity_query", "native entity query unavailable");
        }
        return javaQueryCounted(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                allowedTypeIds, predicateKind, excludedEntityId, sortByDistance, maxResults,
                refX, refY, refZ, outputIds, outputDistances);
    }

    // Same inputs as nativeQueryCounted for backend comparisons. -1 means the requested backend is absent.
    static int queryJniCounted(double queryMinX, double queryMinY, double queryMinZ,
                               double queryMaxX, double queryMaxY, double queryMaxZ,
                               int[] entityIds, int[] entityTypeIds, double[] positions, double[] aabbs,
                               boolean[] alive, boolean[] spectator, int entityCount,
                               int[] allowedTypeIds, int predicateKind, int excludedEntityId,
                               boolean sortByDistance, int maxResults, double refX, double refY, double refZ,
                               int[] outputIds, double[] outputDistances) {
        if (!isAvailable()) return BACKEND_UNAVAILABLE;
        try {
            return nativeQueryCounted(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                    entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                    allowedTypeIds, predicateKind, excludedEntityId, sortByDistance, maxResults,
                    refX, refY, refZ, outputIds, outputDistances);
        } catch (UnsatisfiedLinkError absentSymbol) {
            return BACKEND_UNAVAILABLE;
        }
    }

    static int queryFfmCounted(double queryMinX, double queryMinY, double queryMinZ,
                               double queryMaxX, double queryMaxY, double queryMaxZ,
                               int[] entityIds, int[] entityTypeIds, double[] positions, double[] aabbs,
                               boolean[] alive, boolean[] spectator, int entityCount,
                               int[] allowedTypeIds, int predicateKind, int excludedEntityId,
                               boolean sortByDistance, int maxResults, double refX, double refY, double refZ,
                               int[] outputIds, double[] outputDistances) {
        if (!isAvailable()) return BACKEND_UNAVAILABLE;
        ForeignQuery foreign = availableForeignQuery();
        if (foreign == null) return BACKEND_UNAVAILABLE;
        requireEntityColumns(entityIds, entityTypeIds, positions, aabbs, alive, spectator);
        validateEntityColumnSizes(entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount, maxResults);
        validateQueryOutputs(sortByDistance, outputIds, outputDistances);
        return foreign.query(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                allowedTypeIds, predicateKind, excludedEntityId, sortByDistance, maxResults,
                refX, refY, refZ, outputIds, outputDistances);
    }

    private static ForeignQuery availableForeignQuery() {
        ForeignQuery foreign = Foreign.QUERY;
        return foreign != null && foreign.isAvailable() ? foreign : null;
    }

    static boolean preferFfm(int entityCount, boolean sortByDistance, int maxResults, int outputCapacity) {
        // Larger reusable output arrays increase native scratch even when the populated prefix is unchanged.
        return sortByDistance && entityCount >= FFM_SORTED_MIN_CANDIDATES && entityCount <= FFM_SORTED_MAX_CANDIDATES
                && outputCapacity == entityCount && (maxResults == 0 || maxResults >= entityCount);
    }

    interface ForeignQuery {
        boolean isAvailable();

        int query(double queryMinX, double queryMinY, double queryMinZ,
                  double queryMaxX, double queryMaxY, double queryMaxZ,
                  int[] entityIds, int[] entityTypeIds, double[] positions, double[] aabbs,
                  boolean[] alive, boolean[] spectator, int entityCount,
                  int[] allowedTypeIds, int predicateKind, int excludedEntityId,
                  boolean sortByDistance, int maxResults, double refX, double refY, double refZ,
                  int[] outputIds, double[] outputDistances);
    }

    private static final class Foreign {
        private static final ForeignQuery QUERY = EntityForeign.load(ForeignQuery.class, "QueryFfm");
    }

    public static int javaQuery(double queryMinX, double queryMinY, double queryMinZ,
                                double queryMaxX, double queryMaxY, double queryMaxZ,
                                int[] entityIds, int[] entityTypeIds,
                                double[] positions, double[] aabbs,
                                boolean[] alive, boolean[] spectator,
                                int[] allowedTypeIds,
                                PredicateKind predicateKind,
                                int excludedEntityId,
                                boolean sortByDistance,
                                int maxResults,
                                double refX, double refY, double refZ,
                                int[] outputIds,
                                double[] outputDistances) {
        final int entityCount = entityIds == null ? 0 : entityIds.length;
        validateArrays(entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                predicateKind, sortByDistance, maxResults, outputIds, outputDistances);
        return javaQueryCounted(queryMinX, queryMinY, queryMinZ, queryMaxX, queryMaxY, queryMaxZ,
                entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                allowedTypeIds, predicateKind, excludedEntityId, sortByDistance, maxResults,
                refX, refY, refZ, outputIds, outputDistances);
    }

    private static int javaQueryCounted(double queryMinX, double queryMinY, double queryMinZ,
                                        double queryMaxX, double queryMaxY, double queryMaxZ,
                                        int[] entityIds, int[] entityTypeIds,
                                        double[] positions, double[] aabbs,
                                        boolean[] alive, boolean[] spectator, int entityCount,
                                        int[] allowedTypeIds, PredicateKind predicateKind, int excludedEntityId,
                                        boolean sortByDistance, int maxResults,
                                        double refX, double refY, double refZ,
                                        int[] outputIds, double[] outputDistances) {
        int count = 0;
        final int limit = maxResults > 0 ? Math.min(maxResults, outputIds.length) : outputIds.length;
        if (limit == 0) return 0;
        for (int i = 0; i < entityCount; ++i) {
            if (!typeAllowed(entityTypeIds[i], allowedTypeIds)) continue;
            if (!predicateAllowed(entityIds[i], alive[i], spectator[i], predicateKind, excludedEntityId)) continue;
            int boxBase = i * AABB_STRIDE;
            boolean overlap = queryMinX <= aabbs[boxBase + 3] && queryMaxX >= aabbs[boxBase]
                    && queryMinY <= aabbs[boxBase + 4] && queryMaxY >= aabbs[boxBase + 1]
                    && queryMinZ <= aabbs[boxBase + 5] && queryMaxZ >= aabbs[boxBase + 2];
            if (!overlap) continue;
            double distance = 0.0;
            if (sortByDistance) {
                int positionBase = i * POSITION_STRIDE;
                double dx = positions[positionBase] - refX;
                double dy = positions[positionBase + 1] - refY;
                double dz = positions[positionBase + 2] - refZ;
                distance = dx * dx + dy * dy + dz * dz;
            }
            if (!sortByDistance) {
                outputIds[count] = entityIds[i];
                if (outputDistances != null) outputDistances[count] = 0.0;
                if (++count == limit) return count;
                continue;
            }
            if (count < limit) {
                outputIds[count] = entityIds[i];
                outputDistances[count++] = distance;
                outputDistances[outputIds.length + count - 1] = i;
                continue;
            }
            int farthest = 0;
            for (int j = 1; j < count; ++j) {
                if (outputDistances[j] > outputDistances[farthest]
                        || outputDistances[j] == outputDistances[farthest]
                        && outputDistances[outputIds.length + j] < outputDistances[outputIds.length + farthest]) {
                    farthest = j;
                }
            }
            if (distance < outputDistances[farthest]
                    || distance == outputDistances[farthest] && i > outputDistances[outputIds.length + farthest]) {
                outputIds[farthest] = entityIds[i];
                outputDistances[farthest] = distance;
                outputDistances[outputIds.length + farthest] = i;
            }
        }
        if (sortByDistance) {
            for (int i = 1; i < count; ++i) {
                int id = outputIds[i];
                double distance = outputDistances[i];
                double ordinal = outputDistances[outputIds.length + i];
                int j = i - 1;
                while (j >= 0 && (outputDistances[j] > distance
                        || outputDistances[j] == distance && outputDistances[outputIds.length + j] < ordinal)) {
                    outputIds[j + 1] = outputIds[j];
                    outputDistances[j + 1] = outputDistances[j];
                    outputDistances[outputIds.length + j + 1] = outputDistances[outputIds.length + j];
                    --j;
                }
                outputIds[j + 1] = id;
                outputDistances[j + 1] = distance;
                outputDistances[outputIds.length + j + 1] = ordinal;
            }
        }
        return count;
    }

    private static void validateArrays(int[] entityIds, int[] entityTypeIds,
                                       double[] positions, double[] aabbs,
                                       boolean[] alive, boolean[] spectator, int entityCount,
                                       PredicateKind predicateKind, boolean sortByDistance,
                                       int maxResults, int[] outputIds, double[] outputDistances) {
        validateEntityColumns(entityIds, entityTypeIds, positions, aabbs, alive, spectator, entityCount,
                predicateKind, maxResults);
        validateQueryOutputs(sortByDistance, outputIds, outputDistances);
    }

    private static void validateQueryOutputs(boolean sortByDistance, int[] outputIds, double[] outputDistances) {
        if (outputIds == null) throw new IllegalArgumentException("null output ids");
        if (sortByDistance && outputDistances == null) {
            throw new IllegalArgumentException("null sorted distances");
        }
        final long distanceCapacity = (long) outputIds.length * (sortByDistance ? 2 : 1);
        if (outputDistances != null && outputDistances.length < distanceCapacity) {
            throw new IllegalArgumentException("distances too short");
        }
    }

    private static void validateEntityColumns(int[] entityIds, int[] entityTypeIds,
                                              double[] positions, double[] aabbs,
                                              boolean[] alive, boolean[] spectator,
                                              PredicateKind predicateKind, int maxResults) {
        validateEntityColumns(entityIds, entityTypeIds, positions, aabbs, alive, spectator,
                entityIds == null ? 0 : entityIds.length, predicateKind, maxResults);
    }

    private static void validateEntityColumns(int[] entityIds, int[] entityTypeIds,
                                              double[] positions, double[] aabbs,
                                              boolean[] alive, boolean[] spectator, int count,
                                              PredicateKind predicateKind, int maxResults) {
        requireEntityColumns(entityIds, entityTypeIds, positions, aabbs, alive, spectator);
        if (predicateKind == null) throw new IllegalArgumentException("null predicate kind");
        validateEntityColumnSizes(entityIds, entityTypeIds, positions, aabbs, alive, spectator, count, maxResults);
    }

    private static void requireEntityColumns(int[] entityIds, int[] entityTypeIds, double[] positions, double[] aabbs,
                                             boolean[] alive, boolean[] spectator) {
        if (entityIds == null || entityTypeIds == null || positions == null || aabbs == null
                || alive == null || spectator == null) {
            throw new IllegalArgumentException("null entity arrays");
        }
    }

    private static void validateEntityColumnSizes(int[] entityIds, int[] entityTypeIds,
                                                  double[] positions, double[] aabbs,
                                                  boolean[] alive, boolean[] spectator, int count, int maxResults) {
        if (maxResults < 0) throw new IllegalArgumentException("negative max results");
        if (count < 0) throw new IllegalArgumentException("negative entity count");
        if (entityIds.length < count || entityTypeIds.length < count || alive.length < count || spectator.length < count
                || positions.length < (long) count * POSITION_STRIDE
                || aabbs.length < (long) count * AABB_STRIDE) {
            throw new IllegalArgumentException("entity arrays too short");
        }
    }

    private static boolean typeAllowed(int typeId, int[] allowedTypeIds) {
        if (allowedTypeIds == null || allowedTypeIds.length == 0) return true;
        for (int allowed : allowedTypeIds) {
            if (allowed == typeId) return true;
        }
        return false;
    }

    private static boolean predicateAllowed(int entityId, boolean alive, boolean spectator,
                                            PredicateKind predicateKind, int excludedEntityId) {
        return switch (predicateKind) {
            case NONE -> true;
            case IS_ALIVE -> alive;
            case IS_ALIVE_NOT_SELF -> alive && entityId != excludedEntityId;
            case IS_ALIVE_NOT_SPEC -> alive && !spectator;
            case IS_ALIVE_NOT_SELF_NOT_SPEC -> alive && entityId != excludedEntityId && !spectator;
        };
    }

    private static native int nativeQueryCounted(
            double queryMinX, double queryMinY, double queryMinZ,
            double queryMaxX, double queryMaxY, double queryMaxZ,
            int[] entityIds, int[] entityTypeIds, double[] entityPositions, double[] entityBoundingBoxes,
            boolean[] entityAlive, boolean[] entitySpectator, int entityCount,
            int[] allowedTypeIds, int predicateKind, int excludedEntityId, boolean sortByDistance,
            int maxResults, double refX, double refY, double refZ, int[] outputIds, double[] outputDistances);

    private static native int nativeQuery(
            double queryMinX, double queryMinY, double queryMinZ,
            double queryMaxX, double queryMaxY, double queryMaxZ,
            int[] entityIds,
            int[] entityTypeIds,
            double[] entityPositions,
            double[] entityBoundingBoxes,
            boolean[] entityAlive,
            boolean[] entitySpectator,
            int[] allowedTypeIds,
            int predicateKind,
            int excludedEntityId,
            boolean sortByDistance,
            int maxResults,
            double refX, double refY, double refZ,
            int[] outputIds,
            double[] outputDistances);
}
