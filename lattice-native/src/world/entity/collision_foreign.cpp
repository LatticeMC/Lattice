#include "lattice/c_api.h"
#include "world/entity/collision_sweep.hpp"

#include <cstddef>
#include <cstdint>
#include <limits>

namespace ve = lattice::world::entity;

namespace {

static_assert(sizeof(double) == 8 && std::numeric_limits<double>::is_iec559);

constexpr std::int32_t kApplied = 1;
constexpr std::int32_t kUnsupported = 0;
constexpr std::int32_t kInvalidArgument = -1;

bool valid_count(std::int32_t obstacle_count) noexcept {
    constexpr auto max_count = std::numeric_limits<std::size_t>::max()
        / sizeof(double) / ve::kCollisionAabbStride;
    return obstacle_count >= 0 && static_cast<std::uint64_t>(obstacle_count) <= max_count;
}

bool valid_sweep(const double* moving, const double* movement, const double* obstacles,
                 std::int32_t obstacle_count, std::int32_t yzx_order) noexcept {
    return moving && movement && valid_count(obstacle_count)
        && (obstacle_count == 0 || obstacles) && (yzx_order == 0 || yzx_order == 1);
}

} // namespace

// Every pointer is borrowed for the synchronous call. Moving[6] and obstacles[6*N]
// hold aligned binary64 values in minXYZ/maxXYZ order. The SoA entry reads six
// consecutive planes of length N in that order. Obstacles may be null when N == 0.
// The axis is X/Y/Z (0/1/2), and the sweep order is YXZ/YZX (0/1).
// Sweeps update only movement[3]. It may alias moving, which the core snapshots
// first, and must be disjoint from obstacles.
// Sweeps return 1 on success (including N == 0), 0 for unsupported hardware gather,
// and -1 for rejected arguments. Output is unchanged on an unsuccessful call.
LATTICE_C_API double lattice_collision_calc_max_offset_v1(
        std::int32_t axis, const double* moving, double desired,
        const double* obstacles, std::int32_t obstacle_count) noexcept {
    if (!valid_count(obstacle_count)) return desired;
    return ve::calc_max_offset(axis, moving, desired, obstacles, static_cast<std::size_t>(obstacle_count));
}

LATTICE_C_API std::int32_t lattice_collision_adjust_movement_v1(
        const double* moving, double* movement, const double* obstacles,
        std::int32_t obstacle_count, std::int32_t yzx_order) noexcept {
    if (!valid_sweep(moving, movement, obstacles, obstacle_count, yzx_order)) return kInvalidArgument;
    if (yzx_order == 0) {
        ve::adjust_movement(moving, movement, obstacles, static_cast<std::size_t>(obstacle_count));
    } else {
        ve::adjust_movement_yzx(moving, movement, obstacles, static_cast<std::size_t>(obstacle_count));
    }
    return kApplied;
}

LATTICE_C_API std::int32_t lattice_collision_adjust_movement_soa_v1(
        const double* moving, double* movement, const double* obstacles,
        std::int32_t obstacle_count, std::int32_t yzx_order) noexcept {
    if (!valid_sweep(moving, movement, obstacles, obstacle_count, yzx_order)) return kInvalidArgument;
    ve::adjust_movement_soa(moving, movement, obstacles, static_cast<std::size_t>(obstacle_count), yzx_order == 1);
    return kApplied;
}

LATTICE_C_API std::int32_t lattice_collision_adjust_movement_gather_v1(
        const double* moving, double* movement, const double* obstacles,
        std::int32_t obstacle_count, std::int32_t yzx_order) noexcept {
    if (!valid_sweep(moving, movement, obstacles, obstacle_count, yzx_order)) return kInvalidArgument;
    if (obstacle_count == 0) return kApplied;
    return ve::adjust_movement_hardware_gather(
        moving, movement, obstacles, static_cast<std::size_t>(obstacle_count), yzx_order == 1)
        ? kApplied : kUnsupported;
}
