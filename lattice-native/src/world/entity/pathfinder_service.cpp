#include "lattice/pathfinder_service.h"

#include <atomic>
#include <deque>
#include <limits>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <unordered_map>
#include <utility>

namespace lattice::pathfinder_service {
namespace pf = world::entity;
namespace {
constexpr std::size_t kMaxInvalidationLog = 4096;

struct MirrorInvalidationLog {
    std::mutex mutex;
    bool retired = false;
    std::uint64_t base_generation = 0;
    std::deque<std::uint64_t> keys;
    std::uint64_t generation() const noexcept { return base_generation + keys.size(); }
};

struct ThreadStateMirror {
    pf::PathfinderStateMirror mirror{};
    std::shared_ptr<MirrorInvalidationLog> log{};
    std::uint64_t generation = 0;
};

std::mutex registry_mutex;
std::unordered_map<std::int64_t, std::shared_ptr<MirrorInvalidationLog>> logs;
std::int64_t next_generation = 1;
std::atomic<std::uint64_t> retire_count{0}, reject_count{0}, clear_count{0};
thread_local ThreadStateMirror state{};
thread_local bool legacy_refresh = false;

std::shared_ptr<MirrorInvalidationLog> find_log(std::int64_t world) {
    std::lock_guard lock(registry_mutex);
    const auto it = logs.find(world);
    return it == logs.end() ? nullptr : it->second;
}

void clear_thread() {
    pf::PathfinderStateMirror{}.sections.swap(state.mirror.sections);
    state.mirror.world_key = 0;
    state.log.reset();
    state.generation = 0;
    clear_count.fetch_add(1, std::memory_order_relaxed);
}

void clear_retired() {
    if (!state.log) return;
    bool retired;
    {
        std::lock_guard lock(state.log->mutex);
        retired = state.log->retired;
    }
    if (retired) clear_thread();
}

void replay(const MirrorInvalidationLog& log) {
    const auto current = log.generation();
    if (state.generation == current) return;
    if (state.generation < log.base_generation) {
        state.mirror.sections.clear();
    } else {
        for (auto i = static_cast<std::size_t>(state.generation - log.base_generation);
                i < log.keys.size(); ++i) {
            state.mirror.sections.erase(log.keys[i]);
        }
    }
    state.generation = current;
}

std::int64_t encode(const pf::PathfinderOutput& output) {
    const auto length = static_cast<std::uint64_t>(output.path_length);
    const auto target = static_cast<std::uint64_t>(static_cast<std::uint32_t>(output.target_index));
    return static_cast<std::int64_t>((target << 33)
            | (static_cast<std::uint64_t>(output.reached_target) << 32) | length);
}
} // namespace

std::int64_t create_world() {
    std::lock_guard lock(registry_mutex);
    if (next_generation == 0) throw std::overflow_error("lattice pathfinder: world generation exhausted");
    const auto generation = next_generation;
    logs.emplace(generation, std::make_shared<MirrorInvalidationLog>());
    next_generation = generation == std::numeric_limits<std::int64_t>::max() ? 0 : generation + 1;
    return generation;
}

void retire_world(std::int64_t world) {
    std::lock_guard registry_lock(registry_mutex);
    const auto it = logs.find(world);
    if (it == logs.end()) return;
    {
        std::lock_guard log_lock(it->second->mutex);
        it->second->retired = true;
        it->second->keys.clear();
    }
    logs.erase(it);
    retire_count.fetch_add(1, std::memory_order_relaxed);
}

void legacy_refresh_for_benchmark(bool enabled) { legacy_refresh = enabled; }

bool refresh(std::int64_t world) {
    if (legacy_refresh) {
        // Preserve the old benchmark control; production uses retirement admission below.
        if (state.mirror.world_key != world || !state.log) {
            state.log = find_log(world);
            if (!state.log) return false;
        }
        if (state.mirror.world_key != world) {
            state.mirror.world_key = world;
            state.mirror.sections.clear();
            std::lock_guard lock(state.log->mutex);
            state.generation = state.log->generation();
            return true;
        }
        std::lock_guard lock(state.log->mutex);
        replay(*state.log);
        return true;
    }
    if (state.mirror.world_key != world || !state.log) {
        clear_retired();
        auto log = find_log(world);
        if (!log) {
            reject_count.fetch_add(1, std::memory_order_relaxed);
            return false;
        }
        clear_thread();
        state.log = std::move(log);
        state.mirror.world_key = world;
    }
    std::unique_lock lock(state.log->mutex);
    if (state.log->retired) {
        lock.unlock();
        clear_thread();
        reject_count.fetch_add(1, std::memory_order_relaxed);
        return false;
    }
    replay(*state.log);
    return true;
}

void invalidate(std::int64_t world, int x, int y, int z) {
    const auto log = find_log(world);
    if (!log) {
        reject_count.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    const auto key = pf::pathfinder_mirror_section_key(x, y, z);
    std::lock_guard lock(log->mutex);
    if (log->retired) {
        reject_count.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    // Repeated section keys cannot be coalesced across a reader's refresh.
    log->keys.push_back(key);
    while (log->keys.size() > kMaxInvalidationLog) {
        log->keys.pop_front();
        ++log->base_generation;
    }
}

bool covers(std::int64_t world, int x, int y, int z, int sx, int sy, int sz) {
    return refresh(world) && pf::state_mirror_covers(state.mirror, world, x, y, z, sx, sy, sz);
}

std::array<std::int64_t, 7> diagnostics() {
    clear_retired();
    std::array<std::int64_t, 7> values{};
    {
        std::lock_guard lock(registry_mutex);
        values[0] = static_cast<std::int64_t>(logs.size());
    }
    values[1] = static_cast<std::int64_t>(state.mirror.sections.size());
    values[2] = values[1] * static_cast<std::int64_t>(sizeof(pf::PathfinderStateMirrorSection));
    if (state.log) {
        std::lock_guard lock(state.log->mutex);
        values[3] = static_cast<std::int64_t>(state.log->keys.size());
    }
    values[4] = static_cast<std::int64_t>(retire_count.load(std::memory_order_relaxed));
    values[5] = static_cast<std::int64_t>(reject_count.load(std::memory_order_relaxed));
    values[6] = static_cast<std::int64_t>(clear_count.load(std::memory_order_relaxed));
    return values;
}

std::int64_t search_flat(const pf::PathfinderInputs& inputs, int* out) {
    thread_local pf::PathfinderScratch scratch{};
    pf::PathfinderOutput output{};
    output.coords = out + 3;
    output.capacity_nodes = inputs.config.max_visited_nodes;
    return pf::find_path_into(inputs, output, scratch) ? encode(output) : 0;
}

std::int64_t search_snapshot(std::int64_t world, const pf::PathfinderInputs& inputs,
        const pf::PathfinderStateSnapshot& snapshot, bool legacy_order, int* out) {
    thread_local pf::PathfinderScratch scratch{};
    pf::PathfinderOutput output{};
    output.coords = out + 3;
    output.capacity_nodes = inputs.config.max_visited_nodes;
    const bool ok = legacy_order
        ? (pf::store_pathfinder_state_snapshot(state.mirror, world, snapshot),
           pf::find_path_from_state_snapshot_into(inputs, snapshot, output, scratch))
        : pf::find_path_from_state_snapshot_and_store_into(state.mirror, world, inputs, snapshot, output, scratch);
    return ok ? encode(output) : 0;
}

std::int64_t search_mirror(std::int64_t world, const pf::PathfinderInputs& inputs, int* out) {
    thread_local pf::PathfinderScratch scratch{};
    pf::PathfinderOutput output{};
    output.coords = out + 3;
    output.capacity_nodes = inputs.config.max_visited_nodes;
    const bool ok = pf::find_path_from_state_mirror_into(inputs, state.mirror, world, output, scratch);
    out[0] = static_cast<int>(scratch.nodes.size());
    return ok ? encode(output) : 0;
}
} // namespace lattice::pathfinder_service
