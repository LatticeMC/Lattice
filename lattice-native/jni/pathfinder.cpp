#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <new>
#include <stdexcept>

#include "jni_helper.hpp"
#include "lattice/pathfinder_service.h"
#include "world/entity/pathfinder.hpp"

namespace pf = lattice::world::entity;
namespace service = lattice::pathfinder_service;

namespace {

constexpr jint kPathfinderAbiVersion = 12;

// Called only after releasing every successful pin.
void throw_pathfinder_pin_oom(JNIEnv* env, const char* message) noexcept {
    if (!env->ExceptionCheck()) lattice::jni::throw_oom(env, message);
}

// Called from a catch handler, after all JNI array access has been released.
void translate_pathfinder_exception(JNIEnv* env) noexcept {
    if (env->ExceptionCheck()) return;
    try {
        throw;
    } catch (const std::bad_alloc& error) {
        lattice::jni::throw_oom(env, error.what());
    } catch (const std::overflow_error& error) {
        lattice::jni::throw_illegal_arg(env, error.what());
    } catch (const std::invalid_argument& error) {
        lattice::jni::throw_illegal_arg(env, error.what());
    } catch (const std::exception& error) {
        lattice::jni::throw_illegal_state(env, error.what());
    } catch (...) {
        lattice::jni::throw_illegal_state(env, "lattice pathfinder: unknown native exception");
    }
}

template <typename Cleanup>
class ScopedArrayRelease {
public:
    explicit ScopedArrayRelease(Cleanup& cleanup) noexcept : cleanup_(cleanup) {}
    ~ScopedArrayRelease() noexcept { cleanup_(); }

