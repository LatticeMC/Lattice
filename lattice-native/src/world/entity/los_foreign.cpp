#include "lattice/c_api.h"
#include "world/entity/los.hpp"

#include <cstddef>
#include <cstdint>
#include <limits>

namespace {

namespace entity = lattice::world::entity;

static_assert(sizeof(double) == 8 && std::numeric_limits<double>::is_iec559);

} // namespace

// Pointers are borrowed for the duration of these calls. Mask dimensions are
// positive, their product and sum + 1 fit int32_t, and min > INT32_MIN and
// min + size <= INT32_MAX on each axis. The mask is read-only and cells are
// x-fastest, then z, then y. Nonzero is solid.
LATTICE_C_API std::uint8_t lattice_los_check_single_v1(
        double from_x, double from_y, double from_z, double to_x, double to_y, double to_z,
        const std::int8_t* solid_mask,
        std::int32_t min_x, std::int32_t min_y, std::int32_t min_z,
        std::int32_t size_x, std::int32_t size_y, std::int32_t size_z) noexcept {
    const entity::LosInputs inputs{
        &from_x, &from_y, &from_z, &to_x, &to_y, &to_z, 1, solid_mask,
        min_x, min_y, min_z, size_x, size_y, size_z,
    };
    return static_cast<std::uint8_t>(entity::check_line_of_sight(inputs, 0).has_line_of_sight);
}

// The caller supplies count doubles in each of six consecutive columns (from
// X/Y/Z then to X/Y/Z) and count writable result bytes. Each result is 0 or 1.
LATTICE_C_API void lattice_los_check_batch_v1(
        const double* coordinates, std::int32_t count, const std::int8_t* solid_mask,
        std::int32_t min_x, std::int32_t min_y, std::int32_t min_z,
        std::int32_t size_x, std::int32_t size_y, std::int32_t size_z,
        std::uint8_t* results) noexcept {
    if (count <= 0) return;
    const auto stride = static_cast<std::size_t>(count);
    const entity::LosInputs inputs{
        coordinates, coordinates + stride, coordinates + 2 * stride,
        coordinates + 3 * stride, coordinates + 4 * stride, coordinates + 5 * stride,
        stride, solid_mask, min_x, min_y, min_z, size_x, size_y, size_z,
    };
    for (std::size_t i = 0; i < stride; ++i) {
        results[i] = static_cast<std::uint8_t>(entity::check_line_of_sight(inputs, i).has_line_of_sight);
    }
}
