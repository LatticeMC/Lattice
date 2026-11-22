#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest/doctest.h>

#include <algorithm>
#include <array>
#include <bit>
#include <random>
#include <vector>

#include "lattice/dispatch.hpp"
#include "world/entity/collision_sweep.hpp"

using namespace lattice::world::entity;

TEST_CASE("collision: original-coordinate YZX matches frozen XZY remap") {
    const std::array<double, 6> moving = {-0.375, -1.25, 0.625, 0.5, 0.25, 1.125};
    const std::array<double, 6> remapped_moving = {0.625, -1.25, -0.375, 1.125, 0.25, 0.5};
    std::mt19937_64 random(20261107);
    for (std::size_t count : {0, 1, 3, 4, 7, 8, 9, 32, 128}) {
        CAPTURE(count);
        for (int trial = 0; trial < 64; ++trial) {
            std::vector<double> obstacles(count * 6);
            std::vector<double> remapped(count * 6);
            for (std::size_t box = 0; box < count; ++box) {
                for (int axis = 0; axis < 3; ++axis) {
                    const std::size_t base = box * 6;
                    obstacles[base + axis] = (static_cast<int>(random() % 33) - 16) * 0.25;
                    obstacles[base + axis + 3] = obstacles[base + axis] + 0.75;
                }
                for (int axis = 0; axis < 3; ++axis) {
                    remapped[box * 6 + axis] = obstacles[box * 6 + 2 - axis];
                    remapped[box * 6 + axis + 3] = obstacles[box * 6 + 5 - axis];
                }
            }
            const auto original = obstacles;
            std::array<double, 3> movement;
            for (double& value : movement) {
                value = (static_cast<int>(random() % 17) - 8) * 0.25;
            }
            std::array<double, 3> legacy = {movement[2], movement[1], movement[0]};
            adjust_movement(remapped_moving.data(), legacy.data(), remapped.data(), count);
            adjust_movement_yzx(moving.data(), movement.data(), obstacles.data(), count);
            for (int axis = 0; axis < 3; ++axis) {
                CHECK(std::bit_cast<std::uint64_t>(movement[axis]) ==
                      std::bit_cast<std::uint64_t>(legacy[2 - axis]));
            }
            CHECK(obstacles == original);
        }
    }
}

TEST_CASE("collision: no obstacle, movement unchanged") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    double mv[3] = {1.0, 2.0, 3.0};
    adjust_movement_scalar(moving, mv, nullptr, 0);
    CHECK(mv[0] == 1.0);
    CHECK(mv[1] == 2.0);
    CHECK(mv[2] == 3.0);
}

TEST_CASE("collision: wall at x=2 limits +x movement") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double obstacles[6] = {2, -5, -5, 3, 5, 5};
    double mv[3] = {5.0, 0.0, 0.0}; // want to move +5 on x
    adjust_movement_scalar(moving, mv, obstacles, 1);
    CHECK(mv[0] == 1.0); // gap = 2 - 1 = 1
    CHECK(mv[1] == 0.0);
    CHECK(mv[2] == 0.0);
}

TEST_CASE("collision: floor at y=-1 limits -y movement") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double obstacles[6] = {-5, -2, -5, 5, -1, 5};
    double mv[3] = {0.0, -3.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 1);
    // moving min y = 0, obstacle max y = -1, gap = -1 - 0 = -1
    CHECK(mv[1] == -1.0);
}

TEST_CASE("collision: closest obstacle clamps") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double obstacles[12] = {
        2, -5, -5, 3, 5, 5,  // gap = 1 from x=1 to x=2
        5, -5, -5, 6, 5, 5,  // gap = 4
    };
    double mv[3] = {10.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 2);
    CHECK(mv[0] == 1.0); // closer obstacle wins
}

TEST_CASE("collision: obstacle not on cross-axis is irrelevant") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    // obstacle at y=10..11, far from moving box; should not affect x.
    const double obstacles[6] = {2, 10, -5, 3, 11, 5};
    double mv[3] = {10.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 1);
    CHECK(mv[0] == 10.0); // no clamp
}

