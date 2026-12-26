// JNI bindings for NativeDensityFunction.
//
// Java class: com.latticemc.lattice.nativelib.NativeDensityFunction
//
// Handle-based API. Java creates an empty tree, then calls addXxx()
// per node, supplying NodeRefs returned by previous calls as operands.
// setRoot() picks the top-level node. evaluate() walks the tree.
//
// Noise samplers (Noise / ShiftedNoise nodes) reference a pre-built
// DoublePerlinNoiseSampler by its NativeDoublePerlinNoise handle — see
// addNoise / addShiftedNoise below.

#include <jni.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <memory>
#include <new>
#include <mutex>
#include <unordered_map>
#include <vector>

#include "jni_helper.hpp"
#include "noise_handle.hpp"
#include "world/gen/densityfunction/beardifier.hpp"
#include "world/gen/densityfunction/density_function.hpp"
#include "world/gen/densityfunction/df_compile.hpp"
#include "world/gen/noise/double_perlin_noise.hpp"
#include "world/gen/noise/interpolated_noise.hpp"

namespace df  = lattice::world::gen::densityfunction;
namespace dfc = lattice::world::gen::densityfunction::dfc;
namespace pns = lattice::world::gen::noise;
namespace bf  = lattice::world::gen::densityfunction::beardifier;

namespace {

inline df::NodeArena* arena_from(jlong h) noexcept {
    return reinterpret_cast<df::NodeArena*>(h);
}

inline const pns::DoublePerlinNoiseSampler* dpn_from(jlong h) noexcept {
    return lattice::jni::noise::sampler_from_handle(
        static_cast<long long>(h));
}

inline jint push_node(df::NodeArena* a, const df::Node& n) noexcept {
    return static_cast<jint>(a->push(n));
}

struct PinnedDoubleArray {
    JNIEnv* env = nullptr;
    jdoubleArray array = nullptr;
    jdouble* data = nullptr;
    std::size_t length = 0;
    bool delete_local_ref = true;

    PinnedDoubleArray() = default;

    PinnedDoubleArray(JNIEnv* env_in, jdoubleArray array_in, bool delete_local_ref_in = true)
        : env(env_in), array(array_in), delete_local_ref(delete_local_ref_in) {
        if (!env || !array) return;
        length = static_cast<std::size_t>(env->GetArrayLength(array));
        data = env->GetDoubleArrayElements(array, nullptr);
    }

    ~PinnedDoubleArray() {
        if (env && array && data) env->ReleaseDoubleArrayElements(array, data, JNI_ABORT);
        if (delete_local_ref && env && array) env->DeleteLocalRef(array);
    }

    PinnedDoubleArray(const PinnedDoubleArray&) = delete;
    PinnedDoubleArray& operator=(const PinnedDoubleArray&) = delete;

    PinnedDoubleArray(PinnedDoubleArray&& other) noexcept
        : env(other.env), array(other.array), data(other.data), length(other.length),
          delete_local_ref(other.delete_local_ref) {
        other.env = nullptr;
        other.array = nullptr;
        other.data = nullptr;
        other.length = 0;
        other.delete_local_ref = true;
    }

    PinnedDoubleArray& operator=(PinnedDoubleArray&&) = delete;
};

struct BoundCacheArrays {
    std::vector<jdoubleArray> arrays;
};

struct BoundInterpolatorColumns {
    std::vector<jint> slots;
    std::vector<jdoubleArray> starts;
    std::vector<jdoubleArray> ends;
};

struct BoundSliceOutputSlot {
    std::vector<jdoubleArray> arrays;
    std::vector<std::size_t> lengths;
};

struct BoundSliceOutputs {
    std::mutex mutex;
    std::array<BoundSliceOutputSlot, 2> slots;
};

std::mutex g_bindings_mutex;
std::unordered_map<df::CacheState*, BoundCacheArrays> g_cache_array_bindings;
std::unordered_map<df::CacheState*, BoundInterpolatorColumns> g_interpolator_bindings;
std::unordered_map<df::CacheState*, std::unique_ptr<BoundSliceOutputs>> g_slice_output_bindings;

void delete_global_refs(JNIEnv* env, BoundCacheArrays& binding) {
    for (jdoubleArray array : binding.arrays) {
        if (array) env->DeleteGlobalRef(array);
    }
    binding.arrays.clear();
}

void delete_global_refs(JNIEnv* env, BoundInterpolatorColumns& binding) {
    for (jdoubleArray array : binding.starts) {
        if (array) env->DeleteGlobalRef(array);
    }
    for (jdoubleArray array : binding.ends) {
        if (array) env->DeleteGlobalRef(array);
    }
    binding.slots.clear();
    binding.starts.clear();
    binding.ends.clear();
}

void delete_global_refs(JNIEnv* env, BoundSliceOutputSlot& binding) {
    for (jdoubleArray array : binding.arrays) {
        if (array) env->DeleteGlobalRef(array);
    }
    binding.arrays.clear();
    binding.lengths.clear();
}

void delete_global_refs(JNIEnv* env, BoundSliceOutputs& binding) {
    for (auto& slot : binding.slots) delete_global_refs(env, slot);
}

void clear_bindings(JNIEnv* env, df::CacheState* cache) {
    if (!cache) return;
    // Prevent future hot calls from discovering an entry that is being
    // retired. The global map -> entry lock order below protects cleanup.
    cache->jni_bound_slice_outputs = nullptr;
    if (!env) return;
    std::unique_ptr<BoundSliceOutputs> removed_slice_outputs;
    {
        std::lock_guard<std::mutex> lock(g_bindings_mutex);
        if (auto it = g_cache_array_bindings.find(cache); it != g_cache_array_bindings.end()) {
            delete_global_refs(env, it->second);
            g_cache_array_bindings.erase(it);
        }
        if (auto it = g_interpolator_bindings.find(cache); it != g_interpolator_bindings.end()) {
            delete_global_refs(env, it->second);
            g_interpolator_bindings.erase(it);
        }
        if (auto it = g_slice_output_bindings.find(cache); it != g_slice_output_bindings.end()) {
            // Lock order is always global map -> per-cache entry. Keep the
            // entry alive until its lock is released, then destroy it.
            std::lock_guard<std::mutex> entry_lock(it->second->mutex);
            delete_global_refs(env, *it->second);
            removed_slice_outputs = std::move(it->second);
            g_slice_output_bindings.erase(it);
        }
    }
}

std::vector<PinnedDoubleArray> bind_cache_all_in_cell_arrays(JNIEnv* env, df::CacheState& cache, jobjectArray arrays) {
    std::vector<PinnedDoubleArray> pinned;
    if (!arrays) return pinned;
    const jsize count = env->GetArrayLength(arrays);
    const std::size_t slots = std::min<std::size_t>(static_cast<std::size_t>(count), cache.cell_array_count());
    pinned.reserve(slots);
    for (std::size_t i = 0; i < slots; ++i) {
        auto* array = static_cast<jdoubleArray>(env->GetObjectArrayElement(arrays, static_cast<jsize>(i)));
        if (env->ExceptionCheck()) { cache.unbind_cell_arrays(); return pinned; }
        if (!array) continue;
        pinned.emplace_back(env, array);
        if (env->ExceptionCheck()) { cache.unbind_cell_arrays(); return pinned; }
        auto& guard = pinned.back();
        if (!guard.data) continue;
        cache.bind_cell_array(i, reinterpret_cast<const double*>(guard.data), guard.length, 0);
    }
    return pinned;
}

std::vector<PinnedDoubleArray> bind_bound_cache_all_in_cell_arrays(JNIEnv* env, df::CacheState& cache) {
    std::vector<jdoubleArray> refs;
    {
        std::lock_guard<std::mutex> lock(g_bindings_mutex);
        if (auto it = g_cache_array_bindings.find(&cache); it != g_cache_array_bindings.end()) {
            refs = it->second.arrays;
        }
    }

    std::vector<PinnedDoubleArray> pinned;
    const std::size_t slots = std::min<std::size_t>(refs.size(), cache.cell_array_count());
    pinned.reserve(slots);
    for (std::size_t i = 0; i < slots; ++i) {
        if (!refs[i]) continue;
        pinned.emplace_back(env, refs[i], false);
        if (env->ExceptionCheck()) { cache.unbind_cell_arrays(); return pinned; }
        auto& guard = pinned.back();
        if (!guard.data) continue;
        cache.bind_cell_array(i, reinterpret_cast<const double*>(guard.data), guard.length, 0);
    }
    return pinned;
}

void unbind_cache_all_in_cell_arrays(df::CacheState& cache) {
    cache.unbind_cell_arrays();
}

} // namespace

extern "C" {

// ---- Plain C ABI for Java FFM ---------------------------------------------

JNIEXPORT long long lattice_density_create() {
    auto* a = new (std::nothrow) df::NodeArena{};
    return reinterpret_cast<long long>(a);
}

JNIEXPORT void lattice_density_destroy(long long handle) {
    delete arena_from(static_cast<jlong>(handle));
}

JNIEXPORT void lattice_density_set_root(long long handle, int nodeRef) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return;
    a->root = static_cast<df::NodeRef>(nodeRef);
    (void)dfc::install(*a, a->root);
}

JNIEXPORT long long lattice_density_create_cache(long long arenaHandle) {
    auto* a = arena_from(static_cast<jlong>(arenaHandle));
    if (!a) return 0;
    auto* c = new (std::nothrow) df::CacheState{};
    if (!c) return 0;
    c->resize_for(*a);
    c->batch_roots = a->batch_roots;
    return reinterpret_cast<long long>(c);
}

JNIEXPORT void lattice_density_destroy_cache(long long cacheHandle) {
    delete reinterpret_cast<df::CacheState*>(static_cast<jlong>(cacheHandle));
}

JNIEXPORT void lattice_density_clear_cache(long long cacheHandle) {
    auto* c = reinterpret_cast<df::CacheState*>(static_cast<jlong>(cacheHandle));
    if (c) c->clear();
}

JNIEXPORT int lattice_density_add_constant(long long handle, double value) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kConstant;
    n.d0 = value;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_unary(long long handle, int kind, int input) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    switch (kind) {
        case 1: n.kind = df::NodeKind::kAbs; break;
        case 2: n.kind = df::NodeKind::kSquare; break;
        case 3: n.kind = df::NodeKind::kCube; break;
        case 4: n.kind = df::NodeKind::kHalfNegative; break;
        case 5: n.kind = df::NodeKind::kQuarterNegative; break;
        case 6: n.kind = df::NodeKind::kInvert; break;
        case 7: n.kind = df::NodeKind::kSqueeze; break;
        default: return -1;
    }
    n.a = static_cast<df::NodeRef>(input);
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_binary(long long handle, int kind, int left, int right) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    switch (kind) {
        case 1: n.kind = df::NodeKind::kAdd; break;
        case 2: n.kind = df::NodeKind::kMul; break;
        case 3: n.kind = df::NodeKind::kMin; break;
        case 4: n.kind = df::NodeKind::kMax; break;
        default: return -1;
    }
    n.a = static_cast<df::NodeRef>(left);
    n.b = static_cast<df::NodeRef>(right);
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_y_clamped_gradient(long long handle, int fromY, int toY, double fromValue, double toValue) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kYClampedGradient;
    n.i0 = fromY;
    n.i1 = toY;
    n.d0 = fromValue;
    n.d1 = toValue;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_clamp(long long handle, int input, double minValue, double maxValue) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kClamp;
    n.a = static_cast<df::NodeRef>(input);
    n.d0 = minValue;
    n.d1 = maxValue;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_blend_alpha(long long handle) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBlendAlpha;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_blend_offset(long long handle) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBlendOffset;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_blend_density(long long handle, int input) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBlendDensity;
    n.a = static_cast<df::NodeRef>(input);
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_noise(long long handle, long long noiseHandle, double scaleXZ, double scaleY) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kNoise;
    n.noise_ptr = dpn_from(static_cast<jlong>(noiseHandle));
    n.d0 = scaleXZ;
    n.d1 = scaleY;
    return n.noise_ptr ? static_cast<int>(push_node(a, n)) : -1;
}

JNIEXPORT int lattice_density_add_shifted_noise(long long handle, int shiftX, int shiftY, int shiftZ, long long noiseHandle, double xzScale, double yScale) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kShiftedNoise;
    n.a = static_cast<df::NodeRef>(shiftX);
    n.b = static_cast<df::NodeRef>(shiftY);
    n.c = static_cast<df::NodeRef>(shiftZ);
    n.noise_ptr = dpn_from(static_cast<jlong>(noiseHandle));
    n.d0 = xzScale;
    n.d1 = yScale;
    return n.noise_ptr ? static_cast<int>(push_node(a, n)) : -1;
}

JNIEXPORT int lattice_density_add_shift(long long handle, int kind, long long noiseHandle) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    switch (kind) {
        case 1: n.kind = df::NodeKind::kShiftA; break;
        case 2: n.kind = df::NodeKind::kShiftB; break;
        case 3: n.kind = df::NodeKind::kShift; break;
        default: return -1;
    }
    n.noise_ptr = dpn_from(static_cast<jlong>(noiseHandle));
    return n.noise_ptr ? static_cast<int>(push_node(a, n)) : -1;
}

JNIEXPORT int lattice_density_add_range_choice(long long handle, int input, double minInclusive, double maxExclusive, int whenIn, int whenOut) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kRangeChoice;
    n.a = static_cast<df::NodeRef>(input);
    n.b = static_cast<df::NodeRef>(whenIn);
    n.c = static_cast<df::NodeRef>(whenOut);
    n.d0 = minInclusive;
    n.d1 = maxExclusive;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_map_range(long long handle, int input, double fromLow, double fromHigh, double toLow, double toHigh) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kMapRange;
    n.a = static_cast<df::NodeRef>(input);
    n.d0 = fromLow;
    n.d1 = fromHigh;
    n.d2 = toLow;
    n.d3 = toHigh;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_cache(long long handle, int kind, int input) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    switch (kind) {
        case 1: n.kind = df::NodeKind::kCache2D; break;
        case 2: n.kind = df::NodeKind::kCacheOnce; break;
        case 3: n.kind = df::NodeKind::kCacheAllInCell; break;
        case 4: n.kind = df::NodeKind::kFlatCache; break;
        case 5: n.kind = df::NodeKind::kInterpolated; break;
        default: return -1;
    }
    n.a = static_cast<df::NodeRef>(input);
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_cache_all_in_cell_value(long long handle) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kCacheAllInCell;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_cache_slot(long long handle, int nodeRef) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a || nodeRef < 0 || static_cast<std::size_t>(nodeRef) >= a->nodes.size()) return -1;
    return a->nodes[static_cast<std::size_t>(nodeRef)].cache_slot_id;
}

