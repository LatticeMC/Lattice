#include <cstdint>

#include "lattice/c_api.h"
#include "world/entity/visibility_scan.hpp"

// XYZ inputs have three doubles per position. The caller supplies one range
// per entity and entity_count * row_longs(player_count) output words.
LATTICE_C_API void lattice_visibility_scan_v1(
        const double* entity_xyz, const double* entity_range_sq, std::uint32_t entity_count,
        const double* player_xyz, std::uint32_t player_count,
        std::uint64_t* visibility) noexcept {
    lattice::world::entity::scan(entity_xyz, entity_range_sq, entity_count,
                                player_xyz, player_count, visibility);
}