TEST_CASE("collision: scalar and dispatcher agree") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double obstacles[18] = {
        2, -5, -5, 3, 5, 5,
        -3, -5, -5, -2, 5, 5,
        -5, 2, -5, 5, 3, 5,
    };
    double mv_s[3] = {5.0, -3.0, 2.0};
    double mv_d[3] = {5.0, -3.0, 2.0};
    adjust_movement_scalar(moving, mv_s, obstacles, 3);
    adjust_movement(moving, mv_d, obstacles, 3);
    CHECK(mv_d[0] == mv_s[0]);
    CHECK(mv_d[1] == mv_s[1]);
    CHECK(mv_d[2] == mv_s[2]);
}

TEST_CASE("collision: dispatcher agrees at near-epsilon SIMD batch boundary") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double eps = kCollisionEpsilon;
    const double obstacles[24] = {
        1.0 + 0.5 * eps, -5, -5, 2, 5, 5,
        4.0, -5, -5, 5, 5, 5,
        6.0, -5, -5, 7, 5, 5,
        8.0, -5, -5, 9, 5, 5,
    };
    double mv_s[3] = {5.0, 0.0, 0.0};
    double mv_d[3] = {5.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv_s, obstacles, 4);
    adjust_movement(moving, mv_d, obstacles, 4);

    CHECK(mv_s[0] == doctest::Approx(0.5 * eps).epsilon(1e-12));
    CHECK(mv_d[0] == doctest::Approx(mv_s[0]).epsilon(1e-12));
    CHECK(mv_d[1] == mv_s[1]);
    CHECK(mv_d[2] == mv_s[2]);
}

TEST_CASE("collision: axis/sign near-epsilon clamp matrix") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double eps = kCollisionEpsilon;

    for (int axis = 0; axis < 3; ++axis) {
        double obstacle[6] = {-5, -5, -5, 5, 5, 5};

        obstacle[axis] = 1.0 + 0.5 * eps;
        obstacle[axis + 3] = 2.0;
        CHECK(calc_max_offset_scalar(axis, moving, 5.0, obstacle, 1) == doctest::Approx(0.5 * eps).epsilon(1e-12));

        obstacle[axis] = 1.0 - 0.5 * eps;
        obstacle[axis + 3] = 2.0;
        CHECK(calc_max_offset_scalar(axis, moving, 5.0, obstacle, 1) == doctest::Approx(-0.5 * eps).epsilon(1e-12));

        obstacle[axis] = 1.0 - 2.0 * eps;
        obstacle[axis + 3] = 2.0;
        CHECK(calc_max_offset_scalar(axis, moving, 5.0, obstacle, 1) == 5.0);

        obstacle[axis] = -1.0;
        obstacle[axis + 3] = -0.5 * eps;
        CHECK(calc_max_offset_scalar(axis, moving, -5.0, obstacle, 1) == doctest::Approx(-0.5 * eps).epsilon(1e-12));

        obstacle[axis] = -1.0;
        obstacle[axis + 3] = 0.5 * eps;
        CHECK(calc_max_offset_scalar(axis, moving, -5.0, obstacle, 1) == doctest::Approx(0.5 * eps).epsilon(1e-12));

        obstacle[axis] = -1.0;
        obstacle[axis + 3] = 2.0 * eps;
        CHECK(calc_max_offset_scalar(axis, moving, -5.0, obstacle, 1) == -5.0);
    }
}

TEST_CASE("collision: dispatcher agrees when near-epsilon clamp is in scalar tail") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double eps = kCollisionEpsilon;
    const double obstacles[30] = {
        4.0, -5, -5, 5, 5, 5,
        6.0, -5, -5, 7, 5, 5,
        8.0, -5, -5, 9, 5, 5,
        10.0, -5, -5, 11, 5, 5,
        1.0 + 0.5 * eps, -5, -5, 2, 5, 5,
    };
    double mv_s[3] = {5.0, 0.0, 0.0};
    double mv_d[3] = {5.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv_s, obstacles, 5);
    adjust_movement(moving, mv_d, obstacles, 5);

    CHECK(mv_s[0] == doctest::Approx(0.5 * eps).epsilon(1e-12));
    CHECK(mv_d[0] == doctest::Approx(mv_s[0]).epsilon(1e-12));
    CHECK(mv_d[1] == mv_s[1]);
    CHECK(mv_d[2] == mv_s[2]);
}

