#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest/doctest.h>

#include <algorithm>
#include <array>
#include <bit>
#include <cmath>
#include <limits>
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

TEST_CASE("collision: ordered zero short-circuit survives shallow penetration and SIMD boundaries") {
    lattice::cpu::initialize();
    const std::array<double, 6> moving = {0, 0, 0, 1, 1, 1};
    const auto same_bits = [](double left, double right) {
        return std::bit_cast<std::uint64_t>(left) == std::bit_cast<std::uint64_t>(right);
    };

    // Independent ordered oracle: use the updated direction after every obstacle,
    // and stop at zero before examining the next obstacle.
    const auto ordered_offset = [](int axis, const double* box, double desired,
                                   const std::vector<double>& obstacles) {
        constexpr double epsilon = 1.0e-7;
        for (std::size_t base = 0; base < obstacles.size(); base += 6) {
            if (desired == 0.0) break;
            bool overlaps = true;
            for (int cross = 0; cross < 3; ++cross) {
                if (cross == axis) continue;
                if (box[cross] - obstacles[base + cross + 3] >= -epsilon
                        || box[cross + 3] - obstacles[base + cross] <= epsilon) {
                    overlaps = false;
                    break;
                }
            }
            if (!overlaps) continue;
            if (desired > 0.0) {
                const double gap = obstacles[base + axis] - box[axis + 3];
                if (gap >= -epsilon && gap < desired) desired = gap;
            } else if (desired < 0.0) {
                const double gap = obstacles[base + axis + 3] - box[axis];
                if (gap <= epsilon && gap > desired) desired = gap;
            }
        }
        return desired;
    };

    for (int axis = 0; axis < 3; ++axis) {
        for (double direction : {-1.0, 1.0}) {
            CAPTURE(axis);
            CAPTURE(direction);
            auto touching = moving;
            touching[axis] = direction > 0.0 ? 1.0 : -1.0;
            touching[axis + 3] = direction > 0.0 ? 2.0 : 0.0;
            auto shallow = touching;
            if (direction > 0.0) shallow[axis] -= 5.0e-8;
            else shallow[axis + 3] += 5.0e-8;
            const double shallow_gap = direction > 0.0
                ? shallow[axis] - moving[axis + 3]
                : shallow[axis + 3] - moving[axis];
            REQUIRE(shallow_gap * direction < 0.0);
            REQUIRE(std::abs(shallow_gap) < 1.0e-7);

            for (bool touching_first : {true, false}) {
                for (std::size_t count : {3, 4, 5, 7, 8, 9}) {
                    // The final pair straddles the AVX2/AVX512 batch and tail at 5/9.
                    for (std::size_t pair_start : {std::size_t{0}, count - 2}) {
                        CAPTURE(touching_first);
                        CAPTURE(count);
                        CAPTURE(pair_start);
                        std::vector<double> obstacles(count * 6);
                        for (std::size_t index = 0; index < count; ++index) {
                            const double distantCoordinate = 10.0 + static_cast<double>(index) * 2.0;
                            for (int coordinate = 0; coordinate < 3; ++coordinate) {
                                obstacles[index * 6 + coordinate] = distantCoordinate;
                                obstacles[index * 6 + coordinate + 3] = distantCoordinate + 1.0;
                            }
                        }
                        const auto& first = touching_first ? touching : shallow;
                        const auto& second = touching_first ? shallow : touching;
                        std::copy(first.begin(), first.end(), obstacles.begin() + pair_start * 6);
                        std::copy(second.begin(), second.end(), obstacles.begin() + (pair_start + 1) * 6);
                        for (std::size_t index = 0; index < count; ++index) {
                            for (int coordinate = 0; coordinate < 3; ++coordinate) {
                                const double min = obstacles[index * 6 + coordinate];
                                const double max = obstacles[index * 6 + coordinate + 3];
                                REQUIRE(std::isfinite(min));
                                REQUIRE(std::isfinite(max));
                                REQUIRE(min < max);
                            }
                        }

                        std::array<double, 3> desired = {0, 0, 0};
                        desired[axis] = direction;
                        const double expected_offset = ordered_offset(
                            axis, moving.data(), direction, obstacles);
                        REQUIRE(same_bits(expected_offset, touching_first ? 0.0 : shallow_gap));
                        auto expected_movement = desired;
                        expected_movement[axis] = expected_offset;

                        const auto check_backend = [&](const char* backend, auto calc, auto adjust) {
                            CAPTURE(backend);
                            auto calc_box = moving;
                            auto calc_obstacles = obstacles;
                            const double actual_offset = calc(
                                axis, calc_box.data(), direction, calc_obstacles.data(), count);
                            CHECK(std::bit_cast<std::uint64_t>(actual_offset) ==
                                  std::bit_cast<std::uint64_t>(expected_offset));
                            CHECK(std::equal(calc_box.begin(), calc_box.end(), moving.begin(), same_bits));
                            CHECK(std::equal(calc_obstacles.begin(), calc_obstacles.end(),
                                             obstacles.begin(), same_bits));

                            auto adjust_box = moving;
                            auto adjust_obstacles = obstacles;
                            auto actual_movement = desired;
                            adjust(adjust_box.data(), actual_movement.data(),
                                   adjust_obstacles.data(), count);
                            for (int result_axis = 0; result_axis < 3; ++result_axis) {
                                CAPTURE(result_axis);
                                CHECK(std::bit_cast<std::uint64_t>(actual_movement[result_axis]) ==
                                      std::bit_cast<std::uint64_t>(expected_movement[result_axis]));
                            }
                            CHECK(std::equal(adjust_box.begin(), adjust_box.end(), moving.begin(), same_bits));
                            CHECK(std::equal(adjust_obstacles.begin(), adjust_obstacles.end(),
                                             obstacles.begin(), same_bits));
                        };

                        check_backend("scalar", calc_max_offset_scalar, adjust_movement_scalar);
                        check_backend("dispatcher", calc_max_offset, adjust_movement);
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
                        if (lattice::cpu::features().avx2) {
                            check_backend("avx2", calc_max_offset_avx2, adjust_movement_avx2);
                        }
                        if (lattice::cpu::features().avx512f) {
                            check_backend("avx512", calc_max_offset_avx512, adjust_movement_avx512);
                        }
#elif defined(__aarch64__) || defined(_M_ARM64)
                        if (lattice::cpu::features().neon) {
                            check_backend("neon", calc_max_offset_neon, adjust_movement_neon);
                        }
#endif

                        std::vector<double> soa(obstacles.size());
                        for (std::size_t index = 0; index < count; ++index) {
                            for (std::size_t field = 0; field < 6; ++field) {
                                soa[field * count + index] = obstacles[index * 6 + field];
                            }
                        }
                        for (bool yzx_order : {false, true}) {
                            for (bool multi_axis : {false, true}) {
                                CAPTURE(yzx_order);
                                CAPTURE(multi_axis);
                                auto ordered_desired = desired;
                                if (multi_axis) {
                                    ordered_desired.fill(direction * 0.25);
                                    ordered_desired[axis] = direction;
                                    // A preceding horizontal move can remove cross-axis overlap.
                                    ordered_desired[axis == 0 ? 2 : 0] = direction * 1.25;
                                }
                                auto ordered_expected = ordered_desired;
                                auto current = moving;
                                const std::array<int, 3> order = yzx_order
                                    ? std::array<int, 3>{1, 2, 0}
                                    : std::array<int, 3>{1, 0, 2};
                                for (int ordered_axis : order) {
                                    const double offset = ordered_offset(
                                        ordered_axis, current.data(),
                                        ordered_expected[ordered_axis], obstacles);
                                    ordered_expected[ordered_axis] = offset;
                                    if (offset != 0.0) {
                                        current[ordered_axis] += offset;
                                        current[ordered_axis + 3] += offset;
                                    }
                                }
                                if (!multi_axis) {
                                    REQUIRE(std::equal(ordered_expected.begin(), ordered_expected.end(),
                                                       expected_movement.begin(), same_bits));
                                } else if (axis != 1) {
                                    const bool other_horizontal_first = (axis == 0) == yzx_order;
                                    REQUIRE(same_bits(ordered_expected[axis],
                                        other_horizontal_first ? direction : expected_offset));
                                }

                                const auto check_ordered_adjust = [&](const char* backend,
                                        const std::vector<double>& input, auto adjust) {
                                    CAPTURE(backend);
                                    auto actual_box = moving;
                                    auto actual_obstacles = input;
                                    auto actual = ordered_desired;
                                    adjust(actual_box.data(), actual.data(), actual_obstacles.data(),
                                           count, yzx_order);
                                    for (int result_axis = 0; result_axis < 3; ++result_axis) {
                                        CAPTURE(result_axis);
                                        CHECK(same_bits(actual[result_axis], ordered_expected[result_axis]));
                                    }
                                    CHECK(std::equal(actual_box.begin(), actual_box.end(),
                                                     moving.begin(), same_bits));
                                    CHECK(std::equal(actual_obstacles.begin(), actual_obstacles.end(),
                                                     input.begin(), same_bits));
                                };
                                check_ordered_adjust("aos-dispatch-ordered", obstacles,
                                    [](const double* box, double* movement, const double* input,
                                       std::size_t size, bool yzx) {
                                        if (yzx) adjust_movement_yzx(box, movement, input, size);
                                        else adjust_movement(box, movement, input, size);
                                    });
                                check_ordered_adjust("soa-scalar", soa, adjust_movement_soa_scalar);
                                check_ordered_adjust("soa-dispatch", soa, adjust_movement_soa);
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
                                const auto& features = lattice::cpu::features();
                                if (features.avx2) {
                                    check_ordered_adjust("soa-avx2", soa, adjust_movement_soa_avx2);
                                    check_ordered_adjust("gather-avx2", obstacles, adjust_movement_gather_avx2);
                                }
                                if (features.avx512f) {
                                    check_ordered_adjust("soa-avx512", soa, adjust_movement_soa_avx512);
                                    check_ordered_adjust("gather-avx512", obstacles, adjust_movement_gather_avx512);
                                }
                                if (features.avx2 || features.avx512f) {
                                    check_ordered_adjust("gather-dispatch", obstacles,
                                        [](const double* box, double* movement, const double* input,
                                           std::size_t size, bool yzx) {
                                            REQUIRE(adjust_movement_hardware_gather(
                                                box, movement, input, size, yzx));
                                        });
                                }
#endif
                            }
                        }
                    }
                }
            }
        }
    }
}

