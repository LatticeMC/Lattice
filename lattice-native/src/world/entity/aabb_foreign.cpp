#include "lattice/c_api.h"
#include "world/entity/aabb_query.hpp"

// The caller validates the array capacities and counts before passing pointers.
LATTICE_C_API void lattice_aabb_scan_v1(
        const double* query_aabbs, std::int32_t query_count,
        const double* entity_aabbs, std::int32_t entity_count, std::int32_t entity_stride,
        std::uint64_t* visibility, std::int32_t entities_soa) noexcept {
    namespace entity = lattice::world::entity;
    const auto queries = static_cast<std::size_t>(query_count);
    const auto entities = static_cast<std::size_t>(entity_count);
    if (entities_soa != 0) {
        entity::aabb_scan_soa(query_aabbs, queries, entity_aabbs, entities,
                             static_cast<std::size_t>(entity_stride), visibility);
    } else {
        entity::aabb_scan(query_aabbs, queries, entity_aabbs, entities, visibility);
    }
}