TEST_CASE("collision: touching boxes (gap=0) are blocked like Paper") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    // Obstacle starts exactly at moving box max (touching)
    const double obstacles[6] = {1, -5, -5, 2, 5, 5};
    double mv[3] = {5.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 1);
    // gap = 1 - 1 = 0, not < -eps so not skipped, min(0, 5) = 0
    CHECK(mv[0] == 0.0);
}

TEST_CASE("collision: near-touching within epsilon clamps to gap") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double eps = kCollisionEpsilon;
    const double obstacles[6] = {1.0 + 0.5 * eps, -5, -5, 2, 5, 5};
    double mv[3] = {5.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 1);
    // gap = 0.5*eps, not < -eps so not skipped, min(0.5*eps, 5) = 0.5*eps
    CHECK(mv[0] == doctest::Approx(0.5 * eps).epsilon(1e-12));
}

TEST_CASE("collision: slight penetration clamps to gap") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double eps = kCollisionEpsilon;
    const double obstacles[6] = {1.0 - 0.5 * eps, -5, -5, 2, 5, 5};
    double mv[3] = {5.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 1);
    // gap = -0.5*eps, not < -eps (since -0.5*eps > -eps), min(-0.5*eps, 5) = -0.5*eps
    CHECK(mv[0] == doctest::Approx(-0.5 * eps).epsilon(1e-12));
}

TEST_CASE("collision: deep penetration beyond epsilon skips obstacle") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double eps = kCollisionEpsilon;
    const double obstacles[6] = {1.0 - 2.0 * eps, -5, -5, 2, 5, 5};
    double mv[3] = {5.0, 0.0, 0.0};
    adjust_movement_scalar(moving, mv, obstacles, 1);
    // gap = -2*eps, IS < -eps so skipped, returns source_move
    CHECK(mv[0] == 5.0);
}

TEST_CASE("collision: calc_max_offset single axis matches adjust_movement") {
    const double moving[6] = {0, 0, 0, 1, 1, 1};
    const double obstacles[12] = {
        2, -5, -5, 3, 5, 5,
        -3, -5, -5, -2, 5, 5,
    };
    // calc_max_offset on Y axis (axis=1), desired=0
    double result_y = calc_max_offset_scalar(1, moving, 0.0, obstacles, 2);
    CHECK(result_y == 0.0);

    // calc_max_offset on X axis (axis=0), desired=10
    double result_x = calc_max_offset_scalar(0, moving, 10.0, obstacles, 2);
    CHECK(result_x == 1.0); // gap = 2 - 1 = 1

    // calc_max_offset on Z axis (axis=2), desired=3
    double result_z = calc_max_offset_scalar(2, moving, 3.0, obstacles, 2);
    CHECK(result_z == 3.0); // no obstacle on Z
}

