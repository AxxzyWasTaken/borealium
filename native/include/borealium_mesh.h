#ifndef BOREALIUM_MESH_H
#define BOREALIUM_MESH_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>
#include "borealium_common.h"

#ifdef __cplusplus
extern "C" {
#endif

/* Exact Sodium 0.9.2 ModelQuadFacing ordinals. */
#define BOREALIUM_FACING_POS_X      0
#define BOREALIUM_FACING_POS_Y      1
#define BOREALIUM_FACING_POS_Z      2
#define BOREALIUM_FACING_NEG_X      3
#define BOREALIUM_FACING_NEG_Y      4
#define BOREALIUM_FACING_NEG_Z      5
#define BOREALIUM_FACING_UNASSIGNED 6
#define BOREALIUM_FACING_COUNT      7

/* Sodium CompactChunkVertex quantization constants. */
#define BOREALIUM_VERTEX_STRIDE     20u
#define BOREALIUM_QUAD_STRIDE       80u
#define BOREALIUM_POS_BITS          20u
#define BOREALIUM_POS_MAX           1048576u
#define BOREALIUM_POS_MASK          0xFFFFFu
#define BOREALIUM_POS_ORIGIN_Q      262144   /* local 0.0f = (0 + 8) / 32 * 2^20 */
#define BOREALIUM_POS_BLOCK_SHIFT   15       /* 1 block = 32768 quantized units  */

/* Minimum surviving quads in a facing slice before Morton Z-order sort triggers. */
#define BOREALIUM_SPATIAL_ORDER_THRESHOLD 32u

/* Optimizer feature flags (bitmask). */
#define BOREALIUM_OPT_DEDUP_DEGEN     (1u << 0) /* Pass A: drop zero-area & exact duplicates */
#define BOREALIUM_OPT_TIGHT_AABB      (1u << 1) /* Pass B: compute tight local section AABB  */
#define BOREALIUM_OPT_SPATIAL_ORDER   (1u << 2) /* Pass C: Morton Z-order spatial locality   */
#define BOREALIUM_OPT_GREEDY_MERGE    (1u << 3) /* Pass D: lossless constant-UV greedy merge */
#define BOREALIUM_OPT_GREEDY_TILEWRAP (1u << 4) /* Pass D opt-in: identical-UV tileWrap merge */
#define BOREALIUM_OPT_BOUNDS_ONLY     (1u << 5) /* Read-only Pass B only (never mutates data) */

/* Return codes. */
#define BOREALIUM_MESH_OK             0
#define BOREALIUM_MESH_ERR_ARGS      -1
#define BOREALIUM_MESH_ERR_BOUNDS    -2
#define BOREALIUM_MESH_ERR_OOM       -3

/**
 * Optimize a Sodium 0.9.2 CompactChunkVertex mesh buffer IN-PLACE and compute its tight AABB.
 *
 * vertex_segments supports both:
 *   - Sodium 0.9.2's native 14-int paired format: [vertexCount0, facing0, ..., vertexCount6, facing6]
 *   - Legacy/flat 7-int format:                   [vertexCount0, ..., vertexCount6] (facing == index)
 *
 * Thread-safe and reentrant: holds no global mutable state.
 */
int borealium_optimize_section_mesh(
    void *vertex_data,
    size_t vertex_data_bytes,
    int32_t *vertex_segments,
    int32_t segment_array_len,
    uint32_t flags,
    BorealiumSectionBounds *out_bounds
);

/**
 * Returns true if this binary was compiled with ARM64 NEON acceleration enabled.
 */
bool borealium_mesh_is_neon_enabled(void);

/**
 * 12-bit 3D Morton (Z-order) key for 4-bit section cell coordinates (cx, cy, cz in [0..15]).
 */
uint16_t borealium_morton3_4bit(uint32_t cx, uint32_t cy, uint32_t cz);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_MESH_H */
