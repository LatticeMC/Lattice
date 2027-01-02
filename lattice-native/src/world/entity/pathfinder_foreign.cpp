#include "lattice/c_api.h"
#include "lattice/pathfinder_service.h"

#include <algorithm>
#include <cstdint>
#include <limits>
#include <new>
#include <stdexcept>

namespace service = lattice::pathfinder_service;
namespace pf = lattice::world::entity;
static_assert(sizeof(int) == sizeof(std::int32_t));

namespace {
bool endpoint(std::int32_t min, std::int32_t size) {
    const auto end = static_cast<std::int64_t>(min) + size - 1;
    return size > 0 && end >= std::numeric_limits<std::int32_t>::min()
        && end <= std::numeric_limits<std::int32_t>::max();
}
bool expanded(std::int32_t min, std::int32_t size, std::int32_t entity_size) {
    return static_cast<std::int64_t>(min) - 1 >= std::numeric_limits<std::int32_t>::min()
        && static_cast<std::int64_t>(min) + size + entity_size - 1
            <= std::numeric_limits<std::int32_t>::max();
}
}

// Status: 0 success (including a search miss), -2 bad arguments, -3 allocation
// failure, -4 generation exhaustion. No C++ exception crosses the C boundary.
// All buffers are borrowed synchronously. No callbacks or retained addresses.
LATTICE_C_API std::int32_t lattice_pathfinder_abi_v1() noexcept { return 12; }

LATTICE_C_API std::int32_t lattice_pathfinder_create_world_v1(std::int64_t* output) noexcept {
    if (!output) return -2;
    try {
        *output = service::create_world();
        return 0;
    } catch (const std::overflow_error&) { return -4; }
      catch (const std::bad_alloc&) { return -3; }
      catch (...) { return -2; }
}

LATTICE_C_API std::int32_t lattice_pathfinder_retire_world_v1(std::int64_t world) noexcept {
    try { service::retire_world(world); return 0; }
    catch (...) { return -2; }
}

LATTICE_C_API std::int32_t lattice_pathfinder_invalidate_v1(
        std::int64_t world, std::int32_t x, std::int32_t y, std::int32_t z) noexcept {
    try { service::invalidate(world, x, y, z); return 0; }
    catch (const std::bad_alloc&) { return -3; }
    catch (...) { return -2; }
}

LATTICE_C_API std::int32_t lattice_pathfinder_covers_v1(std::int64_t world,
        std::int32_t x, std::int32_t y, std::int32_t z,
        std::int32_t sx, std::int32_t sy, std::int32_t sz) noexcept {
    try { return service::covers(world, x, y, z, sx, sy, sz) ? 1 : 0; }
    catch (const std::bad_alloc&) { return -3; }
    catch (...) { return -2; }
}

LATTICE_C_API std::int32_t lattice_pathfinder_diagnostics_v1(std::int64_t* output) noexcept {
    if (!output) return -2;
    try {
        const auto values = service::diagnostics();
        std::copy(values.begin(), values.end(), output);
        return 0;
    } catch (...) { return -2; }
}

// mode: 0 flat cells, 1 snapshot upload/search, 2 mirror search.
// Config sizes and indices are declared in pathfinder_service.h. The caller
// supplies complete arrays of the encoded dimensions/counts, and 3+3*maxNodes
// output ints. result receives the unchanged ABI-12 packed result.
LATTICE_C_API std::int32_t lattice_pathfinder_search_v1(
        std::int32_t mode, std::int64_t world,
        const std::int32_t* i, const float* f,
        const std::int8_t* types, const float* floors, const std::int32_t* cells,
        const std::int32_t* tx, const std::int32_t* ty, const std::int32_t* tz,
        const float* malus, std::int32_t* output, std::int64_t* result) noexcept {
    if (!i || !f || !tx || !ty || !tz || !malus || !output || !result
            || mode < 0 || mode > 2 || i[9] <= 0 || i[10] <= 0 || i[15] <= 0
            || f[0] <= 0.0F) return -2;
    for (int axis = 0; axis < 3; ++axis) {
        if (!endpoint(i[axis], i[axis + 3])) return -2;
        if (mode == 1 && !endpoint(i[axis + 21], i[axis + 24])) return -2;
    }
    if (mode == 0 && !types) return -2;
    if (mode != 0 && (i[12] <= 0 || i[13] <= 0)) return -2;
    if (mode == 1 && (!cells || !types || !floors || i[27] <= 0)) return -2;
    if (mode == 2 && (!expanded(i[0], i[3], i[12])
            || !expanded(i[1], i[4], i[13]) || !expanded(i[2], i[5], i[12]))) return -2;
    *result = 0;
    try {
        if (mode != 0 && !service::refresh(world)) return 0;
        pf::PathfinderInputs in{};
        in.path_types = mode == 0 ? types : nullptr;
        in.floor_levels = mode == 0 ? floors : nullptr;
        in.region_min_x = i[0]; in.region_min_y = i[1]; in.region_min_z = i[2];
        in.region_size_x = i[3]; in.region_size_y = i[4]; in.region_size_z = i[5];
        in.start_x = i[6]; in.start_y = i[7]; in.start_z = i[8];
        in.target_x = tx; in.target_y = ty; in.target_z = tz; in.target_count = i[9];
        in.config = pf::PathfinderConfig{f[0], i[10], i[11], 1.5F};
        in.entity_width = i[12]; in.entity_height = i[13]; in.max_fall_distance = i[14];
        in.pathfinding_malus = malus; in.pathfinding_malus_count = i[15];
        in.level_min_y = i[16];
        in.can_walk_over_fences = (i[17] & 1) != 0;
        in.mobs_ignore_rails = (i[17] & 2) != 0;
        in.can_float = (i[17] & 4) != 0;
        in.is_amphibious = (i[17] & 8) != 0;
        in.can_pass_doors = (i[17] & 16) != 0;
        in.can_open_doors = (i[17] & 32) != 0;
        in.mob_block_x = i[18]; in.mob_block_y = i[19]; in.mob_block_z = i[20];
        in.max_up_step = f[1]; in.mob_jump_height = f[2]; in.bb_width = f[3];
        if (mode == 0) {
            *result = service::search_flat(in, output);
        } else if (mode == 2) {
            *result = service::search_mirror(world, in, output);
        } else {
            pf::PathfinderStateSnapshot snapshot{};
            snapshot.cells = cells; snapshot.raw_path_types = types; snapshot.floor_heights = floors;
            snapshot.min_x = i[21]; snapshot.min_y = i[22]; snapshot.min_z = i[23];
            snapshot.size_x = i[24]; snapshot.size_y = i[25]; snapshot.size_z = i[26];
            snapshot.descriptor_count = i[27];
            *result = service::search_snapshot(world, in, snapshot, i[28] != 0, output);
        }
        return 0;
    } catch (const std::bad_alloc&) { return -3; }
      catch (...) { return -2; }
}
