#include "lattice/c_api.h"
#include "world/entity/entity_query.hpp"

#include <cstddef>
#include <cstdint>

// A nonnegative result is the number of matches. -1 is reserved for an
// unavailable backend at lookup time, and -2 indicates invalid arguments.
// The caller provides entity_count rows at the core's column strides,
// allowed_type_count type IDs, and output_capacity result slots. If distances
// are present, their capacity is doubled for a sorted query to hold ordinals.
LATTICE_C_API std::int32_t lattice_entity_query_v1(
        double query_min_x, double query_min_y, double query_min_z,
        double query_max_x, double query_max_y, double query_max_z,
        const std::int32_t* entity_ids, const std::int32_t* entity_type_ids,
        const double* positions, const double* aabbs,
        const std::uint8_t* alive, const std::uint8_t* spectator, std::int32_t entity_count,
        const std::int32_t* allowed_type_ids, std::int32_t allowed_type_count,
        std::int32_t predicate_kind, std::int32_t excluded_entity_id,
        std::int32_t sort_by_distance, std::int32_t max_results,
        double ref_x, double ref_y, double ref_z,
        std::int32_t* output_ids, double* output_distances, std::int32_t output_capacity) noexcept {
    namespace entity = lattice::world::entity;
    const bool sorted = sort_by_distance != 0;
    if (entity_count < 0 || allowed_type_count < 0 || max_results < 0 || output_capacity < 0
            || (allowed_type_count > 0 && !allowed_type_ids)
            || (entity_count > 0 && (!entity_ids || !entity_type_ids || !positions || !aabbs || !alive || !spectator))
            || (output_capacity > 0 && (!output_ids || (sorted && !output_distances)))) {
        return -2;
    }

    const entity::EntityQueryInputs inputs{
        query_min_x, query_min_y, query_min_z,
        query_max_x, query_max_y, query_max_z,
        entity_ids, entity_type_ids, positions, aabbs, alive, spectator, static_cast<std::size_t>(entity_count),
        allowed_type_ids, static_cast<std::size_t>(allowed_type_count),
        static_cast<entity::EntityPredicateKind>(predicate_kind), excluded_entity_id, sorted,
        static_cast<std::size_t>(max_results), ref_x, ref_y, ref_z,
    };
    return static_cast<std::int32_t>(entity::query_entities(
        inputs, output_ids, output_distances, static_cast<std::size_t>(output_capacity)));
}
