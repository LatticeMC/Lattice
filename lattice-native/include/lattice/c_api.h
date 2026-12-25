#pragma once

#ifdef __cplusplus
#define LATTICE_C_LINKAGE extern "C"
#else
#define LATTICE_C_LINKAGE extern
#endif

#if defined(_WIN32)
#define LATTICE_C_API LATTICE_C_LINKAGE __declspec(dllexport)
#else
#define LATTICE_C_API LATTICE_C_LINKAGE __attribute__((visibility("default")))
#endif
