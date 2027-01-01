#ifndef BOREALIUM_COMMON_H
#define BOREALIUM_COMMON_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#define BOREALIUM_ABI_VERSION 1u

/* Exact Sodium 0.9.2 CompactChunkVertex layout (20 bytes per vertex, 80 bytes per quad). */
typedef struct __attribute__((packed)) {
    uint32_t pos_hi;        /* 3x10-bit high bits of 20-bit quantized XYZ */
    uint32_t pos_lo;        /* 3x10-bit low bits of 20-bit quantized XYZ */
    uint32_t color;         /* RGBA8 packed */
    uint32_t tex;           /* 2x16-bit (15-bit UV + 1-bit bias sign) */
    uint32_t light_and_data;/* blockLight(8), skyLight(8), material(8), sectionIdx(8) */
} BorealiumSodiumVertex;

/* Tight per-section local AABB (quantized in [0..16] local coordinates, 1/16th block precision). */
typedef struct {
    float min_x, min_y, min_z;
    float max_x, max_y, max_z;
    uint32_t quad_count_before;
    uint32_t quad_count_after;
    uint32_t merged_quads;
    uint32_t degenerate_culled;
} BorealiumSectionBounds;

/* Apple Silicon / host CPU & GPU hardware profile. */
typedef struct {
    uint32_t abi_version;
    uint32_t total_cores;
    uint32_t p_cores;
    uint32_t e_cores;
    uint32_t p_core_mask_lo;
    uint32_t p_core_mask_hi;
    uint32_t e_core_mask_lo;
    uint32_t e_core_mask_hi;
    uint8_t  is_arm64;
    uint8_t  is_apple_silicon;
    uint8_t  has_neon;
    uint8_t  is_uma;
    char     soc_name[64];
} BorealiumHwInfo;

#endif /* BOREALIUM_COMMON_H */
