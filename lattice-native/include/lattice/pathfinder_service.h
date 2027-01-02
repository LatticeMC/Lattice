#pragma once

#include <array>
#include <cstdint>

#include "world/entity/pathfinder.hpp"

namespace lattice::pathfinder_service {

// All transports share these functions, including the per-thread admitted mirror.
std::int64_t create_world();
void retire_world(std::int64_t generation);
void invalidate(std::int64_t generation, int x, int y, int z);
bool refresh(std::int64_t generation);
bool covers(std::int64_t generation, int x, int y, int z, int sx, int sy, int sz);
std::array<std::int64_t, 7> diagnostics();
void legacy_refresh_for_benchmark(bool enabled);

// Snapshot/mirror callers must refresh before borrowing input/output buffers.
// Retire may let an already admitted synchronous call finish.
std::int64_t search_flat(const world::entity::PathfinderInputs& inputs, int* output);
std::int64_t search_snapshot(std::int64_t generation,
        const world::entity::PathfinderInputs& inputs,
        const world::entity::PathfinderStateSnapshot& snapshot, bool legacy_order, int* output);
std::int64_t search_mirror(std::int64_t generation,
        const world::entity::PathfinderInputs& inputs, int* output);

// C ABI v1 config layout; no C++ object layout crosses the foreign boundary.
// i[0..8]: region min/size/start xyz; [9..16]: target count, max nodes,
// reach, entity width/height, max fall, malus count, level min Y;
// [17..20]: flags, mob block xyz; [21..27]: state min/size xyz, descriptors;
// [28]: legacy snapshot order. Flags: fences, ignore rails, float, amphibious,
// pass doors, open doors in bits 0..5. f: max range, max step, jump, bb width.
inline constexpr int kConfigInts = 29;
inline constexpr int kConfigFloats = 4;

} // namespace lattice::pathfinder_service