JNIEXPORT int lattice_density_add_weird_scaled_sampler(long long handle, int input, long long noiseHandle, int type) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kWeirdScaledSampler;
    n.a = static_cast<df::NodeRef>(input);
    n.noise_ptr = dpn_from(static_cast<jlong>(noiseHandle));
    n.d0 = static_cast<double>(type);
    return n.noise_ptr ? static_cast<int>(push_node(a, n)) : -1;
}

JNIEXPORT int lattice_density_add_interpolated_noise(long long handle, long long samplerHandle) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kInterpolatedNoise;
    n.interp_noise_ptr = reinterpret_cast<const pns::InterpolatedNoiseSampler*>(samplerHandle);
    return n.interp_noise_ptr ? static_cast<int>(push_node(a, n)) : -1;
}

JNIEXPORT int lattice_density_add_spline(long long handle, int splineRef) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kSpline;
    n.i0 = splineRef;
    return static_cast<int>(push_node(a, n));
}

JNIEXPORT int lattice_density_add_beardifier(long long handle, long long beardifierHandle) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBeardifier;
    n.beardifier_ptr = reinterpret_cast<const bf::BeardifierData*>(beardifierHandle);
    return n.beardifier_ptr ? static_cast<int>(push_node(a, n)) : -1;
}

JNIEXPORT void lattice_density_evaluate_y_column(long long handle, long long cacheHandle,
                                                 double x, double y0, double z, double dy,
                                                 int cellX, int cellZ, int ny,
                                                 double* out) {
    auto* a = arena_from(static_cast<jlong>(handle));
    if (!a || !out || ny <= 0) return;
    auto* cache = reinterpret_cast<df::CacheState*>(static_cast<jlong>(cacheHandle));
    if (cache) cache->clear();
    df::evaluate_y_column(*a, a->root, x, y0, z, dy, cellX, cellZ, ny, cache, out);
}

JNIEXPORT void lattice_density_evaluate_y_columns(const long long* handles,
                                                  const long long* cacheHandles,
                                                  int count,
                                                  double x, double y0, double z, double dy,
                                                  int cellX, int cellZ, int ny,
                                                  double* outPacked) {
    if (!handles || !cacheHandles || !outPacked || count <= 0 || ny <= 0) return;
    for (int i = 0; i < count; ++i) {
        auto* a = arena_from(static_cast<jlong>(handles[i]));
        if (!a) continue;
        auto* cache = reinterpret_cast<df::CacheState*>(static_cast<jlong>(cacheHandles[i]));
        if (cache) cache->clear();
        df::evaluate_y_column(*a, a->root, x, y0, z, dy, cellX, cellZ, ny, cache,
                              outPacked + static_cast<std::size_t>(i) * static_cast<std::size_t>(ny));
    }
}

JNIEXPORT void lattice_density_evaluate_interpolated_columns(
        const long long* handles,
        const long long* cacheHandles,
        int count,
        double x0, double z0, double yMin,
        int cellX, int firstCellZ,
        int cellWidth, int cellHeight,
        int cellCountXZ, int cellCountY,
        double* outPacked,
        const double* cacheValuesPacked,
        const long long* cacheOffsets,
        const long long* cacheLengths,
        int maxCacheSlots) {
    if (!handles || !cacheHandles || !outPacked || count <= 0) return;
    if (cellWidth <= 0 || cellHeight <= 0 || cellCountXZ <= 0 || cellCountY <= 0) return;

    const long long cell_value_count = static_cast<long long>(cellWidth)
                                     * static_cast<long long>(cellHeight)
                                     * static_cast<long long>(cellWidth);
    const long long required = static_cast<long long>(cellCountXZ)
                             * static_cast<long long>(cellCountY)
                             * cell_value_count;

    for (int i = 0; i < count; ++i) {
        auto* a = arena_from(static_cast<jlong>(handles[i]));
        auto* cache = reinterpret_cast<df::CacheState*>(static_cast<jlong>(cacheHandles[i]));
        if (!a || !cache) continue;

        if (cacheValuesPacked && cacheOffsets && cacheLengths && maxCacheSlots > 0) {
            const int slots = std::min<int>(maxCacheSlots, static_cast<int>(cache->cell_array_count()));
            for (int slot = 0; slot < slots; ++slot) {
                const int index = i * maxCacheSlots + slot;
                const long long length = cacheLengths[index];
                if (length <= 0) continue;
                cache->bind_cell_array(static_cast<std::size_t>(slot), cacheValuesPacked + cacheOffsets[index], static_cast<std::size_t>(length), 0);
            }
        }

        df::Context ctx{};
        ctx.cache = cache;
        ctx.cellX = cellX;
        ctx.cellWidth = cellWidth;
        ctx.cellHeight = cellHeight;

        double* dst = outPacked + static_cast<std::size_t>(i) * static_cast<std::size_t>(required);
        for (int lz = 0; lz < cellCountXZ; ++lz) {
            ctx.cellZ = firstCellZ + lz;
            const double cell_z0 = z0 + static_cast<double>(lz * cellWidth);
            for (int ly = 0; ly < cellCountY; ++ly) {
                df::start_interpolation(*cache);
                df::on_sampled_cell_corners(*cache, ly, lz);
                const double y_top = yMin + static_cast<double>(ly * cellHeight + cellHeight - 1);
                const std::size_t base = (static_cast<std::size_t>(lz) * static_cast<std::size_t>(cellCountY)
                                       + static_cast<std::size_t>(ly))
                                      * static_cast<std::size_t>(cell_value_count);
                std::size_t index = base;
                for (int iy = 0; iy < cellHeight; ++iy) {
                    const int in_cell_y = cellHeight - 1 - iy;
                    ctx.inCellY = in_cell_y;
                    ctx.y = y_top - static_cast<double>(iy);
                    df::interpolate_y(*cache, static_cast<double>(in_cell_y) / static_cast<double>(cellHeight));
                    for (int ix = 0; ix < cellWidth; ++ix) {
                        ctx.inCellX = ix;
                        ctx.x = x0 + static_cast<double>(ix);
                        df::interpolate_x(*cache, static_cast<double>(ix) / static_cast<double>(cellWidth));
                        for (int iz = 0; iz < cellWidth; ++iz) {
                            ctx.inCellZ = iz;
                            ctx.z = cell_z0 + static_cast<double>(iz);
                            df::interpolate_z(*cache, static_cast<double>(iz) / static_cast<double>(cellWidth));
                            dst[index++] = df::evaluate(*a, a->root, ctx);
                        }
                    }
                }
                df::stop_interpolation(*cache);
            }
        }
        unbind_cache_all_in_cell_arrays(*cache);
    }
}

// ---- Tree lifecycle -------------------------------------------------------

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeCreate(
        JNIEnv* env, jclass /*cls*/) {
    auto* a = new (std::nothrow) df::NodeArena{};
    if (!a) {
        lattice::jni::throw_oom(env, "lattice density: arena alloc");
        return 0;
    }
    return reinterpret_cast<jlong>(a);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeDestroy(
        JNIEnv* /*env*/, jclass /*cls*/, jlong handle) {
    delete arena_from(handle);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetRoot(
        JNIEnv* /*env*/, jclass /*cls*/, jlong handle, jint nodeRef) {
    auto* a = arena_from(handle);
    if (!a) return;
    a->root = static_cast<df::NodeRef>(nodeRef);
    (void)dfc::install(*a, a->root);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeConfigureSharedLeafMemo(
        JNIEnv* env, jclass /*cls*/, jlong handle, jintArray roots, jint count) {
    auto* arena = arena_from(handle);
    if (!arena || !roots || count <= 0) return 0;
    if (env->GetArrayLength(roots) < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: shared leaf root array too small");
        return 0;
    }
    lattice::jni::CriticalIntArray root_data{env, roots};
    if (!root_data) return 0;

    const std::size_t node_count = arena->nodes.size();
    arena->compiled_batch_programs.clear();
    arena->batch_roots.clear();
    arena->batch_roots.reserve(static_cast<std::size_t>(count));
    for (jint i = 0; i < count; ++i) {
        const df::NodeRef root = static_cast<df::NodeRef>(root_data.data()[i]);
        if (root < 0 || static_cast<std::size_t>(root) >= node_count) {
            arena->batch_roots.clear();
            root_data.release_ro();
            lattice::jni::throw_illegal_arg(env, "lattice density: invalid shared root batch node");
            return 0;
        }
        arena->batch_roots.push_back(root);
    }
    if (count <= 1) {
        root_data.release_ro();
        (void)dfc::install_batch(*arena);
        return 0;
    }
    std::vector<std::uint8_t> reach_count(node_count, 0);
    std::vector<std::uint32_t> seen(node_count, 0);
    std::vector<df::NodeRef> stack;
    stack.reserve(node_count);
    std::uint32_t marker = 0;
    for (jint i = 0; i < count; ++i) {
        const df::NodeRef root = static_cast<df::NodeRef>(root_data.data()[i]);
        if (root < 0 || static_cast<std::size_t>(root) >= node_count) continue;
        if (++marker == 0) {
            std::fill(seen.begin(), seen.end(), 0);
            marker = 1;
        }
        stack.clear();
        stack.push_back(root);
        while (!stack.empty()) {
            const df::NodeRef ref = stack.back();
            stack.pop_back();
            if (ref < 0 || static_cast<std::size_t>(ref) >= node_count) continue;
            const std::size_t index = static_cast<std::size_t>(ref);
            if (seen[index] == marker) continue;
            seen[index] = marker;
            if (reach_count[index] != 0xffu) ++reach_count[index];
            const df::Node& node = arena->nodes[index];
            if (node.a >= 0) stack.push_back(node.a);
            if (node.b >= 0) stack.push_back(node.b);
            if (node.c >= 0) stack.push_back(node.c);
            if (node.d >= 0) stack.push_back(node.d);
            if (node.e >= 0) stack.push_back(node.e);
        }
    }

    jint marked = 0;
    for (std::size_t i = 0; i < node_count; ++i) {
        auto& node = arena->nodes[i];
        const bool expensive_leaf = node.kind == df::NodeKind::kNoise
            || node.kind == df::NodeKind::kShift
            || node.kind == df::NodeKind::kShiftA
            || node.kind == df::NodeKind::kShiftB
            || node.kind == df::NodeKind::kShiftedNoise
            || node.kind == df::NodeKind::kInterpolatedNoise;
        node.shared_batch_leaf = expensive_leaf && reach_count[i] > 1;
        if (node.shared_batch_leaf) ++marked;
    }
    root_data.release_ro();
    (void)dfc::install_batch(*arena);
    return marked;
}

// ---- Sampling -------------------------------------------------------------

JNIEXPORT jdouble JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluate(
        JNIEnv* /*env*/, jclass /*cls*/,
        jlong handle, jdouble x, jdouble y, jdouble z) {
    auto* a = arena_from(handle);
    if (!a) return 0.0;
    df::Context c{};
    c.x = x; c.y = y; c.z = z;
    return df::evaluate(*a, c);
}

JNIEXPORT jdouble JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateCached(
        JNIEnv* /*env*/, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jdouble x, jdouble y, jdouble z, jint cellX, jint cellZ) {
    auto* a = arena_from(handle);
    if (!a) return 0.0;
    df::Context c{};
    c.x = x; c.y = y; c.z = z;
    c.cellX = cellX; c.cellZ = cellZ;
    c.cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    return df::evaluate(*a, c);
}

// ---- Cache state lifecycle ------------------------------------------------

JNIEXPORT jlong JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeCreateCache(
        JNIEnv* env, jclass /*cls*/, jlong arenaHandle) {
    auto* a = arena_from(arenaHandle);
    if (!a) return 0;
    auto* c = new (std::nothrow) df::CacheState{};
    if (!c) {
        lattice::jni::throw_oom(env, "lattice density: cache alloc");
        return 0;
    }
    c->resize_for(*a);
    c->batch_roots = a->batch_roots;
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeDestroyCache(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    clear_bindings(env, cache);
    delete cache;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeBindCacheAllInCellArrays(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle, jobjectArray arrays) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) return;

    BoundCacheArrays next;
    if (arrays) {
        const jsize count = env->GetArrayLength(arrays);
        const std::size_t slots = std::min<std::size_t>(static_cast<std::size_t>(count), cache->cell_array_count());
        next.arrays.reserve(slots);
        for (std::size_t i = 0; i < slots; ++i) {
            auto* array = static_cast<jdoubleArray>(env->GetObjectArrayElement(arrays, static_cast<jsize>(i)));
            if (!array) {
                next.arrays.push_back(nullptr);
                continue;
            }
            auto* global = static_cast<jdoubleArray>(env->NewGlobalRef(array));
            env->DeleteLocalRef(array);
            if (!global) {
                delete_global_refs(env, next);
                lattice::jni::throw_oom(env, "lattice density: cache array global ref");
                return;
            }
            next.arrays.push_back(global);
        }
    }

    std::lock_guard<std::mutex> lock(g_bindings_mutex);
    auto& current = g_cache_array_bindings[cache];
    delete_global_refs(env, current);
    current = std::move(next);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeBindSliceOutputs(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle, jint bindingSlot,
        jint count, jobjectArray arrays) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache || !arrays || bindingSlot < 0 || bindingSlot >= 2 || count <= 0) {
        lattice::jni::throw_illegal_arg(env, "lattice density: invalid slice output binding");
        return;
    }
    if (env->GetArrayLength(arrays) < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: slice output binding arrays too small");
        return;
    }

    // Build the complete replacement before acquiring the binding lock. If a
    // local/global reference allocation fails, the usable old binding remains.
    BoundSliceOutputSlot next;
    next.arrays.reserve(static_cast<std::size_t>(count));
    next.lengths.reserve(static_cast<std::size_t>(count));
    for (jint i = 0; i < count; ++i) {
        auto* array = static_cast<jdoubleArray>(env->GetObjectArrayElement(arrays, i));
        if (!array) {
            delete_global_refs(env, next);
            lattice::jni::throw_illegal_arg(env, "lattice density: null slice output binding");
            return;
        }
        const jsize length = env->GetArrayLength(array);
        auto* global = static_cast<jdoubleArray>(env->NewGlobalRef(array));
        env->DeleteLocalRef(array);
        if (!global) {
            delete_global_refs(env, next);
            lattice::jni::throw_oom(env, "lattice density: slice output global ref");
            return;
        }
        next.arrays.push_back(global);
        next.lengths.push_back(static_cast<std::size_t>(length));
    }

    std::lock_guard<std::mutex> lock(g_bindings_mutex);
    auto& entry = g_slice_output_bindings[cache];
    if (!entry) entry = std::make_unique<BoundSliceOutputs>();
    cache->jni_bound_slice_outputs = entry.get();
    std::lock_guard<std::mutex> entry_lock(entry->mutex);
    auto& current = entry->slots[static_cast<std::size_t>(bindingSlot)];
    delete_global_refs(env, current);
    current = std::move(next);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeClearCache(
        JNIEnv* /*env*/, jclass /*cls*/, jlong cacheHandle) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (c) c->clear();
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetExecutionStatsEnabled(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle, jboolean enabled) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null execution stats cache");
        return;
    }
    if (!cache->set_execution_stats_enabled(enabled == JNI_TRUE)) {
        lattice::jni::throw_oom(env, "lattice density: execution stats alloc");
    }
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetLazyMixedRangeEnabled(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle, jboolean enabled) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null lazy mixed range cache");
        return;
    }
    cache->lazy_mixed_range = enabled == JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetSegmentedMixedRangeEnabled(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle, jboolean enabled) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null segmented mixed range cache");
        return;
    }
    cache->segmented_mixed_range = enabled == JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeResetExecutionStats(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null execution stats cache");
        return;
    }
    cache->reset_execution_stats();
}

