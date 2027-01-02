#pragma once

#include "lattice/c_api.h"
#include <cstdint>

// All lengths/capacities are element counts, except scratch_bytes. Offsets has
// section_count+1 monotonically increasing word offsets, starting at zero and
// ending at storage_word_count. Empty ranges represent null/default sections.
// With sections present, bits and masks are required even for zero candidates.
// All buffers are borrowed synchronously. Output and scratch must be disjoint
// from inputs and each other; acceptable and accepted_count must be disjoint.
// Scratch is 8-byte aligned and contains 16 bytes per section: a private native
// pointer table and size_t lengths. Neither table is part of the wire layout.
// Coordinates use the existing core's normal finite block-coordinate domain,
// including a representable int32_t (floor(y)-section_base_y).
// Returns 0 on success, -1 for invalid arguments/layout, -2 for short capacity.
// No output is written on error; success writes only ceil(candidate_count/64)
// bitmap words and one accepted count. Bits outside candidate_count are zero.
LATTICE_C_API std::int32_t lattice_spawn_filter_v1(
        const double* candidate_xyz, std::uint64_t candidate_values, std::int32_t candidate_count,
        const double* candidate_dims, std::uint64_t dimension_values,
        const std::uint64_t* storage_words, std::uint64_t storage_word_count,
        const std::uint64_t* section_offsets, std::uint64_t offset_count,
        const std::int32_t* section_bits, std::uint64_t bit_count,
        const std::uint64_t* section_masks, std::uint64_t mask_words,
        std::int32_t section_count, std::int32_t section_base_y,
        const double* entity_aabbs, std::uint64_t entity_values, std::int32_t entity_count,
        const double* player_xyz, std::uint64_t player_values, std::int32_t player_count,
        double max_spawn_distance_sq,
        std::uint64_t* acceptable, std::uint64_t acceptable_capacity,
        void* scratch, std::uint64_t scratch_bytes, std::int32_t* accepted_count) noexcept;
