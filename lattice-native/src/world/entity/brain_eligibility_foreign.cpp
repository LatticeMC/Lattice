#include "lattice/c_api.h"
#include "world/entity/brain_eligibility.hpp"

#include <cstddef>
#include <cstdint>
#include <span>
#include <type_traits>

namespace {

namespace be = lattice::world::entity;

static_assert(std::is_same_v<std::int32_t, int>);

std::span<std::uint64_t> behavior_bitmap(std::uint64_t* bits, std::size_t behavior_count) noexcept {
    return {bits, behavior_count / 64U + (behavior_count % 64U != 0U)};
}

} // namespace

// The caller validates lengths, indices, CSR offsets and statuses. Each bit
// plane holds entity_count * memory_word_count words; output holds ceil(behaviors / 64).
LATTICE_C_API void lattice_brain_evaluate_csr_v1(
        std::uint32_t entity_count, std::uint32_t memory_type_count,
        std::uint32_t memory_word_count, std::uint32_t behavior_count,
        const std::uint64_t* registered_memory_bits, const std::uint64_t* present_memory_bits,
        const std::int32_t* behavior_entity_indices, const std::int32_t* requirement_offsets,
        const std::int32_t* requirement_memory_ids, const std::uint8_t* requirement_statuses,
        std::uint64_t* output_eligible_bits) noexcept {
    if (behavior_count == 0U) return;
    const be::BrainEligibilityBatch batch{
        registered_memory_bits, present_memory_bits, entity_count, memory_type_count, memory_word_count,
        behavior_entity_indices, requirement_offsets, requirement_memory_ids, requirement_statuses, behavior_count,
    };
    be::evaluate_brain_eligibility(batch, behavior_bitmap(output_eligible_bits, behavior_count));
}

// Prepared packed batches have the same entity planes and output layout. Each
// requirement mask holds behavior_count * memory_word_count words.
LATTICE_C_API void lattice_brain_evaluate_packed_v1(
        std::uint32_t entity_count, std::uint32_t memory_word_count, std::uint32_t behavior_count,
        const std::uint64_t* registered_memory_bits, const std::uint64_t* present_memory_bits,
        const std::int32_t* behavior_entity_indices, const std::uint64_t* required_registered_bits,
        const std::uint64_t* required_present_bits, const std::uint64_t* required_absent_bits,
        std::uint64_t* output_eligible_bits) noexcept {
    if (behavior_count == 0U) return;
    const be::BrainPackedEligibilityBatch batch{
        registered_memory_bits, present_memory_bits, entity_count, memory_word_count, behavior_entity_indices,
        required_registered_bits, required_present_bits, required_absent_bits, behavior_count,
    };
    be::evaluate_brain_eligibility_packed(batch, behavior_bitmap(output_eligible_bits, behavior_count));
}
