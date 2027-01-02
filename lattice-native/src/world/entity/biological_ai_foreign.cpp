#include "lattice/c_api.h"
#include "world/entity/biological_ai.hpp"

#include <cstddef>
#include <cstdint>
#include <limits>
#include <new>
#include <type_traits>

namespace {

namespace ba = lattice::world::entity;

// V1 uses native-endian IEEE binary32 and fixed-width integers, never C++ bools
// or enums on the wire. State is [health, energy, aggression, range, danger];
// the custom profile is the ten fields in BiologicalAiProfile declaration order.
struct StimulusV1 {
    std::int32_t kind;
    float distance;
    float strength;
    std::uint32_t flags;
};

struct DecisionV1 {
    std::int32_t action;
    std::int32_t stimulus_index;
    float urgency;
    float move_speed;
    float desired_range;
};

static_assert(sizeof(float) == 4 && alignof(float) == 4 && std::numeric_limits<float>::is_iec559);
static_assert(sizeof(std::int32_t) == 4 && alignof(std::int32_t) == 4);
static_assert(sizeof(std::uint32_t) == 4 && alignof(std::uint32_t) == 4);
static_assert(std::is_standard_layout_v<StimulusV1>);
static_assert(sizeof(StimulusV1) == 16 && alignof(StimulusV1) == 4);
static_assert(offsetof(StimulusV1, kind) == 0 && offsetof(StimulusV1, distance) == 4);
static_assert(offsetof(StimulusV1, strength) == 8 && offsetof(StimulusV1, flags) == 12);
static_assert(std::is_standard_layout_v<DecisionV1>);
static_assert(sizeof(DecisionV1) == 20 && alignof(DecisionV1) == 4);
static_assert(offsetof(DecisionV1, action) == 0 && offsetof(DecisionV1, stimulus_index) == 4);
static_assert(offsetof(DecisionV1, urgency) == 8 && offsetof(DecisionV1, move_speed) == 12);
static_assert(offsetof(DecisionV1, desired_range) == 16);

// Java reserves 16 bytes per decoded stimulus, aligned to four bytes. Refuse
// compilation if the internal type ever outgrows that private scratch contract.
static_assert(sizeof(ba::BiologicalStimulus) == 16 && alignof(ba::BiologicalStimulus) == 4);
static_assert(std::is_trivially_destructible_v<ba::BiologicalStimulus>);

bool aligned(const void* pointer) noexcept {
    return pointer != nullptr && reinterpret_cast<std::uintptr_t>(pointer) % 4 == 0;
}

ba::BiologicalStimulusKind decode_kind(std::int32_t kind) noexcept {
    switch (kind) {
    case 0: return ba::BiologicalStimulusKind::threat;
    case 1: return ba::BiologicalStimulusKind::prey;
    case 2: return ba::BiologicalStimulusKind::food;
    default: return ba::BiologicalStimulusKind::curiosity;
    }
}

ba::BiologicalSpecies decode_species(std::int32_t species) noexcept {
    switch (species) {
    case 1: return ba::BiologicalSpecies::sheep;
    case 2: return ba::BiologicalSpecies::pig;
    case 3: return ba::BiologicalSpecies::cow;
    case 4: return ba::BiologicalSpecies::chicken;
    case 5: return ba::BiologicalSpecies::rabbit;
    case 6: return ba::BiologicalSpecies::bee;
    case 7: return ba::BiologicalSpecies::goat;
    case 8: return ba::BiologicalSpecies::armadillo;
    case 9: return ba::BiologicalSpecies::camel;
    case 10: return ba::BiologicalSpecies::frog;
    case 11: return ba::BiologicalSpecies::turtle;
    case 12: return ba::BiologicalSpecies::axolotl;
    case 13: return ba::BiologicalSpecies::sniffer;
    case 14: return ba::BiologicalSpecies::llama;
    case 15: return ba::BiologicalSpecies::panda;
    case 16: return ba::BiologicalSpecies::ocelot;
    case 17: return ba::BiologicalSpecies::wolf;
    case 18: return ba::BiologicalSpecies::cat;
    case 19: return ba::BiologicalSpecies::fox;
    default: return ba::BiologicalSpecies::generic;
    }
}

std::int32_t encode_action(ba::BiologicalAction action) noexcept {
    switch (action) {
    case ba::BiologicalAction::idle: return 0;
    case ba::BiologicalAction::wander: return 1;
    case ba::BiologicalAction::rest: return 2;
    case ba::BiologicalAction::flee: return 3;
    case ba::BiologicalAction::pursue: return 4;
    case ba::BiologicalAction::eat: return 5;
    case ba::BiologicalAction::investigate: return 6;
    }
    return 0;
}

} // namespace