TEST_CASE("collision: experimental SoA and hardware gather preserve AoS results") {
    lattice::cpu::initialize();
    const std::array<double, 6> moving = {-0.375, -1.25, 0.625, 0.5, 0.25, 1.125};
    std::mt19937_64 random(20261122);
    for (std::size_t count : {1, 3, 4, 5, 7, 8, 9, 17, 32, 33, 128}) {
        CAPTURE(count);
        std::vector<double> aos(count * 6);
        std::vector<double> soa(count * 6);
        for (std::size_t i = 0; i < count; ++i) {
            for (int axis = 0; axis < 3; ++axis) {
                const double min = (static_cast<int>(random() % 65) - 32) * 0.125;
                aos[i * 6 + axis] = min;
                aos[i * 6 + axis + 3] = min + (1 + random() % 8) * 0.125;
                soa[static_cast<std::size_t>(axis) * count + i] = aos[i * 6 + axis];
                soa[static_cast<std::size_t>(axis + 3) * count + i] = aos[i * 6 + axis + 3];
            }
        }

        for (bool yzx_order : {false, true}) {
            CAPTURE(yzx_order);
            for (double sign : {-1.0, 1.0}) {
                std::array<double, 3> desired = {sign * 1.5, sign * 0.25, sign * 0.125};
                if (yzx_order) desired[2] = sign * 2.0;
                else desired[0] = sign * 2.0;
                std::array<double, 3> expected = desired;
                std::array<double, 3> soa_scalar = desired;
                std::array<double, 3> soa_dispatch = desired;
                double current[6];
                std::copy(moving.begin(), moving.end(), current);
                const int yxz[3] = {1, 0, 2};
                const int yzx[3] = {1, 2, 0};
                const int* order = yzx_order ? yzx : yxz;
                for (int position = 0; position < 3; ++position) {
                    const int axis = order[position];
                    expected[axis] = calc_max_offset_scalar(
                        axis, current, expected[axis], aos.data(), count);
                    current[axis] += expected[axis];
                    current[axis + 3] += expected[axis];
                }
                adjust_movement_soa_scalar(
                    moving.data(), soa_scalar.data(), soa.data(), count, yzx_order);
                adjust_movement_soa(
                    moving.data(), soa_dispatch.data(), soa.data(), count, yzx_order);
                for (int axis = 0; axis < 3; ++axis) {
                    CHECK(std::bit_cast<std::uint64_t>(soa_scalar[axis]) ==
                          std::bit_cast<std::uint64_t>(expected[axis]));
                    CHECK(std::bit_cast<std::uint64_t>(soa_dispatch[axis]) ==
                          std::bit_cast<std::uint64_t>(expected[axis]));
                }

                std::array<double, 3> gathered = desired;
                if (adjust_movement_hardware_gather(
                        moving.data(), gathered.data(), aos.data(), count, yzx_order)) {
                    for (int axis = 0; axis < 3; ++axis) {
                        CHECK(std::bit_cast<std::uint64_t>(gathered[axis]) ==
                              std::bit_cast<std::uint64_t>(expected[axis]));
                    }
                }
            }
        }
    }
}

TEST_CASE("collision: experimental SoA preserves epsilon contacts and tail clamps") {
    const std::array<double, 6> moving = {0, 0, 0, 1, 1, 1};
    for (std::size_t count : {4, 5, 8, 9}) {
        std::vector<double> aos(count * 6);
        std::vector<double> soa(count * 6);
        for (std::size_t i = 0; i < count; ++i) {
            const double x = i + 2.0;
            aos[i * 6] = x;
            aos[i * 6 + 1] = -5;
            aos[i * 6 + 2] = -5;
            aos[i * 6 + 3] = x + 1;
            aos[i * 6 + 4] = 5;
            aos[i * 6 + 5] = 5;
            for (int field = 0; field < 6; ++field) {
                soa[static_cast<std::size_t>(field) * count + i] = aos[i * 6 + field];
            }
        }
        aos[(count - 1) * 6] = 1.0 + 0.5 * kCollisionEpsilon;
        soa[(count - 1)] = aos[(count - 1) * 6];
        double expected[3] = {5, 0, 0};
        double actual[3] = {5, 0, 0};
        adjust_movement_scalar(moving.data(), expected, aos.data(), count);
        adjust_movement_soa(moving.data(), actual, soa.data(), count);
        CHECK(actual[0] == doctest::Approx(expected[0]).epsilon(1e-12));
        CHECK(actual[1] == expected[1]);
        CHECK(actual[2] == expected[2]);
        double gathered[3] = {5, 0, 0};
        if (adjust_movement_hardware_gather(
                moving.data(), gathered, aos.data(), count)) {
            CHECK(gathered[0] == doctest::Approx(expected[0]).epsilon(1e-12));
            CHECK(gathered[1] == expected[1]);
            CHECK(gathered[2] == expected[2]);
        }
    }
}
