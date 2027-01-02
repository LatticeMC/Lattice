#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest/doctest.h>

#include <array>
#include <limits>
#include <vector>

#include "world/entity/los.hpp"

using namespace lattice::world::entity;

namespace {

struct MaskRegion {
    std::vector<std::int8_t> mask;
    int min_x = 0;
    int min_y = 0;
    int min_z = 0;
    int size_x = 0;
    int size_y = 0;
    int size_z = 0;

    MaskRegion(int sx, int sy, int sz) : mask(static_cast<std::size_t>(sx * sy * sz), 0), size_x(sx), size_y(sy), size_z(sz) {}

    void set(int x, int y, int z) {
        mask[(static_cast<std::size_t>(y) * static_cast<std::size_t>(size_z) + static_cast<std::size_t>(z)) *
             static_cast<std::size_t>(size_x) + static_cast<std::size_t>(x)] = 1;
    }
};

LosInputs inputs_for(const MaskRegion& region,
                     const double* from_x, const double* from_y, const double* from_z,
                     const double* to_x, const double* to_y, const double* to_z,
                     std::size_t count) {
    return LosInputs{
        from_x, from_y, from_z,
        to_x, to_y, to_z,
        count,
        region.mask.data(),
        region.min_x, region.min_y, region.min_z,
        region.size_x, region.size_y, region.size_z,
    };
}

} // namespace

TEST_CASE("los: straight line without blockers") {
    MaskRegion region{16, 4, 4};
    const double fx[1] = {0.5};
    const double fy[1] = {1.5};
    const double fz[1] = {1.5};
    const double tx[1] = {10.5};
    const double ty[1] = {1.5};
    const double tz[1] = {1.5};

    const LosResult result = check_line_of_sight(inputs_for(region, fx, fy, fz, tx, ty, tz, 1), 0);
    CHECK(result.has_line_of_sight);
    CHECK(result.blocks_checked > 0);
}

TEST_CASE("los: straight line blocked") {
    MaskRegion region{16, 4, 4};
    region.set(5, 1, 1);
    const double fx[1] = {0.5};
    const double fy[1] = {1.5};
    const double fz[1] = {1.5};
    const double tx[1] = {10.5};
    const double ty[1] = {1.5};
    const double tz[1] = {1.5};

    CHECK_FALSE(check_line_of_sight(inputs_for(region, fx, fy, fz, tx, ty, tz, 1), 0).has_line_of_sight);
}

TEST_CASE("los: diagonal line without blockers") {
    MaskRegion region{16, 16, 16};
    const double fx[1] = {0.5};
    const double fy[1] = {0.5};
    const double fz[1] = {0.5};
    const double tx[1] = {12.5};
    const double ty[1] = {8.5};
    const double tz[1] = {12.5};

    CHECK(check_line_of_sight(inputs_for(region, fx, fy, fz, tx, ty, tz, 1), 0).has_line_of_sight);
}

TEST_CASE("los: diagonal line blocked") {
    MaskRegion region{16, 16, 16};
    region.set(6, 4, 6);
    const double fx[1] = {0.5};
    const double fy[1] = {0.5};
    const double fz[1] = {0.5};
    const double tx[1] = {12.5};
    const double ty[1] = {8.5};
    const double tz[1] = {12.5};

    CHECK_FALSE(check_line_of_sight(inputs_for(region, fx, fy, fz, tx, ty, tz, 1), 0).has_line_of_sight);
}

TEST_CASE("los: edge aligned ray remains deterministic") {
    MaskRegion region{8, 8, 8};
    region.set(3, 3, 3);
    const double fx[1] = {0.0};
    const double fy[1] = {0.0};
    const double fz[1] = {0.0};
    const double tx[1] = {7.0};
    const double ty[1] = {7.0};
    const double tz[1] = {7.0};

    CHECK_FALSE(check_line_of_sight(inputs_for(region, fx, fy, fz, tx, ty, tz, 1), 0).has_line_of_sight);
}

TEST_CASE("los: long distance ray") {
    MaskRegion region{64, 4, 4};
    const double fx[1] = {0.5};
    const double fy[1] = {1.5};
    const double fz[1] = {1.5};
    const double tx[1] = {55.5};
    const double ty[1] = {1.5};
    const double tz[1] = {1.5};

    CHECK(check_line_of_sight(inputs_for(region, fx, fy, fz, tx, ty, tz, 1), 0).has_line_of_sight);
}

TEST_CASE("los: batch results") {
    MaskRegion region{16, 4, 4};
    region.set(5, 1, 1);
    const double fx[2] = {0.5, 0.5};
    const double fy[2] = {1.5, 2.5};
    const double fz[2] = {1.5, 1.5};
    const double tx[2] = {10.5, 10.5};
    const double ty[2] = {1.5, 2.5};
    const double tz[2] = {1.5, 1.5};
    bool results[2] = {true, false};

    check_line_of_sight_batch(inputs_for(region, fx, fy, fz, tx, ty, tz, 2), results);
    CHECK_FALSE(results[0]);
    CHECK(results[1]);
}

