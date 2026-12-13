// AVX2 specialisation of the swept-AABB clamp. Processes 4 obstacles per
// iteration using `__m256d` lanes; reduces via min/max at the end.
//
// We re-use the scalar branch-and-test logic for adjust_movement: the
// per-axis loop is short (3 iterations) and is dominated by the inner
// calc_max_offset_avx2 SIMD batch. Fixed-direction min/max reduction is valid
// only while the result retains its initial sign. Zero or a sign change
// requires replay in obstacle order to preserve scalar clamping semantics.

#include "world/entity/collision_sweep.hpp"

#if defined(_MSC_VER)
#  include <intrin.h>
#else
#  include <immintrin.h>
#endif

#include <cmath>

namespace lattice::world::entity {

namespace {

// Lane-wise mask for the overlap test on a single cross axis.
// Returns a __m256d with -1 in lanes where the moving box overlaps the
// obstacle's interval (with epsilon tolerance), 0 otherwise.
// Preserve the scalar skip comparisons, including unordered differences.
inline __m256d overlap_mask(__m256d m_min, __m256d m_max,
                            __m256d o_min, __m256d o_max) noexcept {
    const __m256d eps = _mm256_set1_pd(kCollisionEpsilon);
    const __m256d first = _mm256_cmp_pd(_mm256_sub_pd(m_min, o_max),
        _mm256_set1_pd(-kCollisionEpsilon), _CMP_GE_OQ);
    const __m256d second = _mm256_cmp_pd(_mm256_sub_pd(m_max, o_min), eps, _CMP_LE_OQ);
    return _mm256_andnot_pd(_mm256_or_pd(first, second),
        _mm256_castsi256_pd(_mm256_set1_epi64x(-1)));
}

template <bool SoA, bool HardwareGather>
inline __m256d load4(const double* obstacles, std::size_t base,
                     int element_offset, std::size_t count) noexcept {
    if constexpr (SoA) {
        return _mm256_loadu_pd(obstacles + static_cast<std::size_t>(element_offset) * count + base);
    } else if constexpr (HardwareGather) {
        const __m128i offsets = _mm_setr_epi32(0, 6, 12, 18);
        return _mm256_i32gather_pd(obstacles + base * kCollisionAabbStride + element_offset,
                                   offsets, sizeof(double));
    } else {
        return _mm256_setr_pd(
            obstacles[(base + 0) * kCollisionAabbStride + element_offset],
            obstacles[(base + 1) * kCollisionAabbStride + element_offset],
            obstacles[(base + 2) * kCollisionAabbStride + element_offset],
            obstacles[(base + 3) * kCollisionAabbStride + element_offset]);
    }
}

template <bool SoA>
inline double obstacle_value(const double* obstacles, std::size_t index,
                             int field, std::size_t count) noexcept {
    if constexpr (SoA) return obstacles[static_cast<std::size_t>(field) * count + index];
    return obstacles[index * kCollisionAabbStride + field];
}

template <bool SoA>
inline double clamp_axis_obstacle_scalar(int axis, const double* m,
                                         double desired, const double* obstacles,
                                         std::size_t index, std::size_t count) noexcept {
    const int a1 = (axis + 1) % 3;
    const int a2 = (axis + 2) % 3;
    if (m[a1] - obstacle_value<SoA>(obstacles, index, a1 + 3, count) >= -kCollisionEpsilon
        || m[a1 + 3] - obstacle_value<SoA>(obstacles, index, a1, count) <= kCollisionEpsilon) return desired;
    if (m[a2] - obstacle_value<SoA>(obstacles, index, a2 + 3, count) >= -kCollisionEpsilon
        || m[a2 + 3] - obstacle_value<SoA>(obstacles, index, a2, count) <= kCollisionEpsilon) return desired;
    const double m_min = m[axis];
    const double m_max = m[axis + 3];
    const double o_min = obstacle_value<SoA>(obstacles, index, axis, count);
    const double o_max = obstacle_value<SoA>(obstacles, index, axis + 3, count);
    if (desired > 0.0) {
        const double max_move = o_min - m_max;
        if (max_move < -kCollisionEpsilon) return desired;
        if (max_move < desired) return max_move;
    } else if (desired < 0.0) {
        const double max_move = o_max - m_min;
        if (max_move > kCollisionEpsilon) return desired;
        if (max_move > desired) return max_move;
    }
    return desired;
}

} // namespace

template <bool SoA, bool HardwareGather>
double calc_max_offset_avx2_impl(int axis, const double* moving,
                                 double desired, const double* obstacles,
                                 std::size_t obstacle_count) noexcept {
    if (!moving || axis < 0 || axis > 2 || !obstacles || obstacle_count == 0) return desired;
    if (desired == 0.0) return 0.0;
    if (std::isnan(desired)) return desired;

    const int a1 = (axis + 1) % 3;
    const int a2 = (axis + 2) % 3;

    // Broadcast the moving box's relevant components.
    const __m256d m_min_a  = _mm256_set1_pd(moving[axis]);
    const __m256d m_max_a  = _mm256_set1_pd(moving[axis + 3]);
    const __m256d m_min_b1 = _mm256_set1_pd(moving[a1]);
    const __m256d m_max_b1 = _mm256_set1_pd(moving[a1 + 3]);
    const __m256d m_min_b2 = _mm256_set1_pd(moving[a2]);
    const __m256d m_max_b2 = _mm256_set1_pd(moving[a2 + 3]);

    const bool moving_positive = desired > 0.0;
    __m256d acc = _mm256_set1_pd(desired);
    const std::size_t full = obstacle_count / 4;

    for (std::size_t i = 0; i < full; ++i) {
        const std::size_t base = i * 4;
        const __m256d o_min_a  = load4<SoA, HardwareGather>(obstacles, base, axis, obstacle_count);
        const __m256d o_max_a  = load4<SoA, HardwareGather>(obstacles, base, axis + 3, obstacle_count);
        const __m256d o_min_b1 = load4<SoA, HardwareGather>(obstacles, base, a1, obstacle_count);
        const __m256d o_max_b1 = load4<SoA, HardwareGather>(obstacles, base, a1 + 3, obstacle_count);
        const __m256d o_min_b2 = load4<SoA, HardwareGather>(obstacles, base, a2, obstacle_count);
        const __m256d o_max_b2 = load4<SoA, HardwareGather>(obstacles, base, a2 + 3, obstacle_count);

        const __m256d ov1 = overlap_mask(m_min_b1, m_max_b1, o_min_b1, o_max_b1);
        const __m256d ov2 = overlap_mask(m_min_b2, m_max_b2, o_min_b2, o_max_b2);
        const __m256d ovAll = _mm256_and_pd(ov1, ov2);

        if (moving_positive) {
            // Candidate clamp = o_min_a - m_max_a, but only valid when
            // gap >= -epsilon (obstacle not too far penetrated) AND ovAll.
            const __m256d gap    = _mm256_sub_pd(o_min_a, m_max_a);
            const __m256d negeps = _mm256_set1_pd(-kCollisionEpsilon);
            const __m256d valid  = _mm256_and_pd(ovAll,
                _mm256_cmp_pd(gap, negeps, _CMP_GE_OQ));
            // For invalid lanes, replace with `desired` so the min is unchanged.
            const __m256d candidate = _mm256_blendv_pd(_mm256_set1_pd(desired), gap, valid);
            acc = _mm256_min_pd(acc, candidate);
        } else {
            // gap = o_max_a - m_min_a; valid when gap <= epsilon.
            const __m256d gap  = _mm256_sub_pd(o_max_a, m_min_a);
            const __m256d eps  = _mm256_set1_pd(kCollisionEpsilon);
            const __m256d valid = _mm256_and_pd(ovAll,
                _mm256_cmp_pd(gap, eps, _CMP_LE_OQ));
            // For negative direction we want max, since gap is negative.
            const __m256d candidate = _mm256_blendv_pd(_mm256_set1_pd(desired), gap, valid);
            acc = _mm256_max_pd(acc, candidate);
        }
    }

    // Horizontal reduce.
    alignas(32) double lanes[4];
    _mm256_store_pd(lanes, acc);
    double r;
    if (moving_positive) {
        r = lanes[0];
        if (lanes[1] < r) r = lanes[1];
        if (lanes[2] < r) r = lanes[2];
        if (lanes[3] < r) r = lanes[3];
    } else {
        r = lanes[0];
        if (lanes[1] > r) r = lanes[1];
        if (lanes[2] > r) r = lanes[2];
        if (lanes[3] > r) r = lanes[3];
    }

    // Touching zero or changing direction makes later clamps order-dependent.
    if (moving_positive ? r <= 0.0 : r >= 0.0) {
        r = desired;
        for (std::size_t i = 0; i < obstacle_count; ++i) {
            r = clamp_axis_obstacle_scalar<SoA>(axis, moving, r, obstacles, i, obstacle_count);
            if (r == 0.0) break;
        }
        return r;
    }

    // Scalar tail.
    for (std::size_t i = full * 4; i < obstacle_count; ++i) {
        r = clamp_axis_obstacle_scalar<SoA>(axis, moving, r, obstacles, i, obstacle_count);
        if (r == 0.0) break;
    }
    return r;
}

template <bool SoA, bool HardwareGather>
void adjust_movement_avx2_impl(const double* moving, double* out_movement,
                               const double* obstacles, std::size_t obstacle_count,
                               bool yzx_order) noexcept {
    if (!moving || !out_movement) return;
    if (!obstacles || obstacle_count == 0) return;

    double mv[6];
    for (int k = 0; k < 6; ++k) mv[k] = moving[k];

    constexpr int yxz[3] = {1, 0, 2};
    constexpr int yzx[3] = {1, 2, 0};
    const int* axis_order = yzx_order ? yzx : yxz;
    for (int idx = 0; idx < 3; ++idx) {
        const int axis = axis_order[idx];
        const double dv = calc_max_offset_avx2_impl<SoA, HardwareGather>(
            axis, mv, out_movement[axis], obstacles, obstacle_count);
        out_movement[axis] = dv;
        if (dv != 0.0) {
            mv[axis]     += dv;
            mv[axis + 3] += dv;
        }
    }
}

double calc_max_offset_avx2(int axis, const double* moving, double desired,
                            const double* obstacles, std::size_t obstacle_count) noexcept {
    return calc_max_offset_avx2_impl<false, false>(axis, moving, desired, obstacles, obstacle_count);
}

void adjust_movement_avx2(const double* moving, double* out_movement,
                          const double* obstacles, std::size_t obstacle_count) noexcept {
    adjust_movement_avx2_impl<false, false>(moving, out_movement, obstacles, obstacle_count, false);
}

void adjust_movement_soa_avx2(const double* moving, double* out_movement,
                              const double* obstacles, std::size_t obstacle_count,
                              bool yzx_order) noexcept {
    adjust_movement_avx2_impl<true, false>(moving, out_movement, obstacles, obstacle_count, yzx_order);
}

void adjust_movement_gather_avx2(const double* moving, double* out_movement,
                                 const double* obstacles, std::size_t obstacle_count,
                                 bool yzx_order) noexcept {
    adjust_movement_avx2_impl<false, true>(moving, out_movement, obstacles, obstacle_count, yzx_order);
}

} // namespace lattice::world::entity