JNIEXPORT jlongArray JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeGetExecutionStats(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null execution stats cache");
        return nullptr;
    }
    auto* output = env->NewLongArray(static_cast<jsize>(df::kExecutionStatsLongCount));
    if (!output) {
        lattice::jni::throw_oom(env, "lattice density: execution stats array alloc");
        return nullptr;
    }
    std::array<std::int64_t, df::kExecutionStatsLongCount> values{};
    df::snapshot_execution_stats(*cache, values.data(), values.size());
    std::array<jlong, df::kExecutionStatsLongCount> snapshot{};
    std::copy(values.begin(), values.end(), snapshot.begin());
    env->SetLongArrayRegion(output, 0, static_cast<jsize>(snapshot.size()), snapshot.data());
    if (env->ExceptionCheck()) return nullptr;
    return output;
}

// ---- Node builders --------------------------------------------------------

JNIEXPORT jlongArray JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeGetCompilerStats(
        JNIEnv* env, jclass /*cls*/, jlong handle, jint root) {
    const auto* arena = arena_from(handle);
    if (!arena) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null compiler stats arena");
        return nullptr;
    }
    const auto compiled = dfc::compile(*arena, root);
    const std::array<jlong, 6> values{
        static_cast<jlong>(compiled.error), compiled.error_node,
        compiled ? static_cast<jlong>(compiled.program.code.size()) : 0,
        compiled ? static_cast<jlong>(compiled.program.opaque_count()) : 0,
        compiled ? static_cast<jlong>(compiled.program.cse_hits) : 0,
        compiled ? static_cast<jlong>(compiled.program.dead_instructions) : 0,
    };
    auto* output = env->NewLongArray(static_cast<jsize>(values.size()));
    if (!output) return nullptr;
    env->SetLongArrayRegion(output, 0, static_cast<jsize>(values.size()), values.data());
    return env->ExceptionCheck() ? nullptr : output;
}

// Each `add*` returns the NodeRef (>= 0) of the newly-pushed node, or
// -1 on error (null handle). Operand validation is light — the
// evaluator's bounds check is the authoritative one.

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddConstant(
        JNIEnv* /*env*/, jclass /*cls*/, jlong handle, jdouble value) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kConstant;
    n.d0   = value;
    return push_node(a, n);
}

static jint add_unary(jlong handle, df::NodeKind kind, jint input) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = kind;
    n.a    = static_cast<df::NodeRef>(input);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddAbs(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kAbs, a); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddSquare(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kSquare, a); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddCube(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kCube, a); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddHalfNegative(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kHalfNegative, a); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddQuarterNegative(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kQuarterNegative, a); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddInvert(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kInvert, a); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddSqueeze(
        JNIEnv*, jclass, jlong h, jint a) { return add_unary(h, df::NodeKind::kSqueeze, a); }

