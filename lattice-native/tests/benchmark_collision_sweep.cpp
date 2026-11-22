#include "world/entity/collision_sweep.hpp"

#include <algorithm>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

#if defined(_MSC_VER)
#  include <intrin.h>
#else
#  include <immintrin.h>
#endif

namespace ent = lattice::world::entity;
using Clock = std::chrono::steady_clock;

namespace {

volatile double sink = 0.0;

double clamp_axis_soa(int axis, const double* moving, double desired,
                      const double* soa, std::size_t count) noexcept {
    const int a1 = (axis + 1) % 3;
    const int a2 = (axis + 2) % 3;
    const double* min_a = soa + axis * count;
    const double* min_b1 = soa + a1 * count;
    const double* min_b2 = soa + a2 * count;
    const double* max_a = soa + (axis + 3) * count;
    const double* max_b1 = soa + (a1 + 3) * count;
    const double* max_b2 = soa + (a2 + 3) * count;

    for (std::size_t i = 0; i < count; ++i) {
        if (moving[a1] - max_b1[i] >= -ent::kCollisionEpsilon
                || moving[a1 + 3] - min_b1[i] <= ent::kCollisionEpsilon
                || moving[a2] - max_b2[i] >= -ent::kCollisionEpsilon
                || moving[a2 + 3] - min_b2[i] <= ent::kCollisionEpsilon) {
            continue;
        }
        if (desired > 0.0) {
            const double gap = min_a[i] - moving[axis + 3];
            if (gap >= -ent::kCollisionEpsilon && gap < desired) desired = gap;
        } else if (desired < 0.0) {
            const double gap = max_a[i] - moving[axis];
            if (gap <= ent::kCollisionEpsilon && gap > desired) desired = gap;
        }
        if (desired == 0.0) break;
    }
    return desired;
}

double clamp_axis_soa_avx2(int axis, const double* moving, double desired,
                           const double* soa, std::size_t count) noexcept {
    const int a1 = (axis + 1) % 3;
    const int a2 = (axis + 2) % 3;
    const double* min_a = soa + axis * count;
    const double* min_b1 = soa + a1 * count;
    const double* min_b2 = soa + a2 * count;
    const double* max_a = soa + (axis + 3) * count;
    const double* max_b1 = soa + (a1 + 3) * count;
    const double* max_b2 = soa + (a2 + 3) * count;
    const __m256d epsilon = _mm256_set1_pd(ent::kCollisionEpsilon);
    const __m256d m_min_b1 = _mm256_set1_pd(moving[a1]);
    const __m256d m_max_b1 = _mm256_set1_pd(moving[a1 + 3]);
    const __m256d m_min_b2 = _mm256_set1_pd(moving[a2]);
    const __m256d m_max_b2 = _mm256_set1_pd(moving[a2 + 3]);
    const __m256d m_min_a = _mm256_set1_pd(moving[axis]);
    const __m256d m_max_a = _mm256_set1_pd(moving[axis + 3]);
    const bool positive = desired > 0.0;
    __m256d acc = _mm256_set1_pd(desired);
    const std::size_t full = count / 4;

    for (std::size_t i = 0; i < full; ++i) {
        const std::size_t base = i * 4;
        const __m256d overlap_b1 = _mm256_and_pd(
            _mm256_cmp_pd(_mm256_sub_pd(m_max_b1, _mm256_loadu_pd(min_b1 + base)),
                          epsilon, _CMP_GT_OQ),
            _mm256_cmp_pd(_mm256_sub_pd(_mm256_loadu_pd(max_b1 + base), m_min_b1),
                          epsilon, _CMP_GT_OQ));
        const __m256d overlap_b2 = _mm256_and_pd(
            _mm256_cmp_pd(_mm256_sub_pd(m_max_b2, _mm256_loadu_pd(min_b2 + base)),
                          epsilon, _CMP_GT_OQ),
            _mm256_cmp_pd(_mm256_sub_pd(_mm256_loadu_pd(max_b2 + base), m_min_b2),
                          epsilon, _CMP_GT_OQ));
        const __m256d overlap = _mm256_and_pd(overlap_b1, overlap_b2);
        if (positive) {
            const __m256d gap = _mm256_sub_pd(_mm256_loadu_pd(min_a + base), m_max_a);
            const __m256d valid = _mm256_and_pd(
                overlap, _mm256_cmp_pd(gap, _mm256_set1_pd(-ent::kCollisionEpsilon), _CMP_GE_OQ));
            acc = _mm256_min_pd(acc, _mm256_blendv_pd(_mm256_set1_pd(desired), gap, valid));
        } else if (desired < 0.0) {
            const __m256d gap = _mm256_sub_pd(_mm256_loadu_pd(max_a + base), m_min_a);
            const __m256d valid = _mm256_and_pd(
                overlap, _mm256_cmp_pd(gap, epsilon, _CMP_LE_OQ));
            acc = _mm256_max_pd(acc, _mm256_blendv_pd(_mm256_set1_pd(desired), gap, valid));
        }
    }

    alignas(32) double lanes[4];
    _mm256_store_pd(lanes, acc);
    double result = lanes[0];
    for (int lane = 1; lane < 4; ++lane) {
        if (positive ? lanes[lane] < result : lanes[lane] > result) result = lanes[lane];
    }
    for (std::size_t i = full * 4; i < count; ++i) {
        if (moving[a1] - max_b1[i] >= -ent::kCollisionEpsilon
                || moving[a1 + 3] - min_b1[i] <= ent::kCollisionEpsilon
                || moving[a2] - max_b2[i] >= -ent::kCollisionEpsilon
                || moving[a2 + 3] - min_b2[i] <= ent::kCollisionEpsilon) {
            continue;
        }
        if (result > 0.0) {
            const double gap = min_a[i] - moving[axis + 3];
            if (gap >= -ent::kCollisionEpsilon && gap < result) result = gap;
        } else if (result < 0.0) {
            const double gap = max_a[i] - moving[axis];
            if (gap <= ent::kCollisionEpsilon && gap > result) result = gap;
        }
    }
    return result;
}

void pack_soa(const std::vector<double>& aos, std::size_t count, double* soa) {
    for (std::size_t component = 0; component < ent::kCollisionAabbStride; ++component) {
        for (std::size_t i = 0; i < count; ++i) {
            soa[component * count + i] = aos[i * ent::kCollisionAabbStride + component];
        }
    }
}

template <typename Fn>
double time_ns(Fn&& fn, int iterations) {
    const auto start = Clock::now();
    double total = 0.0;
    for (int i = 0; i < iterations; ++i) total += fn(i);
    sink = total;
    return std::chrono::duration<double, std::nano>(Clock::now() - start).count() / iterations;
}

double median(std::vector<double>& samples) {
    std::sort(samples.begin(), samples.end());
    return samples[samples.size() / 2];
}

void run_case(std::size_t count, int axis, double desired) {
    std::vector<double> obstacles(count * ent::kCollisionAabbStride);
    std::vector<double> soa(obstacles.size());
    std::vector<double> packed(obstacles.size());
    const double moving[6] = {-0.3, -0.5, -0.3, 0.3, 0.5, 0.3};
    std::mt19937_64 rng(0xAABB5EEDULL + count * 31 + axis * 7 + (desired > 0.0));
    std::uniform_real_distribution<double> center(-1.5, 1.5);
    std::uniform_real_distribution<double> extent(0.05, 0.45);
    for (std::size_t i = 0; i < count; ++i) {
        const std::size_t base = i * ent::kCollisionAabbStride;
        for (int a = 0; a < 3; ++a) {
            const double c = center(rng);
            const double r = extent(rng);
            obstacles[base + a] = c - r;
            obstacles[base + a + 3] = c + r;
        }
    }
    pack_soa(obstacles, count, soa.data());

    const double expected = ent::calc_max_offset_scalar(axis, moving, desired, obstacles.data(), count);
    const double actual_avx2 = ent::calc_max_offset_avx2(axis, moving, desired, obstacles.data(), count);
    const double actual_soa = clamp_axis_soa(axis, moving, desired, soa.data(), count);
    const double actual_soa_avx2 = clamp_axis_soa_avx2(axis, moving, desired, soa.data(), count);
    if (expected != actual_avx2 || expected != actual_soa || expected != actual_soa_avx2) {
        std::fprintf(stderr, "parity failed: obstacles=%zu axis=%d desired=%.3f scalar=%.17g avx2=%.17g soa=%.17g soa_avx2=%.17g\n",
                     count, axis, desired, expected, actual_avx2, actual_soa, actual_soa_avx2);
        std::exit(2);
    }

    const auto scalar_aos = [&](int i) {
        const double value = desired + ((i & 1) ? 0.001 : -0.001);
        return ent::calc_max_offset_scalar(axis, moving, value, obstacles.data(), count);
    };
    const auto avx2_aos = [&](int i) {
        const double value = desired + ((i & 1) ? 0.001 : -0.001);
        return ent::calc_max_offset_avx2(axis, moving, value, obstacles.data(), count);
    };
    const auto scalar_soa = [&](int i) {
        const double value = desired + ((i & 1) ? 0.001 : -0.001);
        return clamp_axis_soa(axis, moving, value, soa.data(), count);
    };
    const auto avx2_soa = [&](int i) {
        const double value = desired + ((i & 1) ? 0.001 : -0.001);
        return clamp_axis_soa_avx2(axis, moving, value, soa.data(), count);
    };
    const auto pack_and_scan = [&](int i) {
        pack_soa(obstacles, count, packed.data());
        const double value = desired + ((i & 1) ? 0.001 : -0.001);
        return clamp_axis_soa_avx2(axis, moving, value, packed.data(), count);
    };

    int iterations = 1;
    while (iterations < 1'000'000 && time_ns(avx2_aos, iterations) * iterations < 1'000'000.0) {
        iterations *= 2;
    }
    std::vector<double> samples[5];
    for (auto& sample : samples) sample.reserve(15);
    for (int warmup = 0; warmup < 3; ++warmup) {
        (void)time_ns(scalar_aos, iterations);
        (void)time_ns(avx2_aos, iterations);
        (void)time_ns(scalar_soa, iterations);
        (void)time_ns(avx2_soa, iterations);
        (void)time_ns(pack_and_scan, iterations);
    }
    for (int round = 0; round < 15; ++round) {
        for (int offset = 0; offset < 5; ++offset) {
            const int method = (round + offset) % 5;
            switch (method) {
                case 0: samples[method].push_back(time_ns(scalar_aos, iterations)); break;
                case 1: samples[method].push_back(time_ns(avx2_aos, iterations)); break;
                case 2: samples[method].push_back(time_ns(scalar_soa, iterations)); break;
                case 3: samples[method].push_back(time_ns(avx2_soa, iterations)); break;
                default: samples[method].push_back(time_ns(pack_and_scan, iterations)); break;
            }
        }
    }
    const double results[] = {
        median(samples[0]), median(samples[1]), median(samples[2]),
        median(samples[3]), median(samples[4]),
    };
    std::printf("SWEEP,%zu,%d,%.2f,%d,%.2f,%.2f,%.2f,%.2f,%.2f\n",
                count, axis, desired, iterations, results[0], results[1],
                results[2], results[3], results[4]);
}

} // namespace

int main() {
#if !defined(LATTICE_BENCHMARK_HAS_AVX2)
    std::fprintf(stderr, "This benchmark requires an x86 build with AVX2 enabled.\n");
    return 2;
#else
    std::puts("case,obstacles,axis,desired,iterations,scalar_aos_ns,avx2_aos_ns,scalar_soa_cached_ns,avx2_soa_cached_ns,pack_plus_avx2_ns");
    for (const std::size_t count : {8, 16, 32, 64, 128, 256}) {
        for (int axis = 0; axis < 3; ++axis) {
            run_case(count, axis, 1.0);
            run_case(count, axis, -1.0);
        }
    }
    return 0;
#endif
}
