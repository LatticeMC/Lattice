#include "lattice/c_api.h"
#include "world/entity/approach_target_sampler.hpp"
#include "world/entity/flee_target_sampler.hpp"
#include "world/entity/home_target_sampler.hpp"
#include "world/entity/water_target_sampler.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <new>

namespace {

namespace entity = lattice::world::entity;

constexpr std::int32_t kInvalidArgument = -2;
static_assert(sizeof(double) == 8);
static_assert(sizeof(bool) == 1 && alignof(bool) == 1);

bool valid_input(const void* data, std::int32_t count) noexcept {
    return count >= 0 && (count == 0 || data != nullptr);
}

} // namespace

// These entry points borrow caller-owned XYZ triples, optional AABB sextuples,
// and water flags for the duration of the call. Counts specify the valid
// ranges; a zero count permits a null pointer. The result is the original
// candidate index, -1 for no candidate, or -2 for invalid arguments.
LATTICE_C_API std::int32_t lattice_approach_target_v1(
        const double* candidate_xyz, std::int32_t candidate_count,
        double self_x, double self_y, double self_z,
        double target_x, double target_y, double target_z,
        const double* obstacle_aabbs, std::int32_t obstacle_count,
        double preferred_distance, double min_clearance) noexcept {
    if (!valid_input(candidate_xyz, candidate_count) || !valid_input(obstacle_aabbs, obstacle_count)) {
        return kInvalidArgument;
    }
    const entity::ApproachTargetInputs inputs{
        .candidate_xyz = candidate_xyz,
        .candidate_count = static_cast<std::size_t>(candidate_count),
        .self_x = self_x,
        .self_y = self_y,
        .self_z = self_z,
        .target_x = target_x,
        .target_y = target_y,
        .target_z = target_z,
        .obstacle_aabbs = obstacle_aabbs,
        .obstacle_count = static_cast<std::size_t>(obstacle_count),
        .preferred_distance = preferred_distance,
        .min_clearance = min_clearance,
    };
    return entity::sample_approach_target(inputs).candidate_index;
}

LATTICE_C_API std::int32_t lattice_flee_target_v1(
        const double* candidate_xyz, std::int32_t candidate_count,
        double self_x, double self_y, double self_z,
        double threat_x, double threat_y, double threat_z,
        const double* obstacle_aabbs, std::int32_t obstacle_count,
        double min_clearance) noexcept {
    if (!valid_input(candidate_xyz, candidate_count) || !valid_input(obstacle_aabbs, obstacle_count)) {
        return kInvalidArgument;
    }
    const entity::FleeTargetInputs inputs{
        .candidate_xyz = candidate_xyz,
        .candidate_count = static_cast<std::size_t>(candidate_count),
        .self_x = self_x,
        .self_y = self_y,
        .self_z = self_z,
        .threat_x = threat_x,
        .threat_y = threat_y,
        .threat_z = threat_z,
        .obstacle_aabbs = obstacle_aabbs,
        .obstacle_count = static_cast<std::size_t>(obstacle_count),
        .min_clearance = min_clearance,
    };
    return entity::sample_flee_target(inputs).candidate_index;
}

LATTICE_C_API std::int32_t lattice_home_target_v1(
        const double* candidate_xyz, std::int32_t candidate_count,
        double self_x, double self_y, double self_z,
        double home_x, double home_y, double home_z,
        const double* obstacle_aabbs, std::int32_t obstacle_count,
        double preferred_distance, double min_clearance) noexcept {
    if (!valid_input(candidate_xyz, candidate_count) || !valid_input(obstacle_aabbs, obstacle_count)) {
        return kInvalidArgument;
    }
    const entity::HomeTargetInputs inputs{
        .candidate_xyz = candidate_xyz,
        .candidate_count = static_cast<std::size_t>(candidate_count),
        .self_x = self_x,
        .self_y = self_y,
        .self_z = self_z,
        .home_x = home_x,
        .home_y = home_y,
        .home_z = home_z,
        .obstacle_aabbs = obstacle_aabbs,
        .obstacle_count = static_cast<std::size_t>(obstacle_count),
        .preferred_distance = preferred_distance,
        .min_clearance = min_clearance,
    };
    return entity::sample_home_target(inputs).candidate_index;
}

// Flags use uint8_t at the ABI. The caller also supplies candidate_count
// disjoint writable scratch bytes for the kernel's native bool array.
LATTICE_C_API std::int32_t lattice_water_target_v1(
        const double* candidate_xyz, const std::uint8_t* candidate_is_water, std::int32_t candidate_count,
        double self_x, double self_y, double self_z, std::int32_t prefer_water, void* water_scratch) noexcept {
    if (!valid_input(candidate_xyz, candidate_count) || !valid_input(candidate_is_water, candidate_count)
            || !valid_input(water_scratch, candidate_count)) {
        return kInvalidArgument;
    }
    const bool* water_flags = nullptr;
    if (candidate_count > 0) {
        auto* decoded = ::new (water_scratch) bool[static_cast<std::size_t>(candidate_count)];
        std::copy_n(candidate_is_water, candidate_count, decoded);
        water_flags = decoded;
    }
    const entity::WaterTargetInputs inputs{
        .candidate_xyz = candidate_xyz,
        .candidate_count = static_cast<std::size_t>(candidate_count),
        .candidate_is_water = water_flags,
        .self_x = self_x,
        .self_y = self_y,
        .self_z = self_z,
        .prefer_water = prefer_water != 0,
    };
    return entity::sample_water_target(inputs).candidate_index;
}
