#ifndef BOREALIUM_NEON_HIZ_H
#define BOREALIUM_NEON_HIZ_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Coarse Reverse-Z Hi-Z dimensions: exact power-of-2 downsampling across all 4 pyramid levels. */
#define BOREALIUM_NEON_HIZ_WIDTH         256u
#define BOREALIUM_NEON_HIZ_HEIGHT        144u
#define BOREALIUM_NEON_HIZ_STRIPE_H      72u
#define BOREALIUM_NEON_HIZ_MIP1_W        128u
#define BOREALIUM_NEON_HIZ_MIP1_H        72u
#define BOREALIUM_NEON_HIZ_MIP2_W        64u
#define BOREALIUM_NEON_HIZ_MIP2_H        36u
#define BOREALIUM_NEON_HIZ_MIP3_W        32u
#define BOREALIUM_NEON_HIZ_MIP3_H        18u
#define BOREALIUM_NEON_HIZ_MIP4_W        16u
#define BOREALIUM_NEON_HIZ_MIP4_H        9u

/* Staging capacities (2-slot ping-pong off-heap buffers exposed via NewDirectByteBuffer). */
#define BOREALIUM_NEON_HIZ_SLOT_COUNT    2u
#define BOREALIUM_NEON_HIZ_MAX_BOXES     3u
#define BOREALIUM_NEON_HIZ_MAX_OCCLUDERS 1024u
#define BOREALIUM_NEON_HIZ_MAX_SECTIONS  65536u
#define BOREALIUM_NEON_HIZ_VIS_WORDS     (BOREALIUM_NEON_HIZ_MAX_SECTIONS / 32u)

typedef struct BorealiumNeonHiZContext BorealiumNeonHiZContext;

/*
 * Pack local section box [x0..x1_incl] x [y0..y1_incl] x [z0..z1_incl] (each in [0..15])
 * into 24 bits:
 *   bits  0..3 : minX
 *   bits  4..7 : minY
 *   bits  8..11: minZ
 *   bits 12..15: maxX - 1
 *   bits 16..19: maxY - 1
 *   bits 20..23: maxZ - 1
 */
static inline uint32_t borealium_pack_inscribed_box(
    uint32_t min_x, uint32_t min_y, uint32_t min_z,
    uint32_t max_x_excl, uint32_t max_y_excl, uint32_t max_z_excl)
{
    return (min_x & 0xFu)
         | ((min_y & 0xFu) << 4)
         | ((min_z & 0xFu) << 8)
         | (((max_x_excl - 1u) & 0xFu) << 12)
         | (((max_y_excl - 1u) & 0xFu) << 16)
         | (((max_z_excl - 1u) & 0xFu) << 20);
}

/*
 * Extracts up to 3 strictly-inscribed solid AABBs from a 16x16x16 opaque solid-only block mask.
 * Bit layout matches Sodium's DirectionalVisGraph BitArray:
 *   bit index = x | (z << 4) | (y << 8)  (word = index >> 6, bit = index & 63)
 * Only voxels with bit == 1 (BlockState.isSolidRender()) are ever included -> 0 false occlusions.
 *
 * Returns number of extracted boxes in [0..3].
 */
uint32_t borealium_extract_inscribed_boxes(const uint64_t mask[64], uint32_t out_boxes[3]);

/* Returns 1 when compiled with ARM64 NEON SIMD paths enabled, 0 for portable scalar fallback. */
int borealium_neon_hiz_is_neon_enabled(void);

/*
 * Creates a Software Hi-Z context with 2-slot aligned staging buffers and a 2-worker
 * persistent E-core thread pool (futex/condvar parked when idle -> 0.0% idle CPU).
 */
BorealiumNeonHiZContext *borealium_neon_hiz_create(void);

/* Gracefully stops worker threads and frees all aligned memory. */
void borealium_neon_hiz_destroy(BorealiumNeonHiZContext *ctx);

/* Zero-copy aligned staging buffer pointers for slot in [0..1]. */
float *borealium_neon_hiz_get_occluder_ptr(BorealiumNeonHiZContext *ctx, int32_t slot);
float *borealium_neon_hiz_get_aabb_ptr(BorealiumNeonHiZContext *ctx, int32_t slot);
uint32_t *borealium_neon_hiz_get_vis_ptr(BorealiumNeonHiZContext *ctx, int32_t slot);

/* Read-only access to the 256x144 Reverse-Z base depth buffer (for tests/diagnostics). */
const float *borealium_neon_hiz_get_depth_mip0(const BorealiumNeonHiZContext *ctx);

/*
 * Non-blocking async job submission to the 2-worker E-core pool.
 * Returns true if dispatched, false if workers are still busy or args are invalid.
 * view_proj_16 is column-major Reverse-Z (near = 1.0, far = 0.0) camera-relative matrix.
 */
bool borealium_neon_hiz_submit_async(
    BorealiumNeonHiZContext *ctx,
    int32_t slot,
    const float view_proj_16[16],
    uint32_t occluder_count,
    uint32_t section_count,
    float expand_margin,
    float depth_bias);

/* Non-blocking status queries (acquire semantics, never stalls). */
bool borealium_neon_hiz_is_busy(const BorealiumNeonHiZContext *ctx);
/* Blocks cleanly on the worker idle condvar until idle or timeout_ms elapses (returns true if idle). */
bool borealium_neon_hiz_wait_idle(BorealiumNeonHiZContext *ctx, uint32_t timeout_ms);
uint64_t borealium_neon_hiz_completed_gen(const BorealiumNeonHiZContext *ctx);
int32_t borealium_neon_hiz_completed_slot(const BorealiumNeonHiZContext *ctx);
uint32_t borealium_neon_hiz_completed_sections(const BorealiumNeonHiZContext *ctx);
uint32_t borealium_neon_hiz_completed_culled(const BorealiumNeonHiZContext *ctx);
uint64_t borealium_neon_hiz_last_elapsed_ns(const BorealiumNeonHiZContext *ctx);

/*
 * Deterministic synchronous execution using the exact same inner conservative rasterizer,
 * 4-level Hi-Z pyramid, and AABB tester (runs on calling thread; returns culled count).
 */
uint32_t borealium_neon_hiz_run_sync(
    BorealiumNeonHiZContext *ctx,
    int32_t slot,
    const float view_proj_16[16],
    uint32_t occluder_count,
    uint32_t section_count,
    float expand_margin,
    float depth_bias);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_NEON_HIZ_H */
