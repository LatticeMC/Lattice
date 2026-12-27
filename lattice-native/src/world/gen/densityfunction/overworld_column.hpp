#pragma once

#include <cstdint>
#include "lattice/c_api.h"

namespace lattice::world::gen::densityfunction {

inline constexpr int overworld_plane = 5 * 49;
inline constexpr int overworld_inputs = 10 * overworld_plane + 2;
inline constexpr int overworld_outputs = 4 * 48 * 128;

// X and Y are shared by the four adjacent Z lanes. Keep Java's lerp order.
template<class Row>
inline void overworld_column(const double* planes, double* out, Row row) noexcept {
    constexpr int plane = overworld_plane;
    const auto lerp = [](double t, double a, double b) { return a + t * (b - a); };
    for (int cz = 0; cz < 4; ++cz) {
        for (int cy = 0; cy < 48; ++cy) {
            const double* base = planes + cz * 49 + cy;
            for (int x = 0; x < 4; ++x) {
                double edge[5][4];
                for (int s = 0; s < 5; ++s) {
                    const double* a = base + 2 * plane * s;
                    for (int j = 0; j < 4; ++j) {
                        const int i = (j / 2) * 49 + (j % 2);
                        edge[s][j] = lerp(x * 0.25, a[i], a[i + plane]);
                    }
                }
                for (int y = 7; y >= 0; --y) {
                    double lo[5], hi[5];
                    for (int s = 0; s < 5; ++s) {
                        lo[s] = lerp(y * 0.125, edge[s][0], edge[s][1]);
                        hi[s] = lerp(y * 0.125, edge[s][2], edge[s][3]);
                    }
                    row(lo, hi, out + (7 - y) * 16 + x * 4);
                }
            }
            out += 128;
        }
    }
}

void overworld_column_avx2(const double* planes, double* out) noexcept;

} // namespace lattice::world::gen::densityfunction

LATTICE_C_API std::int32_t lattice_density_overworld_column_v1(
    const double* planes, std::int32_t inputs, double* out, std::int32_t capacity) noexcept;