// All pointers are borrowed synchronously; no callbacks or retained pointers.
// species == -1 selects the supplied custom profile; all other values use the
// same species decoding as JNI (including GENERIC == 0). state_flags bits 0..5
// are fire/attack/consume/shelter/idle/path. Stimulus flags are visible=1,
// reachable=2. Zero count permits null stimuli and scratch. Otherwise scratch
// must be disjoint writable storage of at least count*16 bytes, aligned to 4.
// state/profile/output hold respectively 5/10/5 four-byte words; output must
// not overlap the input or scratch regions. Returns 0, or -1 for bad arguments.
LATTICE_C_API std::int32_t lattice_biological_ai_decide_v1(
        std::int32_t species, const float* state, std::uint32_t state_flags,
        const float* profile_values, const StimulusV1* stimuli, std::int32_t stimulus_count,
        void* stimulus_scratch, std::uint64_t scratch_bytes, DecisionV1* output) noexcept {
    if (!aligned(state) || !aligned(output) || stimulus_count < 0
            || (species == -1 && !aligned(profile_values))) {
        return -1;
    }
    const auto count = static_cast<std::uint64_t>(stimulus_count);
    if (count > std::numeric_limits<std::size_t>::max() / sizeof(ba::BiologicalStimulus)
            || scratch_bytes < count * sizeof(ba::BiologicalStimulus)
            || (count > 0 && (!aligned(stimuli) || !aligned(stimulus_scratch)))) {
        return -1;
    }

    ba::BiologicalStimulus* decoded = nullptr;
    if (count > 0) {
        // Non-allocating placement new[] starts the array lifetime in caller
        // storage. This neither invokes the heap allocator nor adds a cookie.
        decoded = ::new (stimulus_scratch) ba::BiologicalStimulus[static_cast<std::size_t>(count)];
        for (std::size_t i = 0; i < static_cast<std::size_t>(count); ++i) {
            decoded[i] = ba::BiologicalStimulus{
                decode_kind(stimuli[i].kind), stimuli[i].distance, stimuli[i].strength,
                (stimuli[i].flags & 1U) != 0, (stimuli[i].flags & 2U) != 0,
            };
        }
    }
    const ba::BiologicalAiInputs inputs{
        .entity = {
            state[0], state[1], state[2], state[3],
            (state_flags & 1U) != 0, (state_flags & 2U) != 0, (state_flags & 4U) != 0,
        },
        .environment = {
            state[4], (state_flags & 8U) != 0, (state_flags & 16U) != 0, (state_flags & 32U) != 0,
        },
        .stimuli = decoded,
        .stimulus_count = static_cast<std::size_t>(count),
    };
    ba::BiologicalDecision decision;
    if (species == -1) {
        const ba::BiologicalAiProfile profile{
            profile_values[0], profile_values[1], profile_values[2], profile_values[3], profile_values[4],
            profile_values[5], profile_values[6], profile_values[7], profile_values[8], profile_values[9],
        };
        decision = ba::decide_biological_action(inputs, profile);
    } else {
        decision = ba::decide_biological_action(decode_species(species), inputs);
    }
    *output = DecisionV1{
        encode_action(decision.action), decision.stimulus_index,
        decision.urgency, decision.move_speed, decision.desired_range,
    };
    return 0;
}