TEST_CASE("collision: NaN desired and unordered cross-axis comparisons preserve scalar sweep bits") {
    lattice::cpu::initialize();
    const auto same_bits = [](double left, double right) {
        return std::bit_cast<std::uint64_t>(left) == std::bit_cast<std::uint64_t>(right);
    };
    const double nan = std::bit_cast<double>(std::uint64_t{0x7ff8000000001234});
    const double inf = std::numeric_limits<double>::infinity();

    const auto check_fixture = [&](int axis, const std::array<double, 6>& moving,
                                   double desired, const std::vector<double>& aos,
                                   double expected_offset, double direction) {
        const std::size_t count = aos.size() / 6;
        // Freeze the scalar contract with an explicit clamp/skip/payload result
        // before using scalar axis calls as the full-sweep reference.
        REQUIRE(same_bits(calc_max_offset_scalar(
            axis, moving.data(), desired, aos.data(), count), expected_offset));
        const auto check_calc = [&](const char* backend, auto calc) {
            CAPTURE(backend);
            auto box = moving;
            auto input = aos;
            CHECK(same_bits(calc(axis, box.data(), desired, input.data(), count), expected_offset));
            CHECK(std::equal(box.begin(), box.end(), moving.begin(), same_bits));
            CHECK(std::equal(input.begin(), input.end(), aos.begin(), same_bits));
        };
        check_calc("aos-dispatch", calc_max_offset);
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
        const auto& features = lattice::cpu::features();
        if (features.avx2) check_calc("aos-avx2", calc_max_offset_avx2);
        if (features.avx512f) check_calc("aos-avx512", calc_max_offset_avx512);
#elif defined(__aarch64__) || defined(_M_ARM64)
        if (lattice::cpu::features().neon) check_calc("aos-neon", calc_max_offset_neon);
#endif

        std::vector<double> soa(aos.size());
        for (std::size_t index = 0; index < count; ++index) {
            for (std::size_t field = 0; field < 6; ++field) {
                soa[field * count + index] = aos[index * 6 + field];
            }
        }
        for (bool yzx_order : {false, true}) {
            CAPTURE(yzx_order);
            // Resolve all three nonzero movements, including propagation of a
            // NaN movement into the box used by subsequent cross-axis checks.
            std::array<double, 3> initial = {
                direction * 0.125, direction * 0.125, direction * 0.125};
            initial[axis] = desired;
            auto expected = initial;
            auto current = moving;
            const std::array<int, 3> order = yzx_order
                ? std::array<int, 3>{1, 2, 0}
                : std::array<int, 3>{1, 0, 2};
            for (int ordered_axis : order) {
                const double offset = calc_max_offset_scalar(
                    ordered_axis, current.data(), expected[ordered_axis], aos.data(), count);
                expected[ordered_axis] = offset;
                if (offset != 0.0) {
                    current[ordered_axis] += offset;
                    current[ordered_axis + 3] += offset;
                }
            }
            REQUIRE(same_bits(expected[axis], expected_offset));

            const auto check_sweep = [&](const char* backend,
                                          const std::vector<double>& input, auto adjust) {
                CAPTURE(backend);
                auto box = moving;
                auto obstacles = input;
                auto actual = initial;
                adjust(box.data(), actual.data(), obstacles.data(), count, yzx_order);
                for (int result_axis = 0; result_axis < 3; ++result_axis) {
                    CAPTURE(result_axis);
                    CHECK(same_bits(actual[result_axis], expected[result_axis]));
                }
                CHECK(std::equal(box.begin(), box.end(), moving.begin(), same_bits));
                CHECK(std::equal(obstacles.begin(), obstacles.end(), input.begin(), same_bits));
            };
            check_sweep("aos-dispatch", aos,
                [](const double* box, double* movement, const double* input,
                   std::size_t size, bool yzx) {
                    if (yzx) adjust_movement_yzx(box, movement, input, size);
                    else adjust_movement(box, movement, input, size);
                });
            check_sweep("soa-scalar", soa, adjust_movement_soa_scalar);
            check_sweep("soa-dispatch", soa, adjust_movement_soa);
            if (!yzx_order) {
                const auto check_aos_sweep = [&](const char* backend, auto adjust) {
                    check_sweep(backend, aos,
                        [adjust](const double* box, double* movement, const double* input,
                                 std::size_t size, bool) {
                            adjust(box, movement, input, size);
                        });
                };
                check_aos_sweep("aos-scalar", adjust_movement_scalar);
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
                if (features.avx2) check_aos_sweep("aos-avx2", adjust_movement_avx2);
                if (features.avx512f) check_aos_sweep("aos-avx512", adjust_movement_avx512);
#elif defined(__aarch64__) || defined(_M_ARM64)
                if (lattice::cpu::features().neon) {
                    check_aos_sweep("aos-neon", adjust_movement_neon);
                }
#endif
            }
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
            if (features.avx2) {
                check_sweep("soa-avx2", soa, adjust_movement_soa_avx2);
                check_sweep("gather-avx2", aos, adjust_movement_gather_avx2);
            }
            if (features.avx512f) {
                check_sweep("soa-avx512", soa, adjust_movement_soa_avx512);
                check_sweep("gather-avx512", aos, adjust_movement_gather_avx512);
            }
            if (features.avx2 || features.avx512f) {
                check_sweep("gather-dispatch", aos,
                    [](const double* box, double* movement, const double* input,
                       std::size_t size, bool yzx) {
                        REQUIRE(adjust_movement_hardware_gather(
                            box, movement, input, size, yzx));
                    });
            }
#endif
        }
    };

    for (int axis = 0; axis < 3; ++axis) {
        for (double direction : {-1.0, 1.0}) {
            for (std::size_t count : {3, 4, 5, 7, 8, 9}) {
                CAPTURE(axis);
                CAPTURE(direction);
                CAPTURE(count);
                const std::array<double, 6> moving = {0, 0, 0, 1, 1, 1};
                std::vector<double> obstacles(count * 6);
                for (std::size_t index = 0; index < count; ++index) {
                    const double distant = 10.0 + static_cast<double>(index) * 2.0;
                    for (int coordinate = 0; coordinate < 3; ++coordinate) {
                        obstacles[index * 6 + coordinate] = distant;
                        obstacles[index * 6 + coordinate + 3] = distant + 1.0;
                    }
                }
                // Last obstacle is a SIMD lane at 4/8 and a tail at 3/5/7/9
                // for AVX2; 8/9 also straddle the AVX512 lane/tail boundary.
                const std::size_t base = (count - 1) * 6;
                std::copy(moving.begin(), moving.end(), obstacles.begin() + base);
                obstacles[base + axis] = direction > 0.0 ? 1.5 : -1.5;
                obstacles[base + axis + 3] = direction > 0.0 ? 2.5 : -0.5;

                const double desired_nan = std::bit_cast<double>(
                    std::bit_cast<std::uint64_t>(nan)
                    | (direction < 0.0 ? std::uint64_t{0x8000000000000000} : std::uint64_t{0}));
                check_fixture(axis, moving, desired_nan, obstacles, desired_nan, direction);

                for (int cross : {(axis + 1) % 3, (axis + 2) % 3}) {
                    // Probe each operand of both skip differences. Inf-Inf
                    // cases intentionally test arithmetic, not valid AABBs.
                    for (int anomaly = 0; anomaly < 6; ++anomaly) {
                        for (bool other_comparison_skips : {false, true}) {
                            CAPTURE(cross);
                            CAPTURE(anomaly);
                            CAPTURE(other_comparison_skips);
                            auto box = moving;
                            auto input = obstacles;
                            switch (anomaly) {
                                case 0: box[cross] = nan; break;
                                case 1: input[base + cross + 3] = nan; break;
                                case 2:
                                    box[cross] = inf;
                                    input[base + cross + 3] = inf;
                                    break;
                                case 3: box[cross + 3] = nan; break;
                                case 4: input[base + cross] = nan; break;
                                case 5:
                                    box[cross + 3] = inf;
                                    input[base + cross] = inf;
                                    break;
                            }
                            if (other_comparison_skips) {
                                if (anomaly < 3) input[base + cross] = box[cross + 3] + 2.0;
                                else input[base + cross + 3] = box[cross] - 2.0;
                            }
                            const double first = box[cross] - input[base + cross + 3];
                            const double second = box[cross + 3] - input[base + cross];
                            REQUIRE(std::isnan(anomaly < 3 ? first : second));
                            const bool skip = first >= -1.0e-7 || second <= 1.0e-7;
                            REQUIRE(skip == other_comparison_skips);
                            const double expected = direction * (other_comparison_skips ? 1.0 : 0.5);
                            check_fixture(axis, box, direction, input, expected, direction);
                        }
                    }
                }
            }
        }
    }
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