static jint add_binary(jlong handle, df::NodeKind kind, jint left, jint right) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = kind;
    n.a    = static_cast<df::NodeRef>(left);
    n.b    = static_cast<df::NodeRef>(right);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddAdd(
        JNIEnv*, jclass, jlong h, jint l, jint r) { return add_binary(h, df::NodeKind::kAdd, l, r); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddMul(
        JNIEnv*, jclass, jlong h, jint l, jint r) { return add_binary(h, df::NodeKind::kMul, l, r); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddMin(
        JNIEnv*, jclass, jlong h, jint l, jint r) { return add_binary(h, df::NodeKind::kMin, l, r); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddMax(
        JNIEnv*, jclass, jlong h, jint l, jint r) { return add_binary(h, df::NodeKind::kMax, l, r); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddYClampedGradient(
        JNIEnv*, jclass, jlong handle,
        jint fromY, jint toY, jdouble fromValue, jdouble toValue) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kYClampedGradient;
    n.i0   = fromY;
    n.i1   = toY;
    n.d0   = fromValue;
    n.d1   = toValue;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddMapRange(
        JNIEnv*, jclass, jlong handle,
        jint input, jdouble fromMin, jdouble fromMax,
        jdouble toMin, jdouble toMax) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kMapRange;
    n.a    = static_cast<df::NodeRef>(input);
    n.d0   = fromMin;
    n.d1   = fromMax;
    n.d2   = toMin;
    n.d3   = toMax;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddLerp(
        JNIEnv*, jclass, jlong handle, jint t, jint low, jint high) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kLerp;
    n.a    = static_cast<df::NodeRef>(t);
    n.b    = static_cast<df::NodeRef>(low);
    n.c    = static_cast<df::NodeRef>(high);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddRangeChoice(
        JNIEnv*, jclass, jlong handle,
        jint input, jdouble minIncl, jdouble maxExcl,
        jint whenIn, jint whenOut) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kRangeChoice;
    n.a    = static_cast<df::NodeRef>(input);
    n.b    = static_cast<df::NodeRef>(whenIn);
    n.c    = static_cast<df::NodeRef>(whenOut);
    n.d0   = minIncl;
    n.d1   = maxExcl;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddNoise(
        JNIEnv*, jclass, jlong handle,
        jlong noiseHandle, jdouble scaleXZ, jdouble scaleY) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind      = df::NodeKind::kNoise;
    n.d0        = scaleXZ;
    n.d1        = scaleY;
    n.noise_ptr = dpn_from(noiseHandle);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddShiftedNoise(
        JNIEnv*, jclass, jlong handle,
        jint shiftX, jint shiftY, jint shiftZ,
        jlong noiseHandle, jdouble xzScale, jdouble yScale) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind      = df::NodeKind::kShiftedNoise;
    n.a         = static_cast<df::NodeRef>(shiftX);
    n.b         = static_cast<df::NodeRef>(shiftY);
    n.c         = static_cast<df::NodeRef>(shiftZ);
    n.d0        = xzScale;
    n.d1        = yScale;
    n.noise_ptr = dpn_from(noiseHandle);
    return push_node(a, n);
}

// ---- Worldgen-4c additions ------------------------------------------------

static jint add_shift_family(jlong handle, df::NodeKind kind, jlong noiseHandle) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind      = kind;
    n.noise_ptr = dpn_from(noiseHandle);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddShiftA(
        JNIEnv*, jclass, jlong h, jlong nh) {
    return add_shift_family(h, df::NodeKind::kShiftA, nh);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddShiftB(
        JNIEnv*, jclass, jlong h, jlong nh) {
    return add_shift_family(h, df::NodeKind::kShiftB, nh);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddShift(
        JNIEnv*, jclass, jlong h, jlong nh) {
    return add_shift_family(h, df::NodeKind::kShift, nh);
}

static jint add_cache(jlong handle, df::NodeKind kind, jint input) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = kind;
    n.a    = static_cast<df::NodeRef>(input);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddCache2D(
        JNIEnv*, jclass, jlong h, jint i) { return add_cache(h, df::NodeKind::kCache2D, i); }
JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddCacheOnce(
        JNIEnv*, jclass, jlong h, jint i) { return add_cache(h, df::NodeKind::kCacheOnce, i); }
JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddCacheAllInCell(
        JNIEnv*, jclass, jlong h, jint i) { return add_cache(h, df::NodeKind::kCacheAllInCell, i); }
JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddCacheAllInCellValue(
        JNIEnv*, jclass, jlong handle) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kCacheAllInCell;
    n.a = -1;
    return push_node(a, n);
}
JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddFlatCache(
        JNIEnv*, jclass, jlong h, jint i) { return add_cache(h, df::NodeKind::kFlatCache, i); }

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddInterpolated(
        JNIEnv*, jclass, jlong h, jint i) {
    return add_cache(h, df::NodeKind::kInterpolated, i);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddWeirdScaledSampler(
        JNIEnv*, jclass, jlong handle, jint input, jlong noiseHandle, jint type) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind      = df::NodeKind::kWeirdScaledSampler;
    n.a         = static_cast<df::NodeRef>(input);
    n.noise_ptr = dpn_from(noiseHandle);
    n.d0        = static_cast<double>(type);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddEndIslands(
        JNIEnv*, jclass, jlong handle, jlong simplexHandle) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind        = df::NodeKind::kEndIslands;
    // SimplexNoiseSampler is a standalone heap allocation; its
    // jlong handle is a direct pointer. No layout-offset trick needed
    // (unlike NativeDoublePerlinNoise's Bundle wrapper).
    n.simplex_ptr = reinterpret_cast<const lattice::world::gen::noise::SimplexNoiseSampler*>(simplexHandle);
    return push_node(a, n);
}

// ---- Worldgen-7 additions -------------------------------------------------

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddClamp(
        JNIEnv*, jclass, jlong handle, jint input, jdouble minValue, jdouble maxValue) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kClamp;
    n.a    = static_cast<df::NodeRef>(input);
    n.d0   = minValue;
    n.d1   = maxValue;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddBlendAlpha(
        JNIEnv*, jclass, jlong handle) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBlendAlpha;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddBlendOffset(
        JNIEnv*, jclass, jlong handle) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBlendOffset;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddBlendDensity(
        JNIEnv*, jclass, jlong handle, jint input) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBlendDensity;
    n.a    = static_cast<df::NodeRef>(input);
    return push_node(a, n);
}

// Zero roots selects the arena root. Batch roots are validated at compilation
// and copied into the worker's cache; no per-call root marshalling is needed.
JNIEXPORT std::int32_t lattice_density_grid_v1(
        std::int64_t handle, std::int64_t cache_handle, std::int32_t roots,
        double x, double y, double z, double dx, double dy, double dz,
        std::int32_t cell_x, std::int32_t cell_z,
        std::int32_t nx, std::int32_t ny, std::int32_t nz,
        double* out, std::int32_t capacity) noexcept {
    auto* arena = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cache_handle);
    if (!arena || !cache || !out || roots < 0 || nx <= 0 || ny <= 0 || nz <= 0
            || capacity / nx / ny / nz < (roots == 0 ? 1 : roots)
            || cell_x > INT32_MAX - (nx - 1) || cell_z > INT32_MAX - (nz - 1)
            || cache->batch_roots.size() < static_cast<std::size_t>(roots)) return 1;
    cache->clear();
    if (roots == 0) {
        df::evaluate_grid(*arena, arena->root, x, y, z, dx, dy, dz,
                          cell_x, cell_z, nx, ny, nz, cache, out);
    } else {
        df::evaluate_grid_roots(*arena, cache->batch_roots.data(), roots, x, y, z, dx, dy, dz,
                                cell_x, cell_z, nx, ny, nz, cache, out);
    }
    return 0;
}

JNIEXPORT std::int32_t lattice_density_slice_v1(
        std::int64_t handle, std::int64_t cache_handle, std::int32_t roots,
        double x, double y, double z, double dy,
        std::int32_t cell_x, std::int32_t first_z, std::int32_t width,
        std::int32_t rows_y, std::int32_t rows_z, double* out, std::int32_t capacity) noexcept {
    auto* arena = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cache_handle);
    if (!arena || !cache || !out || roots <= 0 || width <= 0 || rows_y <= 0 || rows_z <= 0
            || capacity / rows_y / rows_z < roots || first_z > INT32_MAX - (rows_z - 1)
            || cache->batch_roots.size() < static_cast<std::size_t>(roots)) return 1;
    for (int row = 0; row < rows_z; ++row) {
        cache->clear_bound_slice_row();
        for (int i = 0; i < roots; ++i) {
            df::evaluate_y_column(*arena, cache->batch_roots[i], x, y, z + double(row) * width,
                                  dy, cell_x, first_z + row, rows_y, cache,
                                  out + (i * rows_z + row) * rows_y);
        }
    }
    return 0;
}

// ---- Worldgen-9: batched cell-grid evaluation ------------------------------

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateGrid(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jdouble x0, jdouble y0, jdouble z0,
        jdouble dx, jdouble dy, jdouble dz,
        jint cellX0, jint cellZ0,
        jint nx, jint ny, jint nz,
        jdoubleArray out) {
    auto* a = arena_from(handle);
    if (!a) {
        lattice::jni::throw_illegal_state(env, "lattice density: null arena");
        return;
    }
    if (!out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null output array");
        return;
    }
    if (nx <= 0 || ny <= 0 || nz <= 0) return;

    const long long required = static_cast<long long>(nx)
                             * static_cast<long long>(ny)
                             * static_cast<long long>(nz);

    lattice::jni::CriticalDoubleArray buf{env, out};
    if (!buf) {
        lattice::jni::throw_illegal_state(env, "lattice density: array critical lock failed");
        return;
    }
    if (static_cast<long long>(buf.size()) < required) {
        lattice::jni::throw_illegal_arg(env, "lattice density: output array too small");
        return;
    }

    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (cache) cache->clear();
    df::evaluate_grid(*a, a->root,
                      static_cast<double>(x0),
                      static_cast<double>(y0),
                      static_cast<double>(z0),
                      static_cast<double>(dx),
                      static_cast<double>(dy),
                      static_cast<double>(dz),
                      static_cast<int>(cellX0),
                      static_cast<int>(cellZ0),
                      static_cast<int>(nx),
                      static_cast<int>(ny),
                      static_cast<int>(nz),
                        cache,
                        reinterpret_cast<double*>(buf.data()));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateGridRoots(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jintArray roots, jint count,
        jdouble x0, jdouble y0, jdouble z0,
        jdouble dx, jdouble dy, jdouble dz,
        jint cellX0, jint cellZ0,
        jint nx, jint ny, jint nz,
        jdoubleArray out) {
    auto* arena = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!arena || !cache || !roots || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null grid roots input");
        return;
    }
    if (count <= 0 || nx <= 0 || ny <= 0 || nz <= 0) return;
    if (env->GetArrayLength(roots) < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: grid roots array too small");
        return;
    }

    lattice::jni::CriticalIntArray root_buffer{env, roots};
    if (!root_buffer) {
        lattice::jni::throw_illegal_state(env, "lattice density: grid roots lock failed");
        return;
    }
    std::vector<df::NodeRef> root_refs(static_cast<std::size_t>(count));
    for (jint i = 0; i < count; ++i) {
        const auto root = static_cast<df::NodeRef>(root_buffer.data()[i]);
        if (root < 0 || static_cast<std::size_t>(root) >= arena->nodes.size()) {
            root_buffer.release_ro();
            lattice::jni::throw_illegal_arg(env, "lattice density: invalid grid root node");
            return;
        }
        root_refs[static_cast<std::size_t>(i)] = root;
    }
    root_buffer.release_ro();

    const long long root_stride = static_cast<long long>(nx)
                                * static_cast<long long>(ny)
                                * static_cast<long long>(nz);
    const long long required = root_stride * static_cast<long long>(count);
    if (root_stride <= 0 || required <= 0 || static_cast<long long>(env->GetArrayLength(out)) < required) {
        lattice::jni::throw_illegal_arg(env, "lattice density: grid roots output too small");
        return;
    }

    lattice::jni::CriticalDoubleArray output{env, out};
    if (!output) {
        lattice::jni::throw_illegal_state(env, "lattice density: grid roots output lock failed");
        return;
    }
    cache->clear();
    df::evaluate_grid_roots(
            *arena, root_refs.data(), static_cast<int>(count),
            static_cast<double>(x0), static_cast<double>(y0), static_cast<double>(z0),
            static_cast<double>(dx), static_cast<double>(dy), static_cast<double>(dz),
            static_cast<int>(cellX0), static_cast<int>(cellZ0),
            static_cast<int>(nx), static_cast<int>(ny), static_cast<int>(nz),
            cache, reinterpret_cast<double*>(output.data()));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumn(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jdouble x, jdouble y0, jdouble z, jdouble dy,
        jint cellX, jint cellZ,
        jint ny,
        jdoubleArray out) {
    auto* a = arena_from(handle);
    if (!a) {
        lattice::jni::throw_illegal_state(env, "lattice density: null arena");
        return;
    }
    if (!out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null column output array");
        return;
    }
    if (ny <= 0) return;

    lattice::jni::CriticalDoubleArray buf{env, out};
    if (!buf) {
        lattice::jni::throw_illegal_state(env, "lattice density: column array critical lock failed");
        return;
    }
    if (static_cast<long long>(buf.size()) < static_cast<long long>(ny)) {
        lattice::jni::throw_illegal_arg(env, "lattice density: column output array too small");
        return;
    }

    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (cache) cache->clear();
    df::evaluate_y_column(*a, a->root,
                          static_cast<double>(x),
                          static_cast<double>(y0),
                          static_cast<double>(z),
                          static_cast<double>(dy),
                          static_cast<int>(cellX),
                          static_cast<int>(cellZ),
                          static_cast<int>(ny),
                          cache,
                          reinterpret_cast<double*>(buf.data()));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumns(
        JNIEnv* env, jclass /*cls*/,
        jlongArray handles, jlongArray cacheHandles, jint count,
        jdouble x, jdouble y0, jdouble z, jdouble dy,
        jint cellX, jint cellZ,
        jint ny,
        jobjectArray out) {
    if (!handles || !cacheHandles || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null batch arrays");
        return;
    }
    if (count <= 0 || ny <= 0) return;
    const jsize handle_count = env->GetArrayLength(handles);
    const jsize cache_count = env->GetArrayLength(cacheHandles);
    const jsize out_count = env->GetArrayLength(out);
    if (handle_count < count || cache_count < count || out_count < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: batch arrays too small");
        return;
    }

    jlong* handle_data = env->GetLongArrayElements(handles, nullptr);
    if (!handle_data) return;
    jlong* cache_data = env->GetLongArrayElements(cacheHandles, nullptr);
    if (!cache_data) {
        env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
        return;
    }

    for (jsize i = 0; i < count; ++i) {
        auto* a = arena_from(handle_data[i]);
        auto* cache = reinterpret_cast<df::CacheState*>(cache_data[i]);
        if (!a) {
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            lattice::jni::throw_illegal_state(env, "lattice density: null arena in batch");
            return;
        }
        auto* out_row = static_cast<jdoubleArray>(env->GetObjectArrayElement(out, i));
        if (!out_row) {
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            lattice::jni::throw_illegal_arg(env, "lattice density: null batch output row");
            return;
        }
        bool row_too_small = false;
        {
            lattice::jni::CriticalDoubleArray buf{env, out_row};
            if (!buf) {
                env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
                env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
                lattice::jni::throw_illegal_state(env, "lattice density: batch output lock failed");
                return;
            }
            row_too_small = buf.size() < static_cast<std::size_t>(ny);
            if (!row_too_small) {
                if (cache) cache->clear();
                df::evaluate_y_column(*a, a->root,
                                      static_cast<double>(x),
                                      static_cast<double>(y0),
                                      static_cast<double>(z),
                                      static_cast<double>(dy),
                                      static_cast<int>(cellX),
                                      static_cast<int>(cellZ),
                                      static_cast<int>(ny),
                                      cache,
                                      reinterpret_cast<double*>(buf.data()));
            }
        }
        env->DeleteLocalRef(out_row);
        if (row_too_small) {
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            lattice::jni::throw_illegal_arg(env, "lattice density: batch output row too small");
            return;
        }
    }

    env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
    env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumnsFlatRows(
        JNIEnv* env, jclass /*cls*/,
        jlongArray handles, jlongArray cacheHandles, jint count,
        jdouble x, jdouble y0, jdouble z0, jdouble dy,
        jint cellX, jint firstCellZ, jint cellWidth,
        jint yRows, jint zRows,
        jobjectArray out) {
    if (!handles || !cacheHandles || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null flat row batch arrays");
        return;
    }
    if (count <= 0 || yRows <= 0 || zRows <= 0 || cellWidth <= 0) return;

    const jsize handle_count = env->GetArrayLength(handles);
    const jsize cache_count = env->GetArrayLength(cacheHandles);
    const jsize out_count = env->GetArrayLength(out);
    if (handle_count < count || cache_count < count || out_count < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: flat row batch arrays too small");
        return;
    }

    jlong* handle_data = env->GetLongArrayElements(handles, nullptr);
    if (!handle_data) return;
    jlong* cache_data = env->GetLongArrayElements(cacheHandles, nullptr);
    if (!cache_data) {
        env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
        return;
    }

    const jlong required = static_cast<jlong>(yRows) * static_cast<jlong>(zRows);
    for (jint i = 0; i < count; ++i) {
        auto* a = arena_from(handle_data[i]);
        if (!a) {
            lattice::jni::throw_illegal_state(env, "lattice density: null arena in flat row batch");
            break;
        }
        auto* out_row = static_cast<jdoubleArray>(env->GetObjectArrayElement(out, i));
        if (!out_row) {
            lattice::jni::throw_illegal_arg(env, "lattice density: null flat row batch output");
            break;
        }
        bool valid = false;
        {
            lattice::jni::CriticalDoubleArray buffer{env, out_row};
            if (!buffer) {
                lattice::jni::throw_illegal_state(env, "lattice density: flat row batch output lock failed");
            } else if (static_cast<jlong>(buffer.size()) < required) {
                lattice::jni::throw_illegal_arg(env, "lattice density: flat row batch output too small");
            } else {
                auto* cache = reinterpret_cast<df::CacheState*>(cache_data[i]);
                auto* values = reinterpret_cast<double*>(buffer.data());
                for (jint z_row = 0; z_row < zRows; ++z_row) {
                    if (cache) cache->clear();
                    df::evaluate_y_column(*a, a->root,
                                          static_cast<double>(x),
                                          static_cast<double>(y0),
                                          static_cast<double>(z0) + static_cast<double>(z_row) * cellWidth,
                                          static_cast<double>(dy),
                                          static_cast<int>(cellX),
                                          static_cast<int>(firstCellZ + z_row),
                                          static_cast<int>(yRows),
                                          cache,
                                          values + static_cast<std::size_t>(z_row) * static_cast<std::size_t>(yRows));
                }
                valid = true;
            }
        }
        env->DeleteLocalRef(out_row);
        if (!valid) break;
    }

    env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
    env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumnRootsFlatRows(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jintArray roots, jint count,
        jdouble x, jdouble y0, jdouble z0, jdouble dy,
        jint cellX, jint firstCellZ, jint cellWidth,
        jint yRows, jint zRows,
        jobjectArray out) {
    auto* arena = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!arena || !cache || !roots || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null shared root batch input");
        return;
    }
    if (count <= 0 || yRows <= 0 || zRows <= 0 || cellWidth <= 0) return;
    if (env->GetArrayLength(roots) < count || env->GetArrayLength(out) < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: shared root batch arrays too small");
        return;
    }

    const jlong required = static_cast<jlong>(yRows) * static_cast<jlong>(zRows);
    std::vector<jdoubleArray> output_arrays(static_cast<std::size_t>(count), nullptr);
    for (jint i = 0; i < count; ++i) {
        auto* output = static_cast<jdoubleArray>(env->GetObjectArrayElement(out, i));
        if (!output || static_cast<jlong>(env->GetArrayLength(output)) < required) {
            if (output) env->DeleteLocalRef(output);
            for (jint j = 0; j < i; ++j) env->DeleteLocalRef(output_arrays[static_cast<std::size_t>(j)]);
            lattice::jni::throw_illegal_arg(env, "lattice density: shared root batch output too small");
            return;
        }
        output_arrays[static_cast<std::size_t>(i)] = output;
    }

    jint* root_data = env->GetIntArrayElements(roots, nullptr);
    if (!root_data) {
        for (auto* output : output_arrays) env->DeleteLocalRef(output);
        return;
    }
    std::vector<jdouble*> output_data(static_cast<std::size_t>(count), nullptr);
    for (jint i = 0; i < count; ++i) {
        const jint root = root_data[i];
        if (root < 0 || static_cast<std::size_t>(root) >= arena->nodes.size()) {
            for (jint j = 0; j < i; ++j) {
                env->ReleaseDoubleArrayElements(output_arrays[static_cast<std::size_t>(j)],
                                                output_data[static_cast<std::size_t>(j)], 0);
            }
            env->ReleaseIntArrayElements(roots, root_data, JNI_ABORT);
            for (auto* output : output_arrays) env->DeleteLocalRef(output);
            lattice::jni::throw_illegal_arg(env, "lattice density: invalid shared root batch node");
            return;
        }
        output_data[static_cast<std::size_t>(i)] =
                env->GetDoubleArrayElements(output_arrays[static_cast<std::size_t>(i)], nullptr);
        if (!output_data[static_cast<std::size_t>(i)]) {
            for (jint j = 0; j < i; ++j) {
                env->ReleaseDoubleArrayElements(output_arrays[static_cast<std::size_t>(j)],
                                                output_data[static_cast<std::size_t>(j)], 0);
            }
            env->ReleaseIntArrayElements(roots, root_data, JNI_ABORT);
            for (auto* output : output_arrays) env->DeleteLocalRef(output);
            return;
        }
    }

    for (jint z_row = 0; z_row < zRows; ++z_row) {
        cache->clear();
        const double z = static_cast<double>(z0) + static_cast<double>(z_row) * cellWidth;
        const int cell_z = static_cast<int>(firstCellZ + z_row);
        const std::size_t offset = static_cast<std::size_t>(z_row) * static_cast<std::size_t>(yRows);
        for (jint i = 0; i < count; ++i) {
            df::evaluate_y_column(*arena, static_cast<df::NodeRef>(root_data[i]),
                                  static_cast<double>(x), static_cast<double>(y0), z,
                                  static_cast<double>(dy), static_cast<int>(cellX), cell_z,
                                  static_cast<int>(yRows), cache,
                                  reinterpret_cast<double*>(output_data[static_cast<std::size_t>(i)]) + offset);
        }
    }

    for (jint i = 0; i < count; ++i) {
        env->ReleaseDoubleArrayElements(output_arrays[static_cast<std::size_t>(i)],
                                        output_data[static_cast<std::size_t>(i)], 0);
    }
    env->ReleaseIntArrayElements(roots, root_data, JNI_ABORT);
    for (auto* output : output_arrays) env->DeleteLocalRef(output);
}

// Fast slice-batch ABI. The roots are copied into CacheState when the batch
// arena is configured/created, so this hot path only resolves output arrays
// and performs the native row evaluation.
JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumnRootsFlatRowsFast(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle, jint count,
        jdouble x, jdouble y0, jdouble z0, jdouble dy,
        jint cellX, jint firstCellZ, jint cellWidth,
        jint yRows, jint zRows,
        jobjectArray out) {
    auto* arena = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!arena || !cache || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null shared root batch fast input");
        return;
    }
    if (count <= 0 || yRows <= 0 || zRows <= 0 || cellWidth <= 0) return;
    if (env->GetArrayLength(out) < count
            || cache->batch_roots.size() < static_cast<std::size_t>(count)) {
        lattice::jni::throw_illegal_arg(env, "lattice density: shared root batch fast arrays too small");
        return;
    }

    const jlong required = static_cast<jlong>(yRows) * static_cast<jlong>(zRows);
    std::vector<jdoubleArray> output_arrays(static_cast<std::size_t>(count), nullptr);
    for (jint i = 0; i < count; ++i) {
        auto* output = static_cast<jdoubleArray>(env->GetObjectArrayElement(out, i));
        if (!output || static_cast<jlong>(env->GetArrayLength(output)) < required) {
            if (output) env->DeleteLocalRef(output);
            for (jint j = 0; j < i; ++j) {
                env->DeleteLocalRef(output_arrays[static_cast<std::size_t>(j)]);
            }
            lattice::jni::throw_illegal_arg(env, "lattice density: shared root batch fast output too small");
            return;
        }
        output_arrays[static_cast<std::size_t>(i)] = output;
    }

    // All Java object/length queries are complete before entering the
    // critical sections. The native evaluator performs no JNI calls.
    std::vector<jdouble*> output_data(static_cast<std::size_t>(count), nullptr);
    for (jint i = 0; i < count; ++i) {
        auto* data = static_cast<jdouble*>(env->GetPrimitiveArrayCritical(
                output_arrays[static_cast<std::size_t>(i)], nullptr));
        if (!data) {
            for (jint j = 0; j < i; ++j) {
                env->ReleasePrimitiveArrayCritical(
                        output_arrays[static_cast<std::size_t>(j)],
                        output_data[static_cast<std::size_t>(j)], JNI_ABORT);
            }
            for (auto* output : output_arrays) env->DeleteLocalRef(output);
            return;
        }
        output_data[static_cast<std::size_t>(i)] = data;
    }

    for (jint z_row = 0; z_row < zRows; ++z_row) {
        cache->clear();
        const double z = static_cast<double>(z0) + static_cast<double>(z_row) * cellWidth;
        const int cell_z = static_cast<int>(firstCellZ + z_row);
        const std::size_t offset = static_cast<std::size_t>(z_row) * static_cast<std::size_t>(yRows);
        for (jint i = 0; i < count; ++i) {
            df::evaluate_y_column(*arena, cache->batch_roots[static_cast<std::size_t>(i)],
                                  static_cast<double>(x), static_cast<double>(y0), z,
                                  static_cast<double>(dy), static_cast<int>(cellX), cell_z,
                                  static_cast<int>(yRows), cache,
                                  reinterpret_cast<double*>(output_data[static_cast<std::size_t>(i)]) + offset);
        }
    }

    for (jint i = 0; i < count; ++i) {
        env->ReleasePrimitiveArrayCritical(
                output_arrays[static_cast<std::size_t>(i)],
                output_data[static_cast<std::size_t>(i)], 0);
    }
    for (auto* output : output_arrays) env->DeleteLocalRef(output);
}

// Bound slice-batch ABI. The binding side table retains only global array
// references and their lengths; primitive critical pointers are strictly
// acquired and released within this call.
JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumnRootsFlatRowsBound(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle, jint bindingSlot, jint count,
        jdouble x, jdouble y0, jdouble z0, jdouble dy,
        jint cellX, jint firstCellZ, jint cellWidth,
        jint yRows, jint zRows) {
    auto* arena = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!arena || !cache || bindingSlot < 0 || bindingSlot >= 2) {
        lattice::jni::throw_illegal_arg(env, "lattice density: invalid bound slice batch input");
        return;
    }
    if (count <= 0 || yRows <= 0 || zRows <= 0 || cellWidth <= 0) return;
    const jlong required = static_cast<jlong>(yRows) * static_cast<jlong>(zRows);

    auto* entry = static_cast<BoundSliceOutputs*>(cache->jni_bound_slice_outputs);
    if (!entry) {
        lattice::jni::throw_illegal_state(env, "lattice density: missing bound slice outputs");
        return;
    }
    std::unique_lock<std::mutex> entry_lock(entry->mutex);
    const auto& binding = entry->slots[static_cast<std::size_t>(bindingSlot)];
    if (binding.arrays.size() != static_cast<std::size_t>(count)
            || binding.lengths.size() != binding.arrays.size()
            || cache->batch_roots.size() < static_cast<std::size_t>(count)) {
        lattice::jni::throw_illegal_arg(env, "lattice density: bound slice batch arrays too small");
        return;
    }
    for (jint i = 0; i < count; ++i) {
        if (static_cast<jlong>(binding.lengths[static_cast<std::size_t>(i)]) < required) {
            lattice::jni::throw_illegal_arg(env, "lattice density: bound slice batch output too small");
            return;
        }
    }

    // Scratch capacity is reused per JNI thread. It is scrubbed before every
    // return, so no GetPrimitiveArrayCritical pointer persists across calls.
    thread_local std::vector<jdouble*> output_data;
    output_data.assign(static_cast<std::size_t>(count), nullptr);
    for (jint i = 0; i < count; ++i) {
        auto* data = static_cast<jdouble*>(env->GetPrimitiveArrayCritical(
                binding.arrays[static_cast<std::size_t>(i)], nullptr));
        if (!data) {
            for (jint j = 0; j < i; ++j) {
                env->ReleasePrimitiveArrayCritical(
                        binding.arrays[static_cast<std::size_t>(j)],
                        output_data[static_cast<std::size_t>(j)], JNI_ABORT);
            }
            std::fill(output_data.begin(), output_data.end(), nullptr);
            return;
        }
        output_data[static_cast<std::size_t>(i)] = data;
    }

    for (jint z_row = 0; z_row < zRows; ++z_row) {
        // This CacheState belongs exclusively to SliceBatchCompilation. It
        // never has CacheAllInCell Java arrays bound, while the column
        // evaluators overwrite every retained scratch element before use.
        cache->clear_bound_slice_row();
        const double z = static_cast<double>(z0) + static_cast<double>(z_row) * cellWidth;
        const int cell_z = static_cast<int>(firstCellZ + z_row);
        const std::size_t offset = static_cast<std::size_t>(z_row) * static_cast<std::size_t>(yRows);
        for (jint i = 0; i < count; ++i) {
            df::evaluate_y_column(*arena, cache->batch_roots[static_cast<std::size_t>(i)],
                                  static_cast<double>(x), static_cast<double>(y0), z,
                                  static_cast<double>(dy), static_cast<int>(cellX), cell_z,
                                  static_cast<int>(yRows), cache,
                                  reinterpret_cast<double*>(output_data[static_cast<std::size_t>(i)]) + offset);
        }
    }

    for (jint i = 0; i < count; ++i) {
        env->ReleasePrimitiveArrayCritical(
                binding.arrays[static_cast<std::size_t>(i)],
                output_data[static_cast<std::size_t>(i)], 0);
    }
    std::fill(output_data.begin(), output_data.end(), nullptr);
}

struct CellColumnCoordinates {
    static constexpr std::size_t kInlineCapacity = 32;

    std::array<double, kInlineCapacity> inline_horizontal_fraction{};
    std::array<double, kInlineCapacity> inline_vertical_fraction{};
    std::array<double, kInlineCapacity> inline_x{};
    std::array<double, kInlineCapacity> inline_offset{};
    std::vector<double> overflow_horizontal_fraction;
    std::vector<double> overflow_vertical_fraction;
    std::vector<double> overflow_x;
    std::vector<double> overflow_offset;
    double* horizontal_fraction = inline_horizontal_fraction.data();
    double* vertical_fraction = inline_vertical_fraction.data();
    double* x = inline_x.data();
    double* offset = inline_offset.data();

    CellColumnCoordinates(int cell_width, int cell_height, double x0)
    {
        const std::size_t width = static_cast<std::size_t>(cell_width);
        const std::size_t height = static_cast<std::size_t>(cell_height);
        const std::size_t maximum = std::max(width, height);
        if (maximum > kInlineCapacity) {
            overflow_horizontal_fraction.resize(width);
            overflow_vertical_fraction.resize(height);
            overflow_x.resize(width);
            overflow_offset.resize(maximum);
            horizontal_fraction = overflow_horizontal_fraction.data();
            vertical_fraction = overflow_vertical_fraction.data();
            x = overflow_x.data();
            offset = overflow_offset.data();
        }
        for (int i = 0; i < cell_width; ++i) {
            const std::size_t index = static_cast<std::size_t>(i);
            const double value = static_cast<double>(i);
            horizontal_fraction[index] = value / static_cast<double>(cell_width);
            x[index] = x0 + value;
            offset[index] = value;
        }
        for (int i = 0; i < cell_height; ++i) {
            const std::size_t index = static_cast<std::size_t>(i);
            vertical_fraction[index] = static_cast<double>(cell_height - 1 - i)
                                     / static_cast<double>(cell_height);
            offset[index] = static_cast<double>(i);
        }
    }
};

bool fill_interpolated_root_column(df::NodeArena& arena,
                                   df::CacheState& cache,
                                   int cell_width,
                                   int cell_height,
                                   int cell_count_xz,
                                   int cell_count_y,
                                   const CellColumnCoordinates& coordinates,
                                   double* dst) noexcept {
    if (arena.root < 0 || static_cast<std::size_t>(arena.root) >= arena.nodes.size()) return false;
    const df::Node& root = arena.nodes[static_cast<std::size_t>(arena.root)];
    if (root.kind != df::NodeKind::kInterpolated || root.cache_slot_id < 0
        || static_cast<std::size_t>(root.cache_slot_id) >= cache.interpolators.size()) return false;

    const std::size_t cell_value_count = static_cast<std::size_t>(cell_width)
                                       * static_cast<std::size_t>(cell_height)
                                       * static_cast<std::size_t>(cell_width);
    for (int lz = 0; lz < cell_count_xz; ++lz) {
        for (int ly = 0; ly < cell_count_y; ++ly) {
            df::on_sampled_cell_corners(cache, ly, lz);
            const auto& it = cache.interpolators[static_cast<std::size_t>(root.cache_slot_id)];
            std::size_t index = (static_cast<std::size_t>(lz) * static_cast<std::size_t>(cell_count_y)
                               + static_cast<std::size_t>(ly)) * cell_value_count;
            for (int iy = 0; iy < cell_height; ++iy) {
                const double fy = coordinates.vertical_fraction[static_cast<std::size_t>(iy)];
                const double x0z0 = it.x0y0z0 + fy * (it.x0y1z0 - it.x0y0z0);
                const double x1z0 = it.x1y0z0 + fy * (it.x1y1z0 - it.x1y0z0);
                const double x0z1 = it.x0y0z1 + fy * (it.x0y1z1 - it.x0y0z1);
                const double x1z1 = it.x1y0z1 + fy * (it.x1y1z1 - it.x1y0z1);
                for (int ix = 0; ix < cell_width; ++ix) {
                    const double fx = coordinates.horizontal_fraction[static_cast<std::size_t>(ix)];
                    const double z0 = x0z0 + fx * (x1z0 - x0z0);
                    const double z1 = x0z1 + fx * (x1z1 - x0z1);
                    for (int iz = 0; iz < cell_width; ++iz) {
                        const double fz = coordinates.horizontal_fraction[static_cast<std::size_t>(iz)];
                        dst[index++] = z0 + fz * (z1 - z0);
                    }
                }
            }
        }
    }
    return true;
}

// Evaluate a compiled interpolated root in four Z lanes. The interpolation
// object is mutable and shared by the recursive evaluator, so each lane first
// advances interpolateZ and snapshots the resulting values. The Program then
// reads that lane-local view while cache probes/stores still execute in the
// original point order against the shared CacheState.
bool fill_interpolated_program_column(df::NodeArena& arena,
                                      df::CacheState& cache,
                                      int cell_x,
                                      int first_cell_z,
                                      double z0,
                                      double y_min,
                                      bool clear_per_cell,
                                      int cell_width,
                                      int cell_height,
                                      int cell_count_xz,
                                      int cell_count_y,
                                      const CellColumnCoordinates& coordinates,
                                      double* dst) noexcept {
    if (!dst) return false;
    const auto* program = dfc::find_program(arena, arena.root);
    if (!program) return false;

    const std::size_t interpolator_count = cache.interpolators.size();
    cache.program_interpolated_results.resize(interpolator_count * 4u);
    df::Context points[4]{};
    const std::size_t cell_value_count = static_cast<std::size_t>(cell_width)
                                       * static_cast<std::size_t>(cell_height)
                                       * static_cast<std::size_t>(cell_width);
    for (int lz = 0; lz < cell_count_xz; ++lz) {
        const int cell_z = first_cell_z + lz;
        const double cell_z0 = z0 + static_cast<double>(lz * cell_width);
        for (int ly = 0; ly < cell_count_y; ++ly) {
            if (clear_per_cell) cache.clear_evaluation_caches();
            df::start_interpolation(cache);
            df::on_sampled_cell_corners(cache, ly, lz);
            const double y_top = y_min + static_cast<double>(ly * cell_height + cell_height - 1);
            const std::size_t base = (static_cast<std::size_t>(lz) * static_cast<std::size_t>(cell_count_y)
                                     + static_cast<std::size_t>(ly)) * cell_value_count;
            for (std::size_t slot = 0; slot < cache.cell_array_count(); ++slot) {
                if (cache.cell_array_at(slot).data) cache.set_cell_array_offset(slot, base);
            }
            for (int iy = 0; iy < cell_height; ++iy) {
                const int in_cell_y = cell_height - 1 - iy;
                const double y = y_top - coordinates.offset[static_cast<std::size_t>(iy)];
                df::interpolate_y(cache, coordinates.vertical_fraction[static_cast<std::size_t>(iy)]);
                for (int ix = 0; ix < cell_width; ++ix) {
                    const double x = coordinates.x[static_cast<std::size_t>(ix)];
                    df::interpolate_x(cache, coordinates.horizontal_fraction[static_cast<std::size_t>(ix)]);
                    int iz = 0;
                    while (iz < cell_width) {
                        const int count = std::min(4, cell_width - iz);
                        for (int lane = 0; lane < count; ++lane) {
                            const int in_cell_z = iz + lane;
                            df::interpolate_z(cache, coordinates.horizontal_fraction[static_cast<std::size_t>(in_cell_z)]);
                            auto& point = points[lane];
                            point = df::Context{};
                            point.x = x;
                            point.y = y;
                            point.z = cell_z0 + coordinates.offset[static_cast<std::size_t>(in_cell_z)];
                            point.cache = &cache;
                            point.cellX = cell_x;
                            point.cellZ = cell_z;
                            point.inCellX = ix;
                            point.inCellY = in_cell_y;
                            point.inCellZ = in_cell_z;
                            point.cellWidth = cell_width;
                            point.cellHeight = cell_height;
                            point.interpolated_results = interpolator_count == 0
                                ? nullptr : cache.program_interpolated_results.data()
                                    + static_cast<std::size_t>(lane) * interpolator_count;
                            point.interpolated_result_count = interpolator_count;
                            for (std::size_t slot = 0; slot < interpolator_count; ++slot) {
                                cache.program_interpolated_results[static_cast<std::size_t>(lane) * interpolator_count + slot]
                                    = cache.interpolators[slot].result;
                            }
                        }
                        const std::size_t index = base
                            + (static_cast<std::size_t>(iy) * static_cast<std::size_t>(cell_width)
                               + static_cast<std::size_t>(ix)) * static_cast<std::size_t>(cell_width)
                            + static_cast<std::size_t>(iz);
                        dfc::evaluate_batch(*program, arena, points, static_cast<std::size_t>(count),
                                            dst + index, cache.program_batch);
                        iz += count;
                    }
                }
            }
            df::stop_interpolation(cache);
        }
    }
    if (cache.execution_stats) {
        ++cache.execution_stats->compiled_column_calls;
        cache.execution_stats->compiled_points += static_cast<std::uint64_t>(cell_count_xz)
            * static_cast<std::uint64_t>(cell_count_y)
            * static_cast<std::uint64_t>(cell_value_count);
    }
    return true;
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumnsFlat(
        JNIEnv* env, jclass /*cls*/,
        jlongArray handles, jlongArray cacheHandles, jint count,
        jdouble x, jdouble y0, jdouble z, jdouble dy,
        jint cellX, jint cellZ,
        jint ny,
        jobjectArray out,
        jint outputOffset) {
    if (!handles || !cacheHandles || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null flat batch arrays");
        return;
    }
    if (count <= 0 || ny <= 0) return;
    if (outputOffset < 0) {
        lattice::jni::throw_illegal_arg(env, "lattice density: negative flat output offset");
        return;
    }

    const jsize handle_count = env->GetArrayLength(handles);
    const jsize cache_count = env->GetArrayLength(cacheHandles);
    const jsize out_count = env->GetArrayLength(out);
    if (handle_count < count || cache_count < count || out_count < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: flat batch arrays too small");
        return;
    }

    jlong* handle_data = env->GetLongArrayElements(handles, nullptr);
    if (!handle_data) return;
    jlong* cache_data = env->GetLongArrayElements(cacheHandles, nullptr);
    if (!cache_data) {
        env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
        return;
    }

    const jlong required = static_cast<jlong>(outputOffset) + static_cast<jlong>(ny);
    for (jint i = 0; i < count; ++i) {
        auto* a = arena_from(handle_data[i]);
        if (!a) {
            lattice::jni::throw_illegal_state(env, "lattice density: null arena in flat batch");
            break;
        }
        auto* out_row = static_cast<jdoubleArray>(env->GetObjectArrayElement(out, i));
        if (!out_row) {
            lattice::jni::throw_illegal_arg(env, "lattice density: null flat batch output row");
            break;
        }
        bool valid = false;
        {
            lattice::jni::CriticalDoubleArray buffer{env, out_row};
            if (!buffer) {
                lattice::jni::throw_illegal_state(env, "lattice density: flat batch output lock failed");
            } else if (static_cast<jlong>(buffer.size()) < required) {
                lattice::jni::throw_illegal_arg(env, "lattice density: flat batch output row too small");
            } else {
                auto* cache = reinterpret_cast<df::CacheState*>(cache_data[i]);
                if (cache) cache->clear();
                df::evaluate_y_column(*a, a->root,
                                      static_cast<double>(x),
                                      static_cast<double>(y0),
                                      static_cast<double>(z),
                                      static_cast<double>(dy),
                                      static_cast<int>(cellX),
                                      static_cast<int>(cellZ),
                                      static_cast<int>(ny),
                                      cache,
                                      reinterpret_cast<double*>(buffer.data()) + outputOffset);
                valid = true;
            }
        }
        env->DeleteLocalRef(out_row);
        if (!valid) break;
    }

    env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
    env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateYColumnsPacked(
        JNIEnv* env, jclass /*cls*/,
        jlongArray handles, jlongArray cacheHandles, jint count,
        jdouble x, jdouble y0, jdouble z, jdouble dy,
        jint cellX, jint cellZ,
        jint ny,
        jdoubleArray outPacked) {
    if (!handles || !cacheHandles || !outPacked) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null packed batch arrays");
        return;
    }
    if (count <= 0 || ny <= 0) return;
    const jsize handle_count = env->GetArrayLength(handles);
    const jsize cache_count = env->GetArrayLength(cacheHandles);
    const std::size_t required = static_cast<std::size_t>(count) * static_cast<std::size_t>(ny);
    if (handle_count < count || cache_count < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: packed batch handle arrays too small");
        return;
    }

    lattice::jni::CriticalLongArray handle_data{env, handles};
    if (!handle_data) {
        lattice::jni::throw_illegal_state(env, "lattice density: packed handles lock failed");
        return;
    }
    lattice::jni::CriticalLongArray cache_data{env, cacheHandles};
    if (!cache_data) {
        lattice::jni::throw_illegal_state(env, "lattice density: packed cache handles lock failed");
        return;
    }
    lattice::jni::CriticalDoubleArray out_data{env, outPacked};
    if (!out_data) {
        lattice::jni::throw_illegal_state(env, "lattice density: packed output lock failed");
        return;
    }
    if (out_data.size() < required) {
        lattice::jni::throw_illegal_arg(env, "lattice density: packed output array too small");
        return;
    }

    for (jint i = 0; i < count; ++i) {
        auto* a = arena_from(handle_data.data()[i]);
        if (!a) {
            lattice::jni::throw_illegal_state(env, "lattice density: null arena in packed batch");
            return;
        }
        auto* cache = reinterpret_cast<df::CacheState*>(cache_data.data()[i]);
        if (cache) cache->clear();
        df::evaluate_y_column(*a, a->root,
                              static_cast<double>(x),
                              static_cast<double>(y0),
                              static_cast<double>(z),
                              static_cast<double>(dy),
                              static_cast<int>(cellX),
                              static_cast<int>(cellZ),
                              static_cast<int>(ny),
                              cache,
                              reinterpret_cast<double*>(out_data.data())
                                      + static_cast<std::size_t>(i) * static_cast<std::size_t>(ny));
    }

    handle_data.release_ro();
    cache_data.release_ro();
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateInterpolatedCell(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jdouble x0, jdouble yTop, jdouble z0,
        jint cellX, jint cellZ,
        jint localCellY, jint localCellZ,
        jint cellWidth, jint cellHeight,
        jobjectArray cacheAllInCellValues,
        jdoubleArray out) {
    auto* a = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!a || !cache) {
        lattice::jni::throw_illegal_state(env, "lattice density: null arena/cache");
        return;
    }
    if (!out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null output array");
        return;
    }
    if (cellWidth <= 0 || cellHeight <= 0) return;

    const long long required = static_cast<long long>(cellWidth)
                             * static_cast<long long>(cellHeight)
                             * static_cast<long long>(cellWidth);
    auto pinned_cache_arrays = cacheAllInCellValues
        ? bind_cache_all_in_cell_arrays(env, *cache, cacheAllInCellValues)
        : bind_bound_cache_all_in_cell_arrays(env, *cache);
    if (env->ExceptionCheck()) return;
    lattice::jni::CriticalDoubleArray buf{env, out};
    if (!buf) {
        unbind_cache_all_in_cell_arrays(*cache);
        lattice::jni::throw_illegal_state(env, "lattice density: array critical lock failed");
        return;
    }
    if (static_cast<long long>(buf.size()) < required) {
        unbind_cache_all_in_cell_arrays(*cache);
        lattice::jni::throw_illegal_arg(env, "lattice density: output array too small");
        return;
    }

    df::start_interpolation(*cache);
    df::on_sampled_cell_corners(*cache, static_cast<int>(localCellY), static_cast<int>(localCellZ));

    df::Context ctx{};
    ctx.cache = cache;
    ctx.cellX = static_cast<int>(cellX);
    ctx.cellZ = static_cast<int>(cellZ);
    ctx.cellWidth = static_cast<int>(cellWidth);
    ctx.cellHeight = static_cast<int>(cellHeight);

    double* dst = reinterpret_cast<double*>(buf.data());
    std::size_t index = 0;
    for (int iy = 0; iy < cellHeight; ++iy) {
        const int in_cell_y = cellHeight - 1 - iy;
        ctx.inCellY = in_cell_y;
        ctx.y = yTop - static_cast<double>(iy);
        df::interpolate_y(*cache, static_cast<double>(in_cell_y) / static_cast<double>(cellHeight));
        for (int ix = 0; ix < cellWidth; ++ix) {
            ctx.inCellX = ix;
            ctx.x = x0 + static_cast<double>(ix);
            df::interpolate_x(*cache, static_cast<double>(ix) / static_cast<double>(cellWidth));
            for (int iz = 0; iz < cellWidth; ++iz) {
                ctx.inCellZ = iz;
                ctx.z = z0 + static_cast<double>(iz);
                df::interpolate_z(*cache, static_cast<double>(iz) / static_cast<double>(cellWidth));
                dst[index++] = df::evaluate(*a, a->root, ctx);
            }
        }
    }
    df::stop_interpolation(*cache);
    unbind_cache_all_in_cell_arrays(*cache);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateCell(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jdouble x0, jdouble yTop, jdouble z0,
        jint cellX, jint cellZ,
        jint cellWidth, jint cellHeight,
        jobjectArray cacheAllInCellValues,
        jdoubleArray out) {
    auto* a = arena_from(handle);
    if (!a) {
        lattice::jni::throw_illegal_state(env, "lattice density: null arena");
        return;
    }
    if (!out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null output array");
        return;
    }
    if (cellWidth <= 0 || cellHeight <= 0) return;

    const long long required = static_cast<long long>(cellWidth)
                             * static_cast<long long>(cellHeight)
                             * static_cast<long long>(cellWidth);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (cache) cache->clear();
    auto pinned_cache_arrays = cache
        ? (cacheAllInCellValues
                ? bind_cache_all_in_cell_arrays(env, *cache, cacheAllInCellValues)
                : bind_bound_cache_all_in_cell_arrays(env, *cache))
        : std::vector<PinnedDoubleArray>{};
    if (env->ExceptionCheck()) return;
    lattice::jni::CriticalDoubleArray buf{env, out};
    if (!buf) {
        if (cache) unbind_cache_all_in_cell_arrays(*cache);
        lattice::jni::throw_illegal_state(env, "lattice density: array critical lock failed");
        return;
    }
    if (static_cast<long long>(buf.size()) < required) {
        if (cache) unbind_cache_all_in_cell_arrays(*cache);
        lattice::jni::throw_illegal_arg(env, "lattice density: output array too small");
        return;
    }

    df::Context ctx{};
    ctx.cache = cache;
    ctx.cellX = static_cast<int>(cellX);
    ctx.cellZ = static_cast<int>(cellZ);
    ctx.cellWidth = static_cast<int>(cellWidth);
    ctx.cellHeight = static_cast<int>(cellHeight);

    double* dst = reinterpret_cast<double*>(buf.data());
    std::size_t index = 0;
    for (int iy = 0; iy < cellHeight; ++iy) {
        ctx.inCellY = cellHeight - 1 - iy;
        ctx.y = yTop - static_cast<double>(iy);
        for (int ix = 0; ix < cellWidth; ++ix) {
            ctx.inCellX = ix;
            ctx.x = x0 + static_cast<double>(ix);
            for (int iz = 0; iz < cellWidth; ++iz) {
                ctx.inCellZ = iz;
                ctx.z = z0 + static_cast<double>(iz);
                dst[index++] = df::evaluate(*a, a->root, ctx);
            }
        }
    }
    if (cache) unbind_cache_all_in_cell_arrays(*cache);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateInterpolatedColumn(
        JNIEnv* env, jclass /*cls*/,
        jlong handle, jlong cacheHandle,
        jdouble x0, jdouble z0, jdouble yMin,
        jint cellX, jint firstCellZ,
        jint cellWidth, jint cellHeight,
        jint cellCountXZ, jint cellCountY,
        jboolean clearPerCell,
        jobjectArray cacheAllInCellValues,
        jdoubleArray out) {
    auto* a = arena_from(handle);
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!a || !cache) {
        lattice::jni::throw_illegal_state(env, "lattice density: null arena/cache");
        return;
    }
    if (!out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null column output array");
        return;
    }
    if (cellWidth <= 0 || cellHeight <= 0 || cellCountXZ <= 0 || cellCountY <= 0) return;

    const long long cell_value_count = static_cast<long long>(cellWidth)
                                     * static_cast<long long>(cellHeight)
                                     * static_cast<long long>(cellWidth);
    const long long required = static_cast<long long>(cellCountXZ)
                             * static_cast<long long>(cellCountY)
                             * cell_value_count;
    const CellColumnCoordinates coordinates(static_cast<int>(cellWidth),
                                            static_cast<int>(cellHeight),
                                            static_cast<double>(x0));
    auto pinned_cache_arrays = cacheAllInCellValues
        ? bind_cache_all_in_cell_arrays(env, *cache, cacheAllInCellValues)
        : bind_bound_cache_all_in_cell_arrays(env, *cache);
    if (env->ExceptionCheck()) return;
    lattice::jni::CriticalDoubleArray buf{env, out};
    if (!buf) {
        unbind_cache_all_in_cell_arrays(*cache);
        lattice::jni::throw_illegal_state(env, "lattice density: column output pin failed");
        return;
    }
    if (static_cast<long long>(buf.size()) < required) {
        unbind_cache_all_in_cell_arrays(*cache);
        lattice::jni::throw_illegal_arg(env, "lattice density: column output array too small");
        return;
    }

    df::Context ctx{};
    ctx.cache = cache;
    ctx.cellX = static_cast<int>(cellX);
    ctx.cellWidth = static_cast<int>(cellWidth);
    ctx.cellHeight = static_cast<int>(cellHeight);

    double* dst = reinterpret_cast<double*>(buf.data());
    if (fill_interpolated_program_column(*a, *cache,
                                       static_cast<int>(cellX),
                                       static_cast<int>(firstCellZ),
                                       static_cast<double>(z0),
                                       static_cast<double>(yMin),
                                       clearPerCell == JNI_TRUE,
                                       static_cast<int>(cellWidth),
                                       static_cast<int>(cellHeight),
                                       static_cast<int>(cellCountXZ),
                                       static_cast<int>(cellCountY),
                                       coordinates, dst)) {
        unbind_cache_all_in_cell_arrays(*cache);
        return;
    }
    if (fill_interpolated_root_column(*a, *cache,
                                      static_cast<int>(cellWidth),
                                      static_cast<int>(cellHeight),
                                      static_cast<int>(cellCountXZ),
                                      static_cast<int>(cellCountY),
                                      coordinates, dst)) {
        unbind_cache_all_in_cell_arrays(*cache);
        return;
    }
    for (int lz = 0; lz < cellCountXZ; ++lz) {
        ctx.cellZ = static_cast<int>(firstCellZ + lz);
        const double cell_z0 = z0 + static_cast<double>(lz * cellWidth);
        for (int ly = 0; ly < cellCountY; ++ly) {
            if (clearPerCell == JNI_TRUE) cache->clear_evaluation_caches();
            df::start_interpolation(*cache);
            df::on_sampled_cell_corners(*cache, ly, lz);
            const double y_top = yMin + static_cast<double>(ly * cellHeight + cellHeight - 1);
            const std::size_t base = (static_cast<std::size_t>(lz) * static_cast<std::size_t>(cellCountY)
                                   + static_cast<std::size_t>(ly))
                                  * static_cast<std::size_t>(cell_value_count);
            if (cacheAllInCellValues) {
                for (std::size_t slot = 0; slot < cache->cell_array_count(); ++slot) {
                    if (cache->cell_array_at(slot).data) {
                        cache->set_cell_array_offset(slot, base);
                    }
                }
            }
            std::size_t index = base;
            for (int iy = 0; iy < cellHeight; ++iy) {
                const int in_cell_y = cellHeight - 1 - iy;
                ctx.inCellY = in_cell_y;
                ctx.y = y_top - coordinates.offset[static_cast<std::size_t>(iy)];
                df::interpolate_y(*cache, coordinates.vertical_fraction[static_cast<std::size_t>(iy)]);
                for (int ix = 0; ix < cellWidth; ++ix) {
                    ctx.inCellX = ix;
                    ctx.x = coordinates.x[static_cast<std::size_t>(ix)];
                    df::interpolate_x(*cache, coordinates.horizontal_fraction[static_cast<std::size_t>(ix)]);
                    for (int iz = 0; iz < cellWidth; ++iz) {
                        ctx.inCellZ = iz;
                        ctx.z = cell_z0 + coordinates.offset[static_cast<std::size_t>(iz)];
                        df::interpolate_z(*cache, coordinates.horizontal_fraction[static_cast<std::size_t>(iz)]);
                        dst[index++] = df::evaluate(*a, a->root, ctx);
                    }
                }
            }
            df::stop_interpolation(*cache);
        }
    }
    unbind_cache_all_in_cell_arrays(*cache);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeEvaluateInterpolatedColumns(
        JNIEnv* env, jclass /*cls*/,
        jlongArray handles, jlongArray cacheHandles, jint count,
        jdouble x0, jdouble z0, jdouble yMin,
        jint cellX, jint firstCellZ,
        jint cellWidth, jint cellHeight,
        jint cellCountXZ, jint cellCountY,
        jobjectArray out) {
    if (!handles || !cacheHandles || !out) {
        lattice::jni::throw_illegal_arg(env, "lattice density: null column batch arrays");
        return;
    }
    if (count <= 0 || cellWidth <= 0 || cellHeight <= 0 || cellCountXZ <= 0 || cellCountY <= 0) return;
    const jsize handle_count = env->GetArrayLength(handles);
    const jsize cache_count = env->GetArrayLength(cacheHandles);
    const jsize out_count = env->GetArrayLength(out);
    if (handle_count < count || cache_count < count || out_count < count) {
        lattice::jni::throw_illegal_arg(env, "lattice density: column batch arrays too small");
        return;
    }

    jlong* handle_data = env->GetLongArrayElements(handles, nullptr);
    if (!handle_data) return;
    jlong* cache_data = env->GetLongArrayElements(cacheHandles, nullptr);
    if (!cache_data) {
        env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
        return;
    }

    const long long cell_value_count = static_cast<long long>(cellWidth)
                                     * static_cast<long long>(cellHeight)
                                     * static_cast<long long>(cellWidth);
    const long long required = static_cast<long long>(cellCountXZ)
                             * static_cast<long long>(cellCountY)
                             * cell_value_count;
    const CellColumnCoordinates coordinates(static_cast<int>(cellWidth),
                                            static_cast<int>(cellHeight),
                                            static_cast<double>(x0));

    for (jsize i = 0; i < count; ++i) {
        auto* a = arena_from(handle_data[i]);
        auto* cache = reinterpret_cast<df::CacheState*>(cache_data[i]);
        if (!a || !cache) {
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            lattice::jni::throw_illegal_state(env, "lattice density: null arena/cache in column batch");
            return;
        }
        auto* out_row = static_cast<jdoubleArray>(env->GetObjectArrayElement(out, i));
        if (!out_row) {
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            lattice::jni::throw_illegal_arg(env, "lattice density: null column batch output row");
            return;
        }
        auto pinned_cache_arrays = bind_bound_cache_all_in_cell_arrays(env, *cache);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out_row);
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            return;
        }
        bool completed = false;
        bool row_too_small = false;
        {
            lattice::jni::CriticalDoubleArray buf{env, out_row};
            if (!buf) {
                unbind_cache_all_in_cell_arrays(*cache);
                env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
                env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
                lattice::jni::throw_illegal_state(env, "lattice density: column batch output pin failed");
                return;
            }
            row_too_small = static_cast<long long>(buf.size()) < required;
            if (!row_too_small) {
                df::Context ctx{};
                ctx.cache = cache;
                ctx.cellX = static_cast<int>(cellX);
                ctx.cellWidth = static_cast<int>(cellWidth);
                ctx.cellHeight = static_cast<int>(cellHeight);

                double* dst = reinterpret_cast<double*>(buf.data());
                if (fill_interpolated_program_column(*a, *cache,
                                                   static_cast<int>(cellX),
                                                   static_cast<int>(firstCellZ),
                                                   static_cast<double>(z0),
                                                   static_cast<double>(yMin),
                                                   false,
                                                   static_cast<int>(cellWidth),
                                                   static_cast<int>(cellHeight),
                                                   static_cast<int>(cellCountXZ),
                                                   static_cast<int>(cellCountY),
                                                   coordinates, dst)) {
                    completed = true;
                }
                if (!completed && fill_interpolated_root_column(*a, *cache,
                                                  static_cast<int>(cellWidth),
                                                  static_cast<int>(cellHeight),
                                                  static_cast<int>(cellCountXZ),
                                                  static_cast<int>(cellCountY),
                                                  coordinates, dst)) {
                    completed = true;
                }
                if (!completed) {
                    for (int lz = 0; lz < cellCountXZ; ++lz) {
                        ctx.cellZ = static_cast<int>(firstCellZ + lz);
                        const double cell_z0 = z0 + static_cast<double>(lz * cellWidth);
                        for (int ly = 0; ly < cellCountY; ++ly) {
                            df::start_interpolation(*cache);
                            df::on_sampled_cell_corners(*cache, ly, lz);
                            const double y_top = yMin + static_cast<double>(ly * cellHeight + cellHeight - 1);
                            const std::size_t base = (static_cast<std::size_t>(lz) * static_cast<std::size_t>(cellCountY)
                                                   + static_cast<std::size_t>(ly))
                                                  * static_cast<std::size_t>(cell_value_count);
                            std::size_t index = base;
                            for (int iy = 0; iy < cellHeight; ++iy) {
                                const int in_cell_y = cellHeight - 1 - iy;
                                ctx.inCellY = in_cell_y;
                                ctx.y = y_top - coordinates.offset[static_cast<std::size_t>(iy)];
                                df::interpolate_y(*cache, coordinates.vertical_fraction[static_cast<std::size_t>(iy)]);
                                for (int ix = 0; ix < cellWidth; ++ix) {
                                    ctx.inCellX = ix;
                                    ctx.x = coordinates.x[static_cast<std::size_t>(ix)];
                                    df::interpolate_x(*cache, coordinates.horizontal_fraction[static_cast<std::size_t>(ix)]);
                                    for (int iz = 0; iz < cellWidth; ++iz) {
                                        ctx.inCellZ = iz;
                                        ctx.z = cell_z0 + coordinates.offset[static_cast<std::size_t>(iz)];
                                        df::interpolate_z(*cache, coordinates.horizontal_fraction[static_cast<std::size_t>(iz)]);
                                        dst[index++] = df::evaluate(*a, a->root, ctx);
                                    }
                                }
                            }
                            df::stop_interpolation(*cache);
                        }
                    }
                }
            }
        }
        env->DeleteLocalRef(out_row);
        unbind_cache_all_in_cell_arrays(*cache);
        if (row_too_small) {
            env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
            env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
            lattice::jni::throw_illegal_arg(env, "lattice density: column batch output row too small");
            return;
        }
    }

    env->ReleaseLongArrayElements(cacheHandles, cache_data, JNI_ABORT);
    env->ReleaseLongArrayElements(handles, handle_data, JNI_ABORT);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeCacheSlot(
        JNIEnv*, jclass, jlong handle, jint nodeRef) {
    auto* a = arena_from(handle);
    if (!a || nodeRef < 0 || static_cast<std::size_t>(nodeRef) >= a->nodes.size()) return -1;
    return a->nodes[static_cast<std::size_t>(nodeRef)].cache_slot_id;
}

// ---- Worldgen-10: Spline support -----------------------------------------

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddFixedFloatSpline(
        JNIEnv*, jclass /*cls*/, jlong handle, jfloat value) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Spline s{};
    s.kind = df::SplineKind::kFixedFloat;
    s.fixed_value = static_cast<float>(value);
    return static_cast<jint>(a->push_spline(s));
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddImplSpline(
        JNIEnv* env, jclass /*cls*/, jlong handle,
        jint locationFunctionNodeRef,
        jfloatArray locations,
        jfloatArray derivatives,
        jintArray   valueSplineRefs) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    if (!locations || !derivatives || !valueSplineRefs) {
        lattice::jni::throw_illegal_arg(env, "lattice spline: null array");
        return -1;
    }
    const jsize n_loc = env->GetArrayLength(locations);
    const jsize n_der = env->GetArrayLength(derivatives);
    const jsize n_val = env->GetArrayLength(valueSplineRefs);
    if (n_loc != n_der || n_loc != n_val) {
        lattice::jni::throw_illegal_arg(env, "lattice spline: array length mismatch");
        return -1;
    }
    if (n_loc <= 0) {
        lattice::jni::throw_illegal_arg(env, "lattice spline: empty breakpoints");
        return -1;
    }

    // Reserve breakpoint storage and copy in. We don't use the
    // critical helpers here because we want a small, well-defined
    // copy out of the JVM array into our arena's vector — this only
    // happens at arena-build time, not on the hot path.
    const int start = a->reserve_spline_breakpoints(static_cast<int>(n_loc));
    df::SplineBreakpoint* bps = a->spline_breakpoints.data() + start;

    {
        lattice::jni::CriticalFloatArray loc_g{env, locations};
        lattice::jni::CriticalFloatArray der_g{env, derivatives};
        lattice::jni::CriticalIntArray   val_g{env, valueSplineRefs};
        if (!loc_g || !der_g || !val_g) {
            lattice::jni::throw_illegal_state(env, "lattice spline: critical lock failed");
            return -1;
        }
        for (jsize i = 0; i < n_loc; ++i) {
            bps[i].location   = loc_g.data()[i];
            bps[i].derivative = der_g.data()[i];
            bps[i].value      = static_cast<df::SplineRef>(val_g.data()[i]);
        }
    }

    df::Spline s{};
    s.kind              = df::SplineKind::kImpl;
    s.location_function = locationFunctionNodeRef;
    s.breakpoints_start = start;
    s.breakpoint_count  = static_cast<int>(n_loc);
    return static_cast<jint>(a->push_spline(s));
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddSpline(
        JNIEnv*, jclass /*cls*/, jlong handle, jint splineRef) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kSpline;
    n.i0   = splineRef;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddFindTopSurface(
        JNIEnv*, jclass /*cls*/, jlong handle,
        jint densityNodeRef, jint upperBoundNodeRef,
        jint lowerBound, jint cellHeight) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kFindTopSurface;
    n.a    = static_cast<df::NodeRef>(densityNodeRef);
    n.b    = static_cast<df::NodeRef>(upperBoundNodeRef);
    n.i0   = lowerBound;
    n.i1   = cellHeight;
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddInterpolatedNoise(
        JNIEnv*, jclass /*cls*/, jlong handle, jlong samplerHandle) {
    auto* a = arena_from(handle);
    if (!a) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kInterpolatedNoise;
    // The sampler is at offset 0 of NativeInterpolatedNoise's Bundle.
    n.interp_noise_ptr = reinterpret_cast<const lattice::world::gen::noise::InterpolatedNoiseSampler*>(samplerHandle);
    return push_node(a, n);
}

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeAddBeardifier(
        JNIEnv*, jclass /*cls*/, jlong handle, jlong beardifierHandle) {
    auto* a = arena_from(handle);
    if (!a || beardifierHandle == 0) return -1;
    df::Node n{};
    n.kind = df::NodeKind::kBeardifier;
    n.beardifier_ptr = reinterpret_cast<const bf::BeardifierData*>(beardifierHandle);
    return push_node(a, n);
}

// ---- Worldgen-13: Interpolator (DensityInterpolator) operations -------

JNIEXPORT jint JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeNumInterpolatorSlots(
        JNIEnv*, jclass /*cls*/, jlong handle) {
    auto* a = arena_from(handle);
    if (!a) return 0;
    return static_cast<jint>(a->num_interpolator_slots);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativePrepareInterpolators(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle,
        jint horizontalCellCount, jint verticalCellCount) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    c->prepare_interpolators(static_cast<int>(horizontalCellCount),
                             static_cast<int>(verticalCellCount));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeStartInterpolation(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::start_interpolation(*c);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeStopInterpolation(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::stop_interpolation(*c);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetStartDensity(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle,
        jint slot, jint cellZ, jint cellY, jdouble value) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::set_start_density(*c, static_cast<int>(slot),
                          static_cast<int>(cellZ),
                          static_cast<int>(cellY),
                          static_cast<double>(value));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetEndDensity(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle,
        jint slot, jint cellZ, jint cellY, jdouble value) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::set_end_density(*c, static_cast<int>(slot),
                        static_cast<int>(cellZ),
                        static_cast<int>(cellY),
                        static_cast<double>(value));
}

/// Bulk fill: write a row of (vCC+1) doubles into either start- or
/// end-density buffer for one (slot, cellZ). Avoids one JNI call per
/// (slot, cellY, cellZ) triple, which is the hot path during chunk
/// fill (typically ~1024 calls per chunk per interpolator otherwise).
JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetDensityRow(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jint slot, jint cellZ, jboolean toEndBuffer,
        jdoubleArray values) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    if (slot < 0 || slot >= static_cast<jint>(c->interpolators.size())) return;
    if (!values) {
        lattice::jni::throw_illegal_arg(env, "lattice df: null density row");
        return;
    }
    auto& it = c->interpolators[static_cast<std::size_t>(slot)];
    auto* dst_buf = (toEndBuffer == JNI_TRUE)
        ? &it.end_density_buffer
        : &it.start_density_buffer;

    const int vCC = c->vertical_cell_count;
    const std::size_t row_size = static_cast<std::size_t>(vCC + 1);
    const std::size_t row_start =
        static_cast<std::size_t>(cellZ) * row_size;
    if (row_start + row_size > dst_buf->size()) {
        lattice::jni::throw_illegal_arg(env, "lattice df: density row out of range");
        return;
    }

    lattice::jni::CriticalDoubleArray src{env, values};
    if (!src) {
        lattice::jni::throw_illegal_state(env, "lattice df: density row pin failed");
        return;
    }
    if (src.size() < row_size) {
        lattice::jni::throw_illegal_arg(env, "lattice df: density row too short");
        return;
    }
    for (std::size_t i = 0; i < row_size; ++i) {
        (*dst_buf)[row_start + i] = src.data()[i];
    }
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetInterpolatorColumn(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jint slot, jobjectArray startSlice, jobjectArray endSlice,
        jint zRows, jint yRows) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    if (slot < 0 || slot >= static_cast<jint>(c->interpolators.size())) return;
    if (!startSlice || !endSlice) {
        lattice::jni::throw_illegal_arg(env, "lattice df: null interpolator slice");
        return;
    }
    if (zRows <= 0 || yRows <= 0) return;
    if (env->GetArrayLength(startSlice) < zRows || env->GetArrayLength(endSlice) < zRows) {
        lattice::jni::throw_illegal_arg(env, "lattice df: interpolator slice z rows too short");
        return;
    }

    auto& it = c->interpolators[static_cast<std::size_t>(slot)];
    const std::size_t required = static_cast<std::size_t>(zRows) * static_cast<std::size_t>(yRows);
    if (it.start_density_buffer.size() < required || it.end_density_buffer.size() < required) {
        lattice::jni::throw_illegal_arg(env, "lattice df: interpolator native buffers too short");
        return;
    }

    for (jint z = 0; z < zRows; ++z) {
        auto* startRow = static_cast<jdoubleArray>(env->GetObjectArrayElement(startSlice, z));
        auto* endRow = static_cast<jdoubleArray>(env->GetObjectArrayElement(endSlice, z));
        if (!startRow || !endRow) {
            if (startRow) env->DeleteLocalRef(startRow);
            if (endRow) env->DeleteLocalRef(endRow);
            lattice::jni::throw_illegal_arg(env, "lattice df: null interpolator slice row");
            return;
        }
        if (env->GetArrayLength(startRow) < yRows || env->GetArrayLength(endRow) < yRows) {
            env->DeleteLocalRef(startRow);
            env->DeleteLocalRef(endRow);
            lattice::jni::throw_illegal_arg(env, "lattice df: interpolator slice y row too short");
            return;
        }

        const std::size_t offset = static_cast<std::size_t>(z) * static_cast<std::size_t>(yRows);
        env->GetDoubleArrayRegion(startRow, 0, yRows, it.start_density_buffer.data() + offset);
        env->GetDoubleArrayRegion(endRow, 0, yRows, it.end_density_buffer.data() + offset);
        env->DeleteLocalRef(startRow);
        env->DeleteLocalRef(endRow);
        if (env->ExceptionCheck()) return;
    }
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetInterpolatorColumnFlat(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jint slot, jdoubleArray startSlice, jdoubleArray endSlice,
        jint zRows, jint yRows) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    if (slot < 0 || slot >= static_cast<jint>(c->interpolators.size())) return;
    if (!startSlice || !endSlice) {
        lattice::jni::throw_illegal_arg(env, "lattice df: null flat interpolator slice");
        return;
    }
    if (zRows <= 0 || yRows <= 0) return;

    auto& it = c->interpolators[static_cast<std::size_t>(slot)];
    const std::size_t required = static_cast<std::size_t>(zRows) * static_cast<std::size_t>(yRows);
    if (it.start_density_buffer.size() < required || it.end_density_buffer.size() < required) {
        lattice::jni::throw_illegal_arg(env, "lattice df: interpolator native buffers too short");
        return;
    }

    lattice::jni::CriticalDoubleArray start{env, startSlice};
    lattice::jni::CriticalDoubleArray end{env, endSlice};
    if (!start || !end) {
        lattice::jni::throw_illegal_state(env, "lattice df: flat interpolator slice pin failed");
        return;
    }
    if (start.size() < required || end.size() < required) {
        lattice::jni::throw_illegal_arg(env, "lattice df: flat interpolator slice too short");
        return;
    }

    std::copy_n(start.data(), required, it.start_density_buffer.data());
    std::copy_n(end.data(), required, it.end_density_buffer.data());
    start.release_ro();
    end.release_ro();
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetInterpolatorColumnsFlat(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jintArray slots, jobjectArray startSlices, jobjectArray endSlices,
        jint zRows, jint yRows) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    if (!slots || !startSlices || !endSlices) {
        lattice::jni::throw_illegal_arg(env, "lattice df: null interpolator column arrays");
        return;
    }
    if (zRows <= 0 || yRows <= 0) return;

    const jsize count = env->GetArrayLength(slots);
    if (env->GetArrayLength(startSlices) < count || env->GetArrayLength(endSlices) < count) {
        lattice::jni::throw_illegal_arg(env, "lattice df: interpolator column array length mismatch");
        return;
    }
    const std::size_t required = static_cast<std::size_t>(zRows) * static_cast<std::size_t>(yRows);

    lattice::jni::CriticalIntArray slot_data{env, slots};
    if (!slot_data) {
        lattice::jni::throw_illegal_state(env, "lattice df: interpolator slots pin failed");
        return;
    }

    for (jsize i = 0; i < count; ++i) {
        const jint slot = slot_data.data()[i];
        if (slot < 0 || slot >= static_cast<jint>(c->interpolators.size())) continue;
        auto* startArray = static_cast<jdoubleArray>(env->GetObjectArrayElement(startSlices, i));
        auto* endArray = static_cast<jdoubleArray>(env->GetObjectArrayElement(endSlices, i));
        if (!startArray || !endArray) {
            if (startArray) env->DeleteLocalRef(startArray);
            if (endArray) env->DeleteLocalRef(endArray);
            lattice::jni::throw_illegal_arg(env, "lattice df: null flat interpolator column");
            return;
        }

        auto& it = c->interpolators[static_cast<std::size_t>(slot)];
        if (it.start_density_buffer.size() < required || it.end_density_buffer.size() < required) {
            env->DeleteLocalRef(startArray);
            env->DeleteLocalRef(endArray);
            lattice::jni::throw_illegal_arg(env, "lattice df: interpolator native buffers too short");
            return;
        }

        lattice::jni::CriticalDoubleArray start{env, startArray};
        lattice::jni::CriticalDoubleArray end{env, endArray};
        if (!start || !end) {
            env->DeleteLocalRef(startArray);
            env->DeleteLocalRef(endArray);
            lattice::jni::throw_illegal_state(env, "lattice df: flat interpolator column pin failed");
            return;
        }
        if (start.size() < required || end.size() < required) {
            env->DeleteLocalRef(startArray);
            env->DeleteLocalRef(endArray);
            lattice::jni::throw_illegal_arg(env, "lattice df: flat interpolator column too short");
            return;
        }

        std::copy_n(start.data(), required, it.start_density_buffer.data());
        std::copy_n(end.data(), required, it.end_density_buffer.data());
        start.release_ro();
        end.release_ro();
        env->DeleteLocalRef(startArray);
        env->DeleteLocalRef(endArray);
        if (env->ExceptionCheck()) return;
    }
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeBindInterpolatorColumnsFlat(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jintArray slots, jobjectArray startSlices, jobjectArray endSlices) {
    auto* cache = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!cache) return;
    if (!slots || !startSlices || !endSlices) {
        lattice::jni::throw_illegal_arg(env, "lattice df: null interpolator binding arrays");
        return;
    }

    const jsize count = env->GetArrayLength(slots);
    if (env->GetArrayLength(startSlices) < count || env->GetArrayLength(endSlices) < count) {
        lattice::jni::throw_illegal_arg(env, "lattice df: interpolator binding length mismatch");
        return;
    }

    lattice::jni::CriticalIntArray slot_data{env, slots};
    if (!slot_data) {
        lattice::jni::throw_illegal_state(env, "lattice df: interpolator binding slots pin failed");
        return;
    }

    BoundInterpolatorColumns next;
    next.slots.reserve(static_cast<std::size_t>(count));
    next.starts.reserve(static_cast<std::size_t>(count));
    next.ends.reserve(static_cast<std::size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto* startArray = static_cast<jdoubleArray>(env->GetObjectArrayElement(startSlices, i));
        auto* endArray = static_cast<jdoubleArray>(env->GetObjectArrayElement(endSlices, i));
        if (!startArray || !endArray) {
            if (startArray) env->DeleteLocalRef(startArray);
            if (endArray) env->DeleteLocalRef(endArray);
            delete_global_refs(env, next);
            lattice::jni::throw_illegal_arg(env, "lattice df: null interpolator binding column");
            return;
        }
        auto* startGlobal = static_cast<jdoubleArray>(env->NewGlobalRef(startArray));
        auto* endGlobal = static_cast<jdoubleArray>(env->NewGlobalRef(endArray));
        env->DeleteLocalRef(startArray);
        env->DeleteLocalRef(endArray);
        if (!startGlobal || !endGlobal) {
            if (startGlobal) env->DeleteGlobalRef(startGlobal);
            if (endGlobal) env->DeleteGlobalRef(endGlobal);
            delete_global_refs(env, next);
            lattice::jni::throw_oom(env, "lattice density: interpolator column global ref");
            return;
        }
        next.slots.push_back(slot_data.data()[i]);
        next.starts.push_back(startGlobal);
        next.ends.push_back(endGlobal);
    }

    std::lock_guard<std::mutex> lock(g_bindings_mutex);
    auto& current = g_interpolator_bindings[cache];
    delete_global_refs(env, current);
    current = std::move(next);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSyncBoundInterpolatorColumnsFlat(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jint zRows, jint yRows) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    if (zRows <= 0 || yRows <= 0) return;

    std::lock_guard<std::mutex> lock(g_bindings_mutex);
    auto found = g_interpolator_bindings.find(c);
    if (found == g_interpolator_bindings.end()) return;
    const BoundInterpolatorColumns& binding = found->second;
    const std::size_t required = static_cast<std::size_t>(zRows) * static_cast<std::size_t>(yRows);
    for (std::size_t i = 0; i < binding.slots.size(); ++i) {
        const jint slot = binding.slots[i];
        if (slot < 0 || slot >= static_cast<jint>(c->interpolators.size())) continue;
        auto& it = c->interpolators[static_cast<std::size_t>(slot)];
        if (it.start_density_buffer.size() < required || it.end_density_buffer.size() < required) {
            lattice::jni::throw_illegal_arg(env, "lattice df: bound interpolator native buffers too short");
            return;
        }
        lattice::jni::CriticalDoubleArray start{env, binding.starts[i]};
        lattice::jni::CriticalDoubleArray end{env, binding.ends[i]};
        if (!start || !end) {
            lattice::jni::throw_illegal_state(env, "lattice df: bound interpolator column pin failed");
            return;
        }
        if (start.size() < required || end.size() < required) {
            lattice::jni::throw_illegal_arg(env, "lattice df: bound interpolator column too short");
            return;
        }
        std::copy_n(start.data(), required, it.start_density_buffer.data());
        std::copy_n(end.data(), required, it.end_density_buffer.data());
        start.release_ro();
        end.release_ro();
    }
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSetInterpolatorColumnPacked(
        JNIEnv* env, jclass /*cls*/, jlong cacheHandle,
        jint slot, jdoubleArray packedSlices,
        jint zRows, jint yRows) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    if (slot < 0 || slot >= static_cast<jint>(c->interpolators.size())) return;
    if (!packedSlices) {
        lattice::jni::throw_illegal_arg(env, "lattice df: null packed interpolator slice");
        return;
    }
    if (zRows <= 0 || yRows <= 0) return;

    auto& it = c->interpolators[static_cast<std::size_t>(slot)];
    const std::size_t required = static_cast<std::size_t>(zRows) * static_cast<std::size_t>(yRows);
    if (it.start_density_buffer.size() < required || it.end_density_buffer.size() < required) {
        lattice::jni::throw_illegal_arg(env, "lattice df: interpolator native buffers too short");
        return;
    }

    lattice::jni::CriticalDoubleArray packed{env, packedSlices};
    if (!packed) {
        lattice::jni::throw_illegal_state(env, "lattice df: packed interpolator slice pin failed");
        return;
    }
    if (packed.size() < required * 2) {
        lattice::jni::throw_illegal_arg(env, "lattice df: packed interpolator slice too short");
        return;
    }

    const double* data = packed.data();
    std::copy_n(data, required, it.start_density_buffer.data());
    std::copy_n(data + required, required, it.end_density_buffer.data());
    packed.release_ro();
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeSwapBuffers(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::swap_buffers(*c);
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeOnSampledCellCorners(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle, jint cellY, jint cellZ) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::on_sampled_cell_corners(*c, static_cast<int>(cellY),
                                    static_cast<int>(cellZ));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeInterpolateY(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle, jdouble deltaY) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::interpolate_y(*c, static_cast<double>(deltaY));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeInterpolateX(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle, jdouble deltaX) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::interpolate_x(*c, static_cast<double>(deltaX));
}

JNIEXPORT void JNICALL
Java_com_latticemc_lattice_nativelib_NativeDensityFunction_nativeInterpolateZ(
        JNIEnv*, jclass /*cls*/, jlong cacheHandle, jdouble deltaZ) {
    auto* c = reinterpret_cast<df::CacheState*>(cacheHandle);
    if (!c) return;
    df::interpolate_z(*c, static_cast<double>(deltaZ));
}

} // extern "C"
