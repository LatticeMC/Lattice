#include "world/entity/aabb_query.hpp"

#include <algorithm>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

namespace ent = lattice::world::entity;
using Clock = std::chrono::steady_clock;

namespace {

volatile std::uint64_t sink = 0;

struct Case {
    std::size_t entity_count;
    std::size_t query_count;
    double query_half_extent;
};

std::vector<std::uint64_t> scan_scalar_aos(const Case& c,
                                           const std::vector<double>& queries,
                                           const std::vector<double>& entities) {
    std::vector<std::uint64_t> result(ent::aabb_row_longs(c.entity_count) * c.query_count);
    ent::aabb_scan_scalar(queries.data(), c.query_count, entities.data(), c.entity_count, result.data());
    return result;
}

std::vector<std::uint64_t> scan_avx2_aos(const Case& c,
                                         const std::vector<double>& queries,
                                         const std::vector<double>& entities) {
    std::vector<std::uint64_t> result(ent::aabb_row_longs(c.entity_count) * c.query_count);
    ent::aabb_scan_avx2(queries.data(), c.query_count, entities.data(), c.entity_count, result.data());
    return result;
}

std::vector<std::uint64_t> scan_avx2_soa(const Case& c,
                                         const std::vector<double>& queries,
                                         const std::vector<double>& soa) {
    std::vector<std::uint64_t> result(ent::aabb_row_longs(c.entity_count) * c.query_count);
    ent::aabb_scan_soa_avx2(queries.data(), c.query_count, soa.data(), c.entity_count,
                            c.entity_count, result.data());
    return result;
}

std::vector<std::uint64_t> scan_scalar_soa(const Case& c,
                                           const std::vector<double>& queries,
                                           const std::vector<double>& soa) {
    std::vector<std::uint64_t> result(ent::aabb_row_longs(c.entity_count) * c.query_count);
    ent::aabb_scan_soa_scalar(queries.data(), c.query_count, soa.data(), c.entity_count,
                              c.entity_count, result.data());
    return result;
}

void pack_soa(const std::vector<double>& aos, std::size_t count, double* soa) {
    for (std::size_t component = 0; component < ent::kAabbStride; ++component) {
        double* plane = soa + component * count;
        for (std::size_t entity = 0; entity < count; ++entity) {
            plane[entity] = aos[entity * ent::kAabbStride + component];
        }
    }
}

std::uint64_t checksum(const std::vector<std::uint64_t>& values) {
    std::uint64_t sum = 0;
    for (const std::uint64_t value : values) {
        sum = (sum * 0x9E3779B185EBCA87ULL) ^ value;
    }
    return sum;
}

template <typename Fn>
double time_ns(Fn&& fn, int iterations) {
    const auto start = Clock::now();
    for (int i = 0; i < iterations; ++i) {
        fn();
    }
    const auto elapsed = std::chrono::duration<double, std::nano>(Clock::now() - start).count();
    return elapsed / iterations;
}

void run_case(const Case& c) {
    std::vector<double> entities(c.entity_count * ent::kAabbStride);
    for (std::size_t i = 0; i < c.entity_count; ++i) {
        const double x = static_cast<double>(i % 16) * 1.25;
        const double y = static_cast<double>((i / 16) % 4) * 1.25;
        const double z = static_cast<double>(i / 64) * 1.25;
        const std::size_t base = i * ent::kAabbStride;
        entities[base + 0] = x - 0.25;
        entities[base + 1] = y - 0.25;
        entities[base + 2] = z - 0.25;
        entities[base + 3] = x + 0.25;
        entities[base + 4] = y + 0.25;
        entities[base + 5] = z + 0.25;
    }

    std::vector<double> queries(c.query_count * ent::kAabbStride);
    for (std::size_t i = 0; i < c.query_count; ++i) {
        const double center_x = static_cast<double>(i % 4) * 3.0;
        const double center_y = static_cast<double>((i / 4) % 4) * 2.5;
        const double center_z = 0.0;
        const std::size_t base = i * ent::kAabbStride;
        queries[base + 0] = center_x - c.query_half_extent;
        queries[base + 1] = center_y - c.query_half_extent;
        queries[base + 2] = center_z - c.query_half_extent;
        queries[base + 3] = center_x + c.query_half_extent;
        queries[base + 4] = center_y + c.query_half_extent;
        queries[base + 5] = center_z + c.query_half_extent;
    }

    std::vector<double> soa(entities.size());
    pack_soa(entities, c.entity_count, soa.data());
    const auto expected = scan_scalar_aos(c, queries, entities);
    const auto avx2_aos = scan_avx2_aos(c, queries, entities);
    const auto scalar_soa = scan_scalar_soa(c, queries, soa);
    const auto avx2_soa = scan_avx2_soa(c, queries, soa);
    if (expected != avx2_aos || expected != scalar_soa || expected != avx2_soa) {
        std::fprintf(stderr, "parity failed: n=%zu q=%zu extent=%.2f\n",
                     c.entity_count, c.query_count, c.query_half_extent);
        std::exit(2);
    }

    std::vector<double> packed(entities.size());
    std::vector<std::uint64_t> output(expected.size());
    const auto scalar = [&] {
        ent::aabb_scan_scalar(queries.data(), c.query_count, entities.data(),
                              c.entity_count, output.data());
    };
    const auto simd_aos = [&] {
        ent::aabb_scan_avx2(queries.data(), c.query_count, entities.data(),
                            c.entity_count, output.data());
    };
    const auto simd_soa_cached = [&] {
        ent::aabb_scan_soa_avx2(queries.data(), c.query_count, soa.data(),
                                c.entity_count, c.entity_count, output.data());
    };
    const auto scalar_soa_cached = [&] {
        ent::aabb_scan_soa_scalar(queries.data(), c.query_count, soa.data(),
                                  c.entity_count, c.entity_count, output.data());
    };
    const auto pack_and_scan = [&] {
        pack_soa(entities, c.entity_count, packed.data());
        ent::aabb_scan_soa_avx2(queries.data(), c.query_count, packed.data(),
                                c.entity_count, c.entity_count, output.data());
    };

    int iterations = 1;
    while (iterations < 1'000'000 && time_ns(simd_soa_cached, iterations) * iterations < 2'000'000.0) {
        iterations *= 2;
    }
    for (int i = 0; i < 4; ++i) {
        (void)time_ns(scalar, iterations);
        (void)time_ns(simd_aos, iterations);
        (void)time_ns(scalar_soa_cached, iterations);
        (void)time_ns(simd_soa_cached, iterations);
        (void)time_ns(pack_and_scan, iterations);
    }

    std::vector<double> scalar_samples, avx2_aos_samples, scalar_soa_samples, avx2_soa_samples, pack_scan_samples;
    scalar_samples.reserve(21);
    avx2_aos_samples.reserve(21);
    scalar_soa_samples.reserve(21);
    avx2_soa_samples.reserve(21);
    pack_scan_samples.reserve(21);
    for (int i = 0; i < 21; ++i) {
        if (i % 2 == 0) {
            scalar_samples.push_back(time_ns(scalar, iterations));
            avx2_aos_samples.push_back(time_ns(simd_aos, iterations));
            scalar_soa_samples.push_back(time_ns(scalar_soa_cached, iterations));
            avx2_soa_samples.push_back(time_ns(simd_soa_cached, iterations));
            pack_scan_samples.push_back(time_ns(pack_and_scan, iterations));
        } else {
            pack_scan_samples.push_back(time_ns(pack_and_scan, iterations));
            avx2_soa_samples.push_back(time_ns(simd_soa_cached, iterations));
            scalar_soa_samples.push_back(time_ns(scalar_soa_cached, iterations));
            avx2_aos_samples.push_back(time_ns(simd_aos, iterations));
            scalar_samples.push_back(time_ns(scalar, iterations));
        }
    }
    const auto median = [](std::vector<double>& samples) {
        std::sort(samples.begin(), samples.end());
        return samples[samples.size() / 2];
    };
    const double scalar_ns = median(scalar_samples);
    const double avx2_aos_ns = median(avx2_aos_samples);
    const double scalar_soa_ns = median(scalar_soa_samples);
    const double avx2_soa_ns = median(avx2_soa_samples);
    const double pack_scan_ns = median(pack_scan_samples);
    const auto expected_checksum = checksum(expected);
    scalar();
    if (checksum(output) != expected_checksum) {
        std::fprintf(stderr, "timed output checksum mismatch: scalar AoS\n");
        std::exit(2);
    }
    simd_aos();
    if (checksum(output) != expected_checksum) {
        std::fprintf(stderr, "timed output checksum mismatch: AVX2 AoS\n");
        std::exit(2);
    }
    scalar_soa_cached();
    if (checksum(output) != expected_checksum) {
        std::fprintf(stderr, "timed output checksum mismatch: scalar SoA\n");
        std::exit(2);
    }
    simd_soa_cached();
    if (checksum(output) != expected_checksum) {
        std::fprintf(stderr, "timed output checksum mismatch: AVX2 SoA\n");
        std::exit(2);
    }
    pack_and_scan();
    if (checksum(output) != expected_checksum) {
        std::fprintf(stderr, "timed output checksum mismatch\n");
        std::exit(2);
    }
    sink = expected_checksum;

    std::printf("AABB,%zu,%zu,%.2f,%d,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f\n",
                c.entity_count, c.query_count, c.query_half_extent, iterations,
                scalar_ns, avx2_aos_ns, scalar_soa_ns, avx2_soa_ns, pack_scan_ns,
                scalar_ns / avx2_soa_ns, scalar_soa_ns / avx2_soa_ns);
}

} // namespace

int main() {
#if !defined(LATTICE_BENCHMARK_HAS_AVX2)
    std::fprintf(stderr, "This benchmark requires an x86 build with AVX2 enabled.\n");
    return 2;
#else
    std::puts("case,entities,queries,query_half_extent,iterations,scalar_aos_ns,avx2_aos_ns,scalar_soa_cached_ns,avx2_soa_cached_ns,avx2_pack_plus_scan_ns,scalar_aos_to_avx2_soa_speedup,scalar_soa_to_avx2_soa_speedup");
    for (const std::size_t entities : {8, 16, 32, 64, 128, 256}) {
        for (const std::size_t queries : {1, 4, 16}) {
            for (const double extent : {0.5, 2.0, 8.0}) {
                run_case({entities, queries, extent});
            }
        }
    }
    return 0;
#endif
}
