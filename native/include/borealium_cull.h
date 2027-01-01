#ifndef BOREALIUM_CULL_H
#define BOREALIUM_CULL_H

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Per-pass culling statistics populated by borealium_cull_and_sort_sections. */
typedef struct {
    uint32_t submitted;
    uint32_t frustum_culled;
    uint32_t fog_culled;
    uint32_t hiz_culled;
    uint32_t visible;
} BorealiumCullStats;

/*
 * Required byte capacity of the caller-supplied scratch buffer for up to
 * `max_sections` sections (two ping-pong arrays of uint64_t packed (key, idx)).
 */
static inline size_t borealium_cull_scratch_bytes(uint32_t max_sections) {
    return (size_t)max_sections * 16u;
}

/*
 * Order-preserving 16-bit quantization of non-negative squared distance.
 * Uses the top 16 non-sign bits of IEEE-754 float32 (8 exponent + 8 mantissa bits),
 * giving ~0.39% relative precision across the full float32 range with strict
 * monotonic ordering: for any finite 0 <= a <= b, quantize(a) <= quantize(b).
 */
static inline uint16_t borealium_quantize_dist_sq(float dist_sq) {
    if (!(dist_sq > 0.0f)) {
        return (dist_sq == 0.0f) ? 0u : 0xFFFFu;
    }
    union {
        float f;
        uint32_t u;
    } v;
    v.f = dist_sq;
    return (uint16_t)(v.u >> 15);
}

/*
 * Batch tight-AABB frustum + cylindrical fog + optional Hi-Z bitset culling and
 * strict front-to-back 2-pass 8-bit O(N) radix sort.
 *
 * Uses 4-wide ARM64 NEON SIMD when compiled with __ARM_NEON, and a bit-exact
 * scalar C11 fallback otherwise. Never allocates memory per call.
 *
 * Parameters:
 *   count                  Number of input sections.
 *   min_x..max_z           SoA float arrays of length `count` (tight AABBs).
 *   frustum_planes         24 floats: 6 planes [a, b, c, d], inside iff
 *                          a*x + b*y + c*z + d >= 0. Pass NULL to skip frustum test.
 *   cam_x, cam_y, cam_z    Camera position in the same coordinate space as AABBs/planes.
 *   fog_cutoff_dist        Cylindrical fog cutoff distance in blocks (nearest AABB point
 *                          tested against horiz_dist <= cutoff && |dy| <= cutoff).
 *                          Pass <= 0.0f or non-finite to disable fog culling.
 *   hiz_visibility_bitset  Optional bitset of ceil(count/64) uint64_t words where
 *                          bit i == 1 means visible and bit i == 0 means Hi-Z occluded.
 *                          Pass NULL to disable Hi-Z culling.
 *   out_sorted_indices     Output array of length >= count receiving visible section
 *                          indices sorted strictly front-to-back by quantized squared
 *                          distance from camera to AABB center.
 *   scratch                Caller-supplied 8-byte-aligned scratch buffer of at least
 *                          borealium_cull_scratch_bytes(count) bytes.
 *   scratch_bytes          Capacity of `scratch` in bytes.
 *   out_stats              Optional pointer receiving per-stage cull counts (may be NULL).
 *
 * Returns:
 *   Number of visible sections written to `out_sorted_indices`, or -1 on invalid args.
 */
int32_t borealium_cull_and_sort_sections(
    uint32_t count,
    const float *min_x,
    const float *min_y,
    const float *min_z,
    const float *max_x,
    const float *max_y,
    const float *max_z,
    const float *frustum_planes,
    float cam_x,
    float cam_y,
    float cam_z,
    float fog_cutoff_dist,
    const uint64_t *hiz_visibility_bitset,
    int32_t *out_sorted_indices,
    void *scratch,
    size_t scratch_bytes,
    BorealiumCullStats *out_stats
);

/*
 * Extended variant adding an independent horizontal (XZ-only, Y-unbounded) circular
 * render-distance cutoff tested against the nearest point on each section's AABB:
 *   dx = max(0, max(min_x - cam_x, cam_x - max_x))
 *   dz = max(0, max(min_z - cam_z, cam_z - max_z))
 *   dx^2 + dz^2 <= circular_rd_dist^2.
 * Pass <= 0.0f or non-finite to disable circular RD culling.
 */
int32_t borealium_cull_and_sort_sections_ex(
    uint32_t count,
    const float *min_x,
    const float *min_y,
    const float *min_z,
    const float *max_x,
    const float *max_y,
    const float *max_z,
    const float *frustum_planes,
    float cam_x,
    float cam_y,
    float cam_z,
    float fog_cutoff_dist,
    float circular_rd_dist,
    const uint64_t *hiz_visibility_bitset,
    int32_t *out_sorted_indices,
    void *scratch,
    size_t scratch_bytes,
    BorealiumCullStats *out_stats
);

/*
 * Fast O(N) 2-pass 8-bit front-to-back radix sort for caller-supplied squared
 * distances. Never allocates per call.
 *
 * Returns `count` on success, or -1 on invalid arguments.
 */
int32_t borealium_radix_sort_front_to_back(
    uint32_t count,
    const float *dist_sq,
    int32_t *out_sorted_indices,
    void *scratch,
    size_t scratch_bytes
);

/* Returns 1 if compiled with ARM64 NEON path active, 0 for scalar C11 fallback. */
int32_t borealium_cull_is_neon_enabled(void);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_CULL_H */