TEST_CASE("los: shared JNI and C ABI kernel rejects untraversable axis steps") {
    const double max = std::numeric_limits<double>::max();
    const double nan = std::numeric_limits<double>::quiet_NaN();
    const double infinity = std::numeric_limits<double>::infinity();
    const double smallest = std::numeric_limits<double>::denorm_min();
    struct RayCase {
        double start;
        double end;
        double flat;
        bool visible;
    };
    const RayCase cases[] = {
        {0.0, 1.0e-310, 0.5, false},
        {-1.0e-310, 0.0, 0.5, false},
        {1.0e-310, 0.0, 0.5, true},
        {0.0, -1.0e-310, 0.5, true},
        {0.0, 1.0e-308, 0.5, true},
        {0.0, smallest, 0.5, true},
        {-0.0, 0.0, 0.5, true},
        {-0.5, 20.5, 0.0, true},
        {20.5, -0.5, 0.0, true},
        {max, 1.0, 0.5, false},
        {1.0, max, 0.5, false},
        {-max, max, 0.5, false},
        {nan, 1.0, 0.5, false},
        {1.0, infinity, 0.5, false},
    };
    for (int axis = 0; axis < 3; ++axis) {
        for (int length : {29, 30}) {
            std::array<int, 3> sizes{1, 1, 1};
            sizes[axis] = length;
            MaskRegion region{sizes[0], sizes[1], sizes[2]};
            if (axis == 0) region.min_x = -1;
            if (axis == 1) region.min_y = -1;
            if (axis == 2) region.min_z = -1;
            for (const auto& ray : cases) {
                std::array<double, 3> from{ray.flat, ray.flat, ray.flat};
                std::array<double, 3> to{ray.flat, ray.flat, ray.flat};
                from[axis] = ray.start;
                to[axis] = ray.end;
                const auto inputs = inputs_for(region, &from[0], &from[1], &from[2],
                                               &to[0], &to[1], &to[2], 1);
                const auto single = check_line_of_sight(inputs, 0);
                CHECK(single.has_line_of_sight == ray.visible);
                CHECK(single.blocks_checked <= length + 3);
                bool batch[1] = {!ray.visible};
                check_line_of_sight_batch(inputs, batch);
                CHECK(batch[0] == ray.visible);
            }
            region.mask[11] = 1;
            for (bool reverse : {false, true}) {
                std::array<double, 3> from{0.5, 0.5, 0.5};
                std::array<double, 3> to{0.5, 0.5, 0.5};
                from[axis] = reverse ? 20.5 : -0.5;
                to[axis] = reverse ? -0.5 : 20.5;
                CHECK_FALSE(check_line_of_sight(inputs_for(region, &from[0], &from[1], &from[2],
                                                          &to[0], &to[1], &to[2], 1), 0).has_line_of_sight);
            }
        }
    }
}

TEST_CASE("los: mixed subnormal ray is unproven and zero length stays visible") {
    MaskRegion region{4, 12, 4};
    region.min_x = -1;
    region.min_z = -1;
    const double fx[] = {0.0, 0.0, 1.0e-310, 100.0};
    const double fy[] = {0.5, 0.5, 0.5, 100.0};
    const double fz[] = {0.5, 0.5, 0.5, 100.0};
    const double tx[] = {1.0e-310, 0.0, 0.0, 100.0};
    const double ty[] = {10.5, 10.5, 10.5, 100.0};
    const double tz[] = {0.5, 0.5, 0.5, 100.0};
    const bool expected[] = {false, true, true, true};
    bool results[] = {true, false, false, false};
    const auto inputs = inputs_for(region, fx, fy, fz, tx, ty, tz, 4);
    check_line_of_sight_batch(inputs, results);
    for (std::size_t i = 0; i < 4; ++i) {
        CHECK(check_line_of_sight(inputs, i).has_line_of_sight == expected[i]);
        CHECK(results[i] == expected[i]);
    }
}

TEST_CASE("los: normal ties still visit Z then Y then X") {
    MaskRegion region{4, 4, 4};
    const std::array<double, 3> from{0.5, 0.5, 0.5};
    for (int flat_axis = -1; flat_axis < 3; ++flat_axis) {
        std::array<double, 3> to{2.5, 2.5, 2.5};
        if (flat_axis >= 0) to[flat_axis] = 0.5;
        const auto inputs = inputs_for(region, &from[0], &from[1], &from[2], &to[0], &to[1], &to[2], 1);
        CHECK(check_line_of_sight(inputs, 0).has_line_of_sight);
        const int y = flat_axis == 2 ? 1 : 0;
        const int z = flat_axis == 2 ? 0 : 1;
        region.set(0, y, z);
        const auto result = check_line_of_sight(inputs, 0);
        CHECK_FALSE(result.has_line_of_sight);
        CHECK(result.blocks_checked == 2);
        bool batch[1] = {true};
        check_line_of_sight_batch(inputs, batch);
        CHECK_FALSE(batch[0]);
        region.mask[(y * 4 + z) * 4] = 0;
    }
}