    ScopedArrayRelease(const ScopedArrayRelease&) = delete;
    ScopedArrayRelease& operator=(const ScopedArrayRelease&) = delete;

private:
    Cleanup& cleanup_;
};

[[nodiscard]] bool checked_positive_product(jint first, jint second, jint third,
                                            std::int64_t& result) noexcept {
    if (first <= 0 || second <= 0 || third <= 0) return false;
    const std::int64_t a = first;
    const std::int64_t b = second;
    const std::int64_t c = third;
    if (a > std::numeric_limits<std::int64_t>::max() / b) return false;
    const std::int64_t ab = a * b;
    if (ab > std::numeric_limits<std::int64_t>::max() / c) return false;
    result = ab * c;
    return true;
}

[[nodiscard]] bool endpoint_fits(jint minimum, jint size) noexcept {
    const std::int64_t endpoint = static_cast<std::int64_t>(minimum)
        + static_cast<std::int64_t>(size) - 1;
    return endpoint >= std::numeric_limits<jint>::min()
        && endpoint <= std::numeric_limits<jint>::max();
}

[[nodiscard]] bool expanded_endpoint_fits(jint minimum, jint size, jint entity_size) noexcept {
    if (size <= 0 || entity_size <= 0) return false;
    const std::int64_t state_min = static_cast<std::int64_t>(minimum) - 1;
    const std::int64_t state_max = static_cast<std::int64_t>(minimum)
        + static_cast<std::int64_t>(size) + static_cast<std::int64_t>(entity_size) - 1;
    return state_min >= std::numeric_limits<jint>::min()
        && state_max <= std::numeric_limits<jint>::max();
}

[[nodiscard]] bool output_array_covers(JNIEnv* env, jintArray output,
                                       jint max_visited_nodes) noexcept {
    if (max_visited_nodes <= 0) return false;
    const std::int64_t required = 3 + static_cast<std::int64_t>(max_visited_nodes) * 3;
    return required <= env->GetArrayLength(output);
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_PathfinderOptimizationBenchmark_nativeSelectMasks(
        JNIEnv*, jclass, jboolean fused) {
    pf::set_pathfinder_fused_masks_for_benchmark(fused != JNI_FALSE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_PathfinderOptimizationBenchmark_nativeSelectArithmetic(
        JNIEnv*, jclass, jboolean optimized) {
    pf::set_pathfinder_search_arithmetic_for_benchmark(optimized != JNI_FALSE);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_PathfinderOptimizationBenchmark_nativeSelectLifecycle(
        JNIEnv* env, jclass, jboolean legacy) try {
    service::legacy_refresh_for_benchmark(legacy != JNI_FALSE);
} catch (...) {
    translate_pathfinder_exception(env);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeAbiVersion(
        JNIEnv* /*env*/, jclass /*cls*/) {
    return kPathfinderAbiVersion;
}

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeCreateMirrorWorld(
        JNIEnv* env, jclass /*cls*/) try {
    return service::create_world();
} catch (...) {
    translate_pathfinder_exception(env);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeRetireMirrorWorld(
        JNIEnv* env, jclass /*cls*/, jlong worldKey) try {
    service::retire_world(worldKey);
} catch (...) {
    translate_pathfinder_exception(env);
}

JNIEXPORT jlongArray JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeMirrorLifecycleDiagnostics(
        JNIEnv* env, jclass /*cls*/) try {
    const auto diagnostics = service::diagnostics();
    std::array<jlong, 7> values{};
    for (std::size_t i = 0; i < values.size(); ++i) values[i] = diagnostics[i];
    jlongArray result = env->NewLongArray(static_cast<jsize>(values.size()));
    if (result) env->SetLongArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    return result;
} catch (...) {
    translate_pathfinder_exception(env);
    return nullptr;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeSetCardinalFastPathEnabled(
        JNIEnv* /*env*/, jclass /*cls*/, jboolean enabled) {
    pf::set_pathfinder_cardinal_fastpath_enabled(enabled != JNI_FALSE);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeSetCardinalFastPathStatsEnabled(
        JNIEnv* /*env*/, jclass /*cls*/, jboolean enabled) {
    pf::set_pathfinder_cardinal_fastpath_stats_enabled(enabled != JNI_FALSE);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeResetCardinalFastPathStats(
        JNIEnv* /*env*/, jclass /*cls*/) {
    pf::reset_pathfinder_cardinal_fastpath_stats();
}

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeCardinalFastPathHits(
        JNIEnv* /*env*/, jclass /*cls*/) {
    return static_cast<jlong>(pf::pathfinder_cardinal_fastpath_stats().hits);
}

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeCardinalFastPathCandidates(
        JNIEnv* /*env*/, jclass /*cls*/) {
    return static_cast<jlong>(pf::pathfinder_cardinal_fastpath_stats().candidates);
}

JNIEXPORT jlongArray JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeCardinalFastPathDiagnostics(
        JNIEnv* env, jclass /*cls*/) {
    constexpr std::size_t bucket_count = pf::kPathfinderCardinalFastPathBucketCount;
    constexpr jsize result_size = static_cast<jsize>(5 + bucket_count * 2);
    std::array<std::uint64_t, bucket_count> candidates{};
    std::array<std::uint64_t, bucket_count> hits{};
    pf::copy_pathfinder_cardinal_fastpath_buckets(candidates.data(), hits.data(), bucket_count);
    const pf::PathfinderCardinalFastPathStats totals = pf::pathfinder_cardinal_fastpath_stats();
    std::array<jlong, result_size> values{};
    values[0] = static_cast<jlong>(totals.hits);
    values[1] = static_cast<jlong>(totals.candidates);
    values[2] = static_cast<jlong>(totals.out_of_region_candidates);
    values[3] = static_cast<jlong>(totals.diagonal_hits);
    values[4] = static_cast<jlong>(totals.diagonal_candidates);
    for (std::size_t i = 0; i < bucket_count; ++i) {
        values[5 + i * 2] = static_cast<jlong>(candidates[i]);
        values[6 + i * 2] = static_cast<jlong>(hits[i]);
    }
    jlongArray result = env->NewLongArray(result_size);
    if (!result) return nullptr;
    env->SetLongArrayRegion(result, 0, result_size, values.data());
    return result;
}

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeFindPath(
        JNIEnv* env, jclass /*cls*/,
        jbyteArray jPathTypes,
        jfloatArray jFloorLevels,
        jint regionMinX, jint regionMinY, jint regionMinZ,
        jint regionSizeX, jint regionSizeY, jint regionSizeZ,
        jint startX, jint startY, jint startZ,
        jintArray jTargetX, jintArray jTargetY, jintArray jTargetZ,
        jint targetCount,
        jfloat maxRange, jint maxVisitedNodes, jint reachRange,
        jint entityWidth, jint entityHeight, jfloat maxUpStep,
        jint maxFallDistance, jfloatArray jPathfindingMalus,
        jfloat mobJumpHeight, jfloat bbWidth,
        jboolean canWalkOverFences, jboolean mobsIgnoreRails,
        jboolean canFloat, jboolean isAmphibious,
        jint levelMinY,
        jintArray jOutPath) try {
    if (!jPathTypes || !jTargetX || !jTargetY || !jTargetZ || !jPathfindingMalus || !jOutPath) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: null array");
        return 0L;
    }
    if (regionSizeX <= 0 || regionSizeY <= 0 || regionSizeZ <= 0
            || maxVisitedNodes <= 0 || maxRange <= 0.0F) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: invalid dimensions/config");
        return 0L;
    }
    if (!endpoint_fits(regionMinX, regionSizeX)
            || !endpoint_fits(regionMinY, regionSizeY)
            || !endpoint_fits(regionMinZ, regionSizeZ)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: region endpoint overflow");
        return 0L;
    }
    if (targetCount <= 0 || env->GetArrayLength(jTargetX) < targetCount
            || env->GetArrayLength(jTargetY) < targetCount
            || env->GetArrayLength(jTargetZ) < targetCount) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: target arrays too short");
        return 0L;
    }
    std::int64_t volume = 0;
    if (!checked_positive_product(regionSizeX, regionSizeY, regionSizeZ, volume)
            || volume > env->GetArrayLength(jPathTypes)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: path type array too short");
        return 0L;
    }
    const jsize malusCount = env->GetArrayLength(jPathfindingMalus);
    if (malusCount <= 0) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: empty malus array");
        return 0L;
    }
    if (!output_array_covers(env, jOutPath, maxVisitedNodes)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: output array too short");
        return 0L;
    }
    // floorLevels is optional: a null array means "assume integer cell Y",
    // which matches an empty collision shape. When present it must cover the
    // same cells as pathTypes since both are indexed identically.
    if (jFloorLevels && env->GetArrayLength(jFloorLevels) < volume) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: floor level array too short");
        return 0L;
    }

    jbyte* pathTypes = env->GetByteArrayElements(jPathTypes, nullptr);
    if (!pathTypes) {
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin path types");
        return 0L;
    }
    jint* targetX = env->GetIntArrayElements(jTargetX, nullptr);
    if (!targetX) {
        env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin target x");
        return 0L;
    }
    jint* targetY = env->GetIntArrayElements(jTargetY, nullptr);
    if (!targetY) {
        env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
        env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin target y");
        return 0L;
    }
    jint* targetZ = env->GetIntArrayElements(jTargetZ, nullptr);
    if (!targetZ) {
        env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
        env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin target z");
        return 0L;
    }
    jfloat* malus = env->GetFloatArrayElements(jPathfindingMalus, nullptr);
    if (!malus) {
        env->ReleaseIntArrayElements(jTargetZ, targetZ, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
        env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin malus");
        return 0L;
    }

    // Optional: a null array means "assume integer cell Y", so a failed pin is
    // only an error when the caller actually supplied the array.
    jfloat* floorLevels = nullptr;
    if (jFloorLevels) {
        floorLevels = env->GetFloatArrayElements(jFloorLevels, nullptr);
        if (!floorLevels) {
            env->ReleaseFloatArrayElements(jPathfindingMalus, malus, JNI_ABORT);
            env->ReleaseIntArrayElements(jTargetZ, targetZ, JNI_ABORT);
            env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
            env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
            env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
            throw_pathfinder_pin_oom(env, "lattice pathfinder: pin floor levels");
            return 0L;
        }
    }

    jint* out = env->GetIntArrayElements(jOutPath, nullptr);
    if (!out) {
        if (floorLevels) env->ReleaseFloatArrayElements(jFloorLevels, floorLevels, JNI_ABORT);
        env->ReleaseFloatArrayElements(jPathfindingMalus, malus, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetZ, targetZ, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
        env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin output");
        return 0L;
    }

    jint outputMode = JNI_ABORT;
    auto release_arrays = [&]() noexcept {
        env->ReleaseIntArrayElements(jOutPath, out, outputMode);
        if (floorLevels) env->ReleaseFloatArrayElements(jFloorLevels, floorLevels, JNI_ABORT);
        env->ReleaseFloatArrayElements(jPathfindingMalus, malus, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetZ, targetZ, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
        env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
        env->ReleaseByteArrayElements(jPathTypes, pathTypes, JNI_ABORT);
    };
    ScopedArrayRelease release{release_arrays};

    pf::PathfinderInputs inputs{};
    inputs.path_types = reinterpret_cast<const std::int8_t*>(pathTypes);
    inputs.floor_levels = reinterpret_cast<const float*>(floorLevels);
    inputs.region_min_x = regionMinX;
    inputs.region_min_y = regionMinY;
    inputs.region_min_z = regionMinZ;
    inputs.region_size_x = regionSizeX;
    inputs.region_size_y = regionSizeY;
    inputs.region_size_z = regionSizeZ;
    inputs.start_x = startX;
    inputs.start_y = startY;
    inputs.start_z = startZ;
    inputs.target_x = reinterpret_cast<const int*>(targetX);
    inputs.target_y = reinterpret_cast<const int*>(targetY);
    inputs.target_z = reinterpret_cast<const int*>(targetZ);
    inputs.target_count = targetCount;
    inputs.config.max_range = maxRange;
    inputs.config.max_visited_nodes = maxVisitedNodes;
    inputs.config.reach_range = reachRange;
    inputs.config.fudge = 1.5F;
    inputs.entity_width = entityWidth;
    inputs.entity_height = entityHeight;
    inputs.max_up_step = maxUpStep;
    inputs.max_fall_distance = maxFallDistance;
    inputs.pathfinding_malus = reinterpret_cast<const float*>(malus);
    inputs.pathfinding_malus_count = malusCount;
    inputs.mob_jump_height = mobJumpHeight;
    inputs.bb_width = bbWidth;
    inputs.can_walk_over_fences = canWalkOverFences != JNI_FALSE;
    inputs.mobs_ignore_rails = mobsIgnoreRails != JNI_FALSE;
    inputs.can_float = canFloat != JNI_FALSE;
    inputs.is_amphibious = isAmphibious != JNI_FALSE;
    inputs.level_min_y = levelMinY;

    const auto header = service::search_flat(inputs, reinterpret_cast<int*>(out));
    outputMode = 0;
    return header;
} catch (...) {
    translate_pathfinder_exception(env);
    return 0L;
}

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeFindPathFromStateSnapshot(
        JNIEnv* env, jclass /*cls*/,
        jintArray jStateCells, jbyteArray jDescriptorPathTypes, jfloatArray jDescriptorFloorHeights,
        jint descriptorCount,
        jint stateMinX, jint stateMinY, jint stateMinZ,
        jint stateSizeX, jint stateSizeY, jint stateSizeZ,
        jint regionMinX, jint regionMinY, jint regionMinZ,
        jint regionSizeX, jint regionSizeY, jint regionSizeZ,
        jint startX, jint startY, jint startZ,
        jintArray jTargetX, jintArray jTargetY, jintArray jTargetZ, jint targetCount,
        jfloat maxRange, jint maxVisitedNodes, jint reachRange,
        jint entityWidth, jint entityHeight, jfloat maxUpStep,
        jint maxFallDistance, jfloatArray jPathfindingMalus,
        jfloat mobJumpHeight, jfloat bbWidth,
        jboolean canPassDoors, jboolean canOpenDoors,
        jint mobBlockX, jint mobBlockY, jint mobBlockZ,
        jboolean canWalkOverFences, jboolean mobsIgnoreRails,
        jboolean canFloat, jboolean isAmphibious, jint levelMinY,
        jlong worldKey, jboolean legacyOrder,
        jintArray jOutPath) try {
    if (!jStateCells || !jDescriptorPathTypes || !jDescriptorFloorHeights
            || !jTargetX || !jTargetY || !jTargetZ || !jPathfindingMalus || !jOutPath) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: null state snapshot array");
        return 0L;
    }
    if (descriptorCount <= 0 || stateSizeX <= 0 || stateSizeY <= 0 || stateSizeZ <= 0
            || regionSizeX <= 0 || regionSizeY <= 0 || regionSizeZ <= 0
            || entityWidth <= 0 || entityHeight <= 0 || maxVisitedNodes <= 0 || maxRange <= 0.0F) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: invalid state snapshot dimensions/config");
        return 0L;
    }
    if (!endpoint_fits(regionMinX, regionSizeX)
            || !endpoint_fits(regionMinY, regionSizeY)
            || !endpoint_fits(regionMinZ, regionSizeZ)
            || !endpoint_fits(stateMinX, stateSizeX)
            || !endpoint_fits(stateMinY, stateSizeY)
            || !endpoint_fits(stateMinZ, stateSizeZ)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: region endpoint overflow");
        return 0L;
    }
    std::int64_t stateVolume = 0;
    if (!checked_positive_product(stateSizeX, stateSizeY, stateSizeZ, stateVolume)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: state snapshot volume overflow");
        return 0L;
    }
    if (stateVolume <= 0 || stateVolume > env->GetArrayLength(jStateCells)
            || descriptorCount > env->GetArrayLength(jDescriptorPathTypes)
            || descriptorCount > env->GetArrayLength(jDescriptorFloorHeights)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: state snapshot array too short");
        return 0L;
    }
    if (targetCount <= 0 || env->GetArrayLength(jTargetX) < targetCount
            || env->GetArrayLength(jTargetY) < targetCount
            || env->GetArrayLength(jTargetZ) < targetCount
            || env->GetArrayLength(jPathfindingMalus) <= 0
            || !output_array_covers(env, jOutPath, maxVisitedNodes)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: target, malus, or output array too short");
        return 0L;
    }

    if (!service::refresh(worldKey)) return 0L;
    jint* stateCells = nullptr;
    jbyte* descriptorPathTypes = nullptr;
    jfloat* descriptorFloorHeights = nullptr;
    jint* targetX = nullptr;
    jint* targetY = nullptr;
    jint* targetZ = nullptr;
    jfloat* malus = nullptr;
    jint* out = nullptr;
    auto release_inputs = [&]() noexcept {
        if (malus) env->ReleaseFloatArrayElements(jPathfindingMalus, malus, JNI_ABORT);
        if (targetZ) env->ReleaseIntArrayElements(jTargetZ, targetZ, JNI_ABORT);
        if (targetY) env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
        if (targetX) env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
        if (descriptorFloorHeights) env->ReleaseFloatArrayElements(jDescriptorFloorHeights, descriptorFloorHeights, JNI_ABORT);
        if (descriptorPathTypes) env->ReleaseByteArrayElements(jDescriptorPathTypes, descriptorPathTypes, JNI_ABORT);
        if (stateCells) env->ReleaseIntArrayElements(jStateCells, stateCells, JNI_ABORT);
    };
    auto pin_failed = [&]() noexcept -> jlong {
        release_inputs();
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin state snapshot");
        return 0L;
    };
    stateCells = env->GetIntArrayElements(jStateCells, nullptr);
    if (!stateCells) return pin_failed();
    descriptorPathTypes = env->GetByteArrayElements(jDescriptorPathTypes, nullptr);
    if (!descriptorPathTypes) return pin_failed();
    descriptorFloorHeights = env->GetFloatArrayElements(jDescriptorFloorHeights, nullptr);
    if (!descriptorFloorHeights) return pin_failed();
    targetX = env->GetIntArrayElements(jTargetX, nullptr);
    if (!targetX) return pin_failed();
    targetY = env->GetIntArrayElements(jTargetY, nullptr);
    if (!targetY) return pin_failed();
    targetZ = env->GetIntArrayElements(jTargetZ, nullptr);
    if (!targetZ) return pin_failed();
    malus = env->GetFloatArrayElements(jPathfindingMalus, nullptr);
    if (!malus) return pin_failed();
    out = env->GetIntArrayElements(jOutPath, nullptr);
    if (!out) return pin_failed();

    jint outputMode = JNI_ABORT;
    auto release_arrays = [&]() noexcept {
        env->ReleaseIntArrayElements(jOutPath, out, outputMode);
        release_inputs();
    };
    ScopedArrayRelease release{release_arrays};

    pf::PathfinderInputs inputs{};
    inputs.region_min_x = regionMinX;
    inputs.region_min_y = regionMinY;
    inputs.region_min_z = regionMinZ;
    inputs.region_size_x = regionSizeX;
    inputs.region_size_y = regionSizeY;
    inputs.region_size_z = regionSizeZ;
    inputs.start_x = startX;
    inputs.start_y = startY;
    inputs.start_z = startZ;
    inputs.target_x = reinterpret_cast<const int*>(targetX);
    inputs.target_y = reinterpret_cast<const int*>(targetY);
    inputs.target_z = reinterpret_cast<const int*>(targetZ);
    inputs.target_count = targetCount;
    inputs.config = pf::PathfinderConfig{maxRange, maxVisitedNodes, reachRange, 1.5F};
    inputs.entity_width = entityWidth;
    inputs.entity_height = entityHeight;
    inputs.max_up_step = maxUpStep;
    inputs.max_fall_distance = maxFallDistance;
    inputs.pathfinding_malus = reinterpret_cast<const float*>(malus);
    inputs.pathfinding_malus_count = env->GetArrayLength(jPathfindingMalus);
    inputs.mob_jump_height = mobJumpHeight;
    inputs.bb_width = bbWidth;
    inputs.can_pass_doors = canPassDoors != JNI_FALSE;
    inputs.can_open_doors = canOpenDoors != JNI_FALSE;
    inputs.mob_block_x = mobBlockX;
    inputs.mob_block_y = mobBlockY;
    inputs.mob_block_z = mobBlockZ;
    inputs.can_walk_over_fences = canWalkOverFences != JNI_FALSE;
    inputs.mobs_ignore_rails = mobsIgnoreRails != JNI_FALSE;
    inputs.can_float = canFloat != JNI_FALSE;
    inputs.is_amphibious = isAmphibious != JNI_FALSE;
    inputs.level_min_y = levelMinY;

    pf::PathfinderStateSnapshot snapshot{};
    snapshot.cells = reinterpret_cast<const int*>(stateCells);
    snapshot.raw_path_types = reinterpret_cast<const std::int8_t*>(descriptorPathTypes);
    snapshot.floor_heights = reinterpret_cast<const float*>(descriptorFloorHeights);
    snapshot.descriptor_count = descriptorCount;
    snapshot.min_x = stateMinX;
    snapshot.min_y = stateMinY;
    snapshot.min_z = stateMinZ;
    snapshot.size_x = stateSizeX;
    snapshot.size_y = stateSizeY;
    snapshot.size_z = stateSizeZ;

    const auto header = service::search_snapshot(worldKey, inputs, snapshot,
            legacyOrder == JNI_TRUE, reinterpret_cast<int*>(out));
    outputMode = 0;
    return header;
} catch (...) {
    translate_pathfinder_exception(env);
    return 0L;
}

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeFindPathFromStateMirror(
        JNIEnv* env, jclass /*cls*/, jlong worldKey,
        jint regionMinX, jint regionMinY, jint regionMinZ,
        jint regionSizeX, jint regionSizeY, jint regionSizeZ,
        jint startX, jint startY, jint startZ,
        jintArray jTargetX, jintArray jTargetY, jintArray jTargetZ, jint targetCount,
        jfloat maxRange, jint maxVisitedNodes, jint reachRange,
        jint entityWidth, jint entityHeight, jfloat maxUpStep,
        jint maxFallDistance, jfloatArray jPathfindingMalus,
        jfloat mobJumpHeight, jfloat bbWidth,
        jboolean canPassDoors, jboolean canOpenDoors,
        jint mobBlockX, jint mobBlockY, jint mobBlockZ,
        jboolean canWalkOverFences, jboolean mobsIgnoreRails,
        jboolean canFloat, jboolean isAmphibious, jint levelMinY,
        jintArray jOutPath) try {
    if (!jTargetX || !jTargetY || !jTargetZ || !jPathfindingMalus || !jOutPath) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: null state mirror array");
        return 0L;
    }
    if (regionSizeX <= 0 || regionSizeY <= 0 || regionSizeZ <= 0
            || entityWidth <= 0 || entityHeight <= 0 || maxVisitedNodes <= 0 || maxRange <= 0.0F
            || targetCount <= 0 || env->GetArrayLength(jTargetX) < targetCount
            || env->GetArrayLength(jTargetY) < targetCount || env->GetArrayLength(jTargetZ) < targetCount
            || env->GetArrayLength(jPathfindingMalus) <= 0
            || !output_array_covers(env, jOutPath, maxVisitedNodes)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: invalid state mirror dimensions/config");
        return 0L;
    }
    if (!endpoint_fits(regionMinX, regionSizeX)
            || !endpoint_fits(regionMinY, regionSizeY)
            || !endpoint_fits(regionMinZ, regionSizeZ)
            || !expanded_endpoint_fits(regionMinX, regionSizeX, entityWidth)
            || !expanded_endpoint_fits(regionMinY, regionSizeY, entityHeight)
            || !expanded_endpoint_fits(regionMinZ, regionSizeZ, entityWidth)) {
        lattice::jni::throw_illegal_arg(env, "lattice pathfinder: region endpoint overflow");
        return 0L;
    }

    if (!service::refresh(worldKey)) return 0L;
    const jsize malusCount = env->GetArrayLength(jPathfindingMalus);
    jint* targetX = nullptr;
    jint* targetY = nullptr;
    jint* targetZ = nullptr;
    jfloat* malus = nullptr;
    auto release_inputs = [&]() noexcept {
        if (malus) env->ReleaseFloatArrayElements(jPathfindingMalus, malus, JNI_ABORT);
        if (targetZ) env->ReleaseIntArrayElements(jTargetZ, targetZ, JNI_ABORT);
        if (targetY) env->ReleaseIntArrayElements(jTargetY, targetY, JNI_ABORT);
        if (targetX) env->ReleaseIntArrayElements(jTargetX, targetX, JNI_ABORT);
    };
    auto pin_failed = [&]() noexcept -> jlong {
        release_inputs();
        throw_pathfinder_pin_oom(env, "lattice pathfinder: pin state mirror");
        return 0L;
    };
    targetX = env->GetIntArrayElements(jTargetX, nullptr);
    if (!targetX) return pin_failed();
    targetY = env->GetIntArrayElements(jTargetY, nullptr);
    if (!targetY) return pin_failed();
    targetZ = env->GetIntArrayElements(jTargetZ, nullptr);
    if (!targetZ) return pin_failed();
    malus = env->GetFloatArrayElements(jPathfindingMalus, nullptr);
    if (!malus) return pin_failed();
    // This is a short, JVM-free region: use Critical access only for the large,
    // reusable output buffer, where an ordinary JNI access may copy every slot.
    // Nothing between acquisition and release may call back into JNI.
    jint* out = static_cast<jint*>(env->GetPrimitiveArrayCritical(jOutPath, nullptr));
    if (!out) return pin_failed();

    jint outputMode = JNI_ABORT;
    auto release_arrays = [&]() noexcept {
        // Leave the critical region before any other JNI operation or exception translation.
        env->ReleasePrimitiveArrayCritical(jOutPath, out, outputMode);
        release_inputs();
    };
    ScopedArrayRelease release{release_arrays};

    pf::PathfinderInputs inputs{};
    inputs.region_min_x = regionMinX;
    inputs.region_min_y = regionMinY;
    inputs.region_min_z = regionMinZ;
    inputs.region_size_x = regionSizeX;
    inputs.region_size_y = regionSizeY;
    inputs.region_size_z = regionSizeZ;
    inputs.start_x = startX;
    inputs.start_y = startY;
    inputs.start_z = startZ;
    inputs.target_x = reinterpret_cast<const int*>(targetX);
    inputs.target_y = reinterpret_cast<const int*>(targetY);
    inputs.target_z = reinterpret_cast<const int*>(targetZ);
    inputs.target_count = targetCount;
    inputs.config = pf::PathfinderConfig{maxRange, maxVisitedNodes, reachRange, 1.5F};
    inputs.entity_width = entityWidth;
    inputs.entity_height = entityHeight;
    inputs.max_up_step = maxUpStep;
    inputs.max_fall_distance = maxFallDistance;
    inputs.pathfinding_malus = reinterpret_cast<const float*>(malus);
    inputs.pathfinding_malus_count = malusCount;
    inputs.mob_jump_height = mobJumpHeight;
    inputs.bb_width = bbWidth;
    inputs.can_pass_doors = canPassDoors != JNI_FALSE;
    inputs.can_open_doors = canOpenDoors != JNI_FALSE;
    inputs.mob_block_x = mobBlockX;
    inputs.mob_block_y = mobBlockY;
    inputs.mob_block_z = mobBlockZ;
    inputs.can_walk_over_fences = canWalkOverFences != JNI_FALSE;
    inputs.mobs_ignore_rails = mobsIgnoreRails != JNI_FALSE;
    inputs.can_float = canFloat != JNI_FALSE;
    inputs.is_amphibious = isAmphibious != JNI_FALSE;
    inputs.level_min_y = levelMinY;

    const auto header = service::search_mirror(worldKey, inputs, reinterpret_cast<int*>(out));
    outputMode = 0;
    return header;
} catch (...) {
    translate_pathfinder_exception(env);
    return 0L;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeInvalidateStateMirror(
        JNIEnv* env, jclass /*cls*/, jlong worldKey, jint x, jint y, jint z) try {
    service::invalidate(worldKey, x, y, z);
} catch (...) {
    translate_pathfinder_exception(env);
}

JNIEXPORT jboolean JNICALL
Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeStateMirrorCovers(
        JNIEnv* env, jclass /*cls*/, jlong worldKey,
        jint minX, jint minY, jint minZ,
        jint sizeX, jint sizeY, jint sizeZ) try {
    return service::covers(worldKey, minX, minY, minZ, sizeX, sizeY, sizeZ)
        ? JNI_TRUE : JNI_FALSE;
} catch (...) {
    translate_pathfinder_exception(env);
    return JNI_FALSE;
}

} // extern "C"
