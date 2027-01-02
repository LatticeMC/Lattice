#include "world/entity/spawn_filter_foreign.hpp"
#include "world/entity/spawn_filter.hpp"

#include <cstddef>
#include <limits>
#include <new>
#include <type_traits>

namespace {
static_assert(sizeof(double) == 8 && std::numeric_limits<double>::is_iec559);
static_assert(std::is_same_v<std::int32_t, int>);
static_assert(sizeof(const std::uint64_t*) == 8 && alignof(const std::uint64_t*) <= 8);
static_assert(sizeof(std::size_t) == 8 && alignof(std::size_t) <= 8);

bool present(const void* pointer, std::uint64_t count) noexcept {
    return count == 0 || pointer != nullptr;
}

bool aligned(const void* pointer, std::uintptr_t alignment) noexcept {
    return reinterpret_cast<std::uintptr_t>(pointer) % alignment == 0;
}
} // namespace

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
        void* scratch, std::uint64_t scratch_bytes, std::int32_t* accepted_count) noexcept {
    if (candidate_count < 0 || section_count < 0 || entity_count < 0 || player_count < 0
            || !accepted_count || !aligned(accepted_count, 4)) return -1;
    const auto n = static_cast<std::uint64_t>(candidate_count);
    const auto sc = static_cast<std::uint64_t>(section_count);
    const auto ec = static_cast<std::uint64_t>(entity_count);
    const auto pc = static_cast<std::uint64_t>(player_count);
    const auto bitmap_words = (n + 63) / 64;
    if (candidate_values < n * 3 || (candidate_dims && dimension_values < n * 2)
            || entity_values < ec * 6 || player_values < pc * 3
            || acceptable_capacity < bitmap_words
            || (sc && (offset_count < sc + 1 || bit_count < sc || mask_words < sc * 4
                    || scratch_bytes < sc * 16))) return -2;
    if (!present(candidate_xyz, n) || !present(entity_aabbs, ec) || !present(player_xyz, pc)
            || !present(acceptable, bitmap_words) || !present(storage_words, storage_word_count)
            || (sc && (!section_offsets || !section_bits || !section_masks || !scratch))
            || !aligned(candidate_xyz, 8) || !aligned(candidate_dims, 8)
            || !aligned(entity_aabbs, 8) || !aligned(player_xyz, 8)
            || !aligned(acceptable, 8) || !aligned(storage_words, 8)
            || !aligned(section_offsets, 8) || !aligned(section_bits, 4)
            || !aligned(section_masks, 8) || !aligned(scratch, 8)) return -1;
    if (storage_word_count > static_cast<std::uint64_t>(
            std::numeric_limits<std::ptrdiff_t>::max()) / sizeof(std::uint64_t)) return -1;
    if (sc) {
        if (section_offsets[0] != 0 || section_offsets[sc] != storage_word_count) return -1;
        for (std::uint64_t s = 0; s < sc; ++s) {
            if (section_offsets[s] > section_offsets[s + 1]
                    || section_offsets[s + 1] > storage_word_count) return -1;
            // The reused packed core multiplies each section length by up to 64.
            if (section_offsets[s + 1] - section_offsets[s]
                    > std::numeric_limits<std::size_t>::max() / 64) return -1;
        }
    }

    using WordPointer = const std::uint64_t*;
    WordPointer* pointers = nullptr;
    std::size_t* lengths = nullptr;
    if (sc) {
        pointers = ::new (scratch) WordPointer[static_cast<std::size_t>(sc)];
        auto* length_memory = static_cast<std::byte*>(scratch) + sc * 8;
        lengths = ::new (length_memory) std::size_t[static_cast<std::size_t>(sc)];
        for (std::size_t s = 0; s < sc; ++s) {
            lengths[s] = static_cast<std::size_t>(section_offsets[s + 1] - section_offsets[s]);
            pointers[s] = lengths[s] == 0 ? nullptr : storage_words + section_offsets[s];
        }
    }
    lattice::world::entity::SpawnFilterInputs input{};
    input.candidate_xyz = candidate_xyz;
    input.candidate_count = static_cast<std::size_t>(n);
    input.candidate_dims = candidate_dims;
    input.section_storages = pointers;
    input.section_storage_lens = lengths;
    input.section_element_bits = section_bits;
    input.section_pass_masks = section_masks;
    input.section_count = static_cast<std::size_t>(sc);
    input.section_base_y = section_base_y;
    input.entity_aabbs = entity_aabbs;
    input.entity_count = static_cast<std::size_t>(ec);
    input.player_xyz = player_xyz;
    input.player_count = static_cast<std::size_t>(pc);
    input.max_spawn_distance_sq = max_spawn_distance_sq;
    *accepted_count = static_cast<std::int32_t>(
            lattice::world::entity::filter_spawn_candidates(input, acceptable));
    return 0;
}
