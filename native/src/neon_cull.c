#include "borealium_cull.h"

#include <jni.h>
#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

/*
 * Packed 128-byte-aligned FFM job header matching org.aurora.borealium.ffm.NativeFfmBridge.
 * Allows Panama FFM Linker.Option.critical(false) invocation with a single pointer arg (x0).
 */
typedef struct __attribute__((aligned(128))) {
    uint64_t min_x_ptr;       /* offset 0 */
    uint64_t min_y_ptr;       /* offset 8 */
    uint64_t min_z_ptr;       /* offset 16 */
    uint64_t max_x_ptr;       /* offset 24 */
    uint64_t max_y_ptr;       /* offset 32 */
    uint64_t max_z_ptr;       /* offset 40 */
    uint64_t frustum_ptr;     /* offset 48 (0 if !use_frustum) */
    uint64_t hiz_ptr;         /* offset 56 (0 if !use_hiz) */
    uint64_t out_indices_ptr; /* offset 64 */
    uint64_t scratch_ptr;     /* offset 72 */
    uint64_t stats_ptr;       /* offset 80 */
    uint64_t scratch_bytes;   /* offset 88 */
    uint32_t count;           /* offset 96 */
    float    cam_x;           /* offset 100 */
    float    cam_y;           /* offset 104 */
    float    cam_z;           /* offset 108 */
    float    fog_cutoff_dist;  /* offset 112 */
    uint32_t flags;            /* offset 116 */
    float    circular_rd_dist; /* offset 120 */
    uint32_t _pad;             /* offset 124..127 */
} BorealiumCullJob;

_Static_assert(sizeof(BorealiumCullJob) == 128u, "BorealiumCullJob must be 128 bytes");
_Static_assert(offsetof(BorealiumCullJob, count) == 96u, "BorealiumCullJob.count offset mismatch");
_Static_assert(offsetof(BorealiumCullJob, fog_cutoff_dist) == 112u, "BorealiumCullJob.fog_cutoff_dist offset mismatch");
_Static_assert(offsetof(BorealiumCullJob, circular_rd_dist) == 120u, "BorealiumCullJob.circular_rd_dist offset mismatch");

int32_t borealium_cull_is_neon_enabled(void) {
#if defined(__ARM_NEON)
    return 1;
#else
    return 0;
#endif
}

static inline int hiz_is_visible(const uint64_t *bitset, uint32_t idx) {
    if (bitset == NULL) {
        return 1;
    }
    return (int)((bitset[idx >> 6] >> (idx & 63u)) & 1ULL);
}

static inline uint32_t scalar_test_frustum(
    float min_x, float min_y, float min_z,
    float max_x, float max_y, float max_z,
    const float *planes,
    const uint8_t px_pos[6],
    const uint8_t py_pos[6],
    const uint8_t pz_pos[6]
) {
    if (!(min_x <= max_x && min_y <= max_y && min_z <= max_z)) {
        return 0u;
    }
    if (planes == NULL) {
        return 1u;
    }
    for (int p = 0; p < 6; ++p) {
        const float a = planes[p * 4 + 0];
        const float b = planes[p * 4 + 1];
        const float c = planes[p * 4 + 2];
        const float d = planes[p * 4 + 3];
        const float vx = px_pos[p] ? max_x : min_x;
        const float vy = py_pos[p] ? max_y : min_y;
        const float vz = pz_pos[p] ? max_z : min_z;
        float dot = d + a * vx;
        dot = dot + b * vy;
        dot = dot + c * vz;
        if (!(dot >= 0.0f)) {
            return 0u;
        }
    }
    return 1u;
}

static inline uint32_t scalar_test_cylindrical_fog(
    float min_x, float min_y, float min_z,
    float max_x, float max_y, float max_z,
    float cam_x, float cam_y, float cam_z,
    float fog_dist,
    float fog_dist_sq
) {
    float dx = min_x - cam_x;
    float dx2 = cam_x - max_x;
    if (dx2 > dx) dx = dx2;
    if (dx < 0.0f) dx = 0.0f;

    float dy = min_y - cam_y;
    float dy2 = cam_y - max_y;
    if (dy2 > dy) dy = dy2;
    if (dy < 0.0f) dy = 0.0f;

    float dz = min_z - cam_z;
    float dz2 = cam_z - max_z;
    if (dz2 > dz) dz = dz2;
    if (dz < 0.0f) dz = 0.0f;

    float horiz_sq = dx * dx + dz * dz;
    return (horiz_sq <= fog_dist_sq && dy <= fog_dist) ? 1u : 0u;
}

static inline uint32_t scalar_test_circular_rd(
    float min_x, float min_z,
    float max_x, float max_z,
    float cam_x, float cam_z,
    float circular_rd_sq
) {
    float dx = min_x - cam_x;
    float dx2 = cam_x - max_x;
    if (dx2 > dx) dx = dx2;
    if (dx < 0.0f) dx = 0.0f;

    float dz = min_z - cam_z;
    float dz2 = cam_z - max_z;
    if (dz2 > dz) dz = dz2;
    if (dz < 0.0f) dz = 0.0f;

    float horiz_sq = dx * dx + dz * dz;
    return (horiz_sq <= circular_rd_sq) ? 1u : 0u;
}

static inline float scalar_center_dist_sq(
    float min_x, float min_y, float min_z,
    float max_x, float max_y, float max_z,
    float cam_x, float cam_y, float cam_z
) {
    float cx = (min_x + max_x) * 0.5f - cam_x;
    float cy = (min_y + max_y) * 0.5f - cam_y;
    float cz = (min_z + max_z) * 0.5f - cam_z;
    return (cx * cx + cy * cy) + cz * cz;
}

/*
 * Fast 2-pass 8-bit LSD radix sort on packed 4-byte uint32_t entries (count <= 65536):
 *   bits [31..16]: 16-bit quantized squared distance key
 *   bits [15..0] : section index (uint16_t)
 * Halves scratch bandwidth and L1/L2 footprint versus 8-byte uint64_t pairs.
 */
static void radix_sort_pairs32_2pass(
    uint32_t n,
    const uint32_t *pairs_a,
    uint32_t *pairs_b,
    uint32_t hist_lo[256],
    uint32_t hist_hi[256],
    int32_t *out_sorted_indices
) {
    if (n == 0u) {
        return;
    }
    if (n == 1u) {
        out_sorted_indices[0] = (int32_t)(pairs_a[0] & 0xFFFFu);
        return;
    }

    int skip_lo = 0;
    int skip_hi = 0;
    uint32_t sum_lo = 0u;
    uint32_t sum_hi = 0u;
    for (uint32_t b = 0u; b < 256u; ++b) {
        uint32_t c_lo = hist_lo[b];
        if (c_lo == n) {
            skip_lo = 1;
        }
        hist_lo[b] = sum_lo;
        sum_lo += c_lo;

        uint32_t c_hi = hist_hi[b];
        if (c_hi == n) {
            skip_hi = 1;
        }
        hist_hi[b] = sum_hi;
        sum_hi += c_hi;
    }

    if (skip_lo && skip_hi) {
        for (uint32_t i = 0u; i < n; ++i) {
            out_sorted_indices[i] = (int32_t)(pairs_a[i] & 0xFFFFu);
        }
        return;
    }

    const uint32_t *pass2_src = pairs_a;
    if (!skip_lo) {
        if (skip_hi) {
            for (uint32_t i = 0u; i < n; ++i) {
                uint32_t p = pairs_a[i];
                uint32_t bucket = (p >> 16) & 0xFFu;
                out_sorted_indices[hist_lo[bucket]++] = (int32_t)(p & 0xFFFFu);
            }
            return;
        }
        for (uint32_t i = 0u; i < n; ++i) {
            uint32_t p = pairs_a[i];
            uint32_t bucket = (p >> 16) & 0xFFu;
            pairs_b[hist_lo[bucket]++] = p;
        }
        pass2_src = pairs_b;
    }

    for (uint32_t i = 0u; i < n; ++i) {
        uint32_t p = pass2_src[i];
        uint32_t bucket = p >> 24;
        out_sorted_indices[hist_hi[bucket]++] = (int32_t)(p & 0xFFFFu);
    }
}

/*
 * 2-pass 8-bit LSD radix sort on packed uint64_t entries (for count > 65536):
 *   bits [47..32]: 16-bit quantized squared distance key
 *   bits [31..0] : section index (uint32_t)
 */
static void radix_sort_pairs64_2pass(
    uint32_t n,
    const uint64_t *pairs_a,
    uint64_t *pairs_b,
    uint32_t hist_lo[256],
    uint32_t hist_hi[256],
    int32_t *out_sorted_indices
) {
    if (n == 0u) {
        return;
    }
    if (n == 1u) {
        out_sorted_indices[0] = (int32_t)(pairs_a[0] & 0xFFFFFFFFu);
        return;
    }

    int skip_lo = 0;
    int skip_hi = 0;
    uint32_t sum_lo = 0u;
    uint32_t sum_hi = 0u;
    for (uint32_t b = 0u; b < 256u; ++b) {
        uint32_t c_lo = hist_lo[b];
        if (c_lo == n) {
            skip_lo = 1;
        }
        hist_lo[b] = sum_lo;
        sum_lo += c_lo;

        uint32_t c_hi = hist_hi[b];
        if (c_hi == n) {
            skip_hi = 1;
        }
        hist_hi[b] = sum_hi;
        sum_hi += c_hi;
    }

    if (skip_lo && skip_hi) {
        for (uint32_t i = 0u; i < n; ++i) {
            out_sorted_indices[i] = (int32_t)(pairs_a[i] & 0xFFFFFFFFu);
        }
        return;
    }

    const uint64_t *pass2_src = pairs_a;
    if (!skip_lo) {
        if (skip_hi) {
            for (uint32_t i = 0u; i < n; ++i) {
                uint64_t p = pairs_a[i];
                uint32_t bucket = (uint32_t)((p >> 32) & 0xFFu);
                out_sorted_indices[hist_lo[bucket]++] = (int32_t)(p & 0xFFFFFFFFu);
            }
            return;
        }
        for (uint32_t i = 0u; i < n; ++i) {
            uint64_t p = pairs_a[i];
            uint32_t bucket = (uint32_t)((p >> 32) & 0xFFu);
            pairs_b[hist_lo[bucket]++] = p;
        }
        pass2_src = pairs_b;
    }

    for (uint32_t i = 0u; i < n; ++i) {
        uint64_t p = pass2_src[i];
        uint32_t bucket = (uint32_t)((p >> 40) & 0xFFu);
        out_sorted_indices[hist_hi[bucket]++] = (int32_t)(p & 0xFFFFFFFFu);
    }
}

#if defined(__ARM_NEON)

/*
 * 16-entry vqtbl1q_u8 compress-store permutation table for 4 x uint32_t lanes.
 * Entry m compacts the set bits of 4-bit visibility mask m into the lowest popcnt(m) uint32 lanes.
 */
static const uint8_t COMPRESS_TBL_U32[16][16] __attribute__((aligned(16))) = {
    { 0, 1, 2, 3,  4, 5, 6, 7,  8, 9,10,11, 12,13,14,15 }, /* 0000 */
    { 0, 1, 2, 3, 16,16,16,16, 16,16,16,16, 16,16,16,16 }, /* 0001: lane 0 */
    { 4, 5, 6, 7, 16,16,16,16, 16,16,16,16, 16,16,16,16 }, /* 0010: lane 1 */
    { 0, 1, 2, 3,  4, 5, 6, 7, 16,16,16,16, 16,16,16,16 }, /* 0011: lanes 0,1 */
    { 8, 9,10,11, 16,16,16,16, 16,16,16,16, 16,16,16,16 }, /* 0100: lane 2 */
    { 0, 1, 2, 3,  8, 9,10,11, 16,16,16,16, 16,16,16,16 }, /* 0101: lanes 0,2 */
    { 4, 5, 6, 7,  8, 9,10,11, 16,16,16,16, 16,16,16,16 }, /* 0110: lanes 1,2 */
    { 0, 1, 2, 3,  4, 5, 6, 7,  8, 9,10,11, 16,16,16,16 }, /* 0111: lanes 0,1,2 */
    {12,13,14,15, 16,16,16,16, 16,16,16,16, 16,16,16,16 }, /* 1000: lane 3 */
    { 0, 1, 2, 3, 12,13,14,15, 16,16,16,16, 16,16,16,16 }, /* 1001: lanes 0,3 */
    { 4, 5, 6, 7, 12,13,14,15, 16,16,16,16, 16,16,16,16 }, /* 1010: lanes 1,3 */
    { 0, 1, 2, 3,  4, 5, 6, 7, 12,13,14,15, 16,16,16,16 }, /* 1011: lanes 0,1,3 */
    { 8, 9,10,11, 12,13,14,15, 16,16,16,16, 16,16,16,16 }, /* 1100: lanes 2,3 */
    { 0, 1, 2, 3,  8, 9,10,11, 12,13,14,15, 16,16,16,16 }, /* 1101: lanes 0,2,3 */
    { 4, 5, 6, 7,  8, 9,10,11, 12,13,14,15, 16,16,16,16 }, /* 1110: lanes 1,2,3 */
    { 0, 1, 2, 3,  4, 5, 6, 7,  8, 9,10,11, 12,13,14,15 }  /* 1111: lanes 0,1,2,3 */
};

static const uint8_t POPCNT4[16] = {
    0, 1, 1, 2, 1, 2, 2, 3, 1, 2, 2, 3, 2, 3, 3, 4
};

/*
 * Register-optimal zero-spill ARM64 NEON inner culling loop.
 *
 * Keeps all 6 frustum planes packed in 6 NEON registers (plane[0..5] = {a, b, c, 2*d}),
 * computing |plane[p]| on the fly (single-cycle fabs.4s) and using indexed-lane vfmaq_laneq_f32
 * on center-extent (s = min + max, e = max - min). Peak vector register pressure is ~21 of 32
 * Q registers -> ZERO stack spills on both Clang 22 (-mtune=apple-m4) and GCC 15!
 *
 * Loop-invariant booleans (do_frustum, do_fog, do_circular_rd, use_hiz, use_pairs32) are
 * specialized out via always_inline wrappers so zero invariant branches execute inside the
 * 4-section loop.
 */
static inline __attribute__((always_inline)) uint32_t neon_cull_loop_impl(
    uint32_t count,
    const float * restrict min_x,
    const float * restrict min_y,
    const float * restrict min_z,
    const float * restrict max_x,
    const float * restrict max_y,
    const float * restrict max_z,
    const float * restrict frustum_planes,
    float cam_x,
    float cam_y,
    float cam_z,
    float fog_cutoff_dist,
    float fog_dist_sq,
    float circular_rd_sq,
    const uint64_t * restrict hiz_visibility_bitset,
    uint32_t * restrict pairs32_a,
    uint64_t * restrict pairs64_a,
    uint32_t hist_lo[256],
    uint32_t hist_hi[256],
    uint32_t *out_frustum_culled,
    uint32_t *out_fog_culled,
    uint32_t *out_hiz_culled,
    uint32_t *out_vis_count,
    const int do_frustum,
    const int do_fog,
    const int do_circular_rd,
    const int use_hiz,
    const int use_pairs32
) {
    /*
     * Pack cam + fog constants into 2 float32x4_t vectors (instead of 6 separate dup vectors)
     * and run the 6-plane frustum check sequentially (#pragma GCC unroll 1) reading directly
     * from the L1-resident 96-byte frustum_planes buffer. Peak live vector regs = ~14 / 32 ->
     * ZERO Q-register stack spills in every specialized NEON loop!
     */
    const float cam_fog_arr[4] = { cam_x, cam_y, cam_z, fog_cutoff_dist };
    const float sq_cutoffs_arr[4] = { fog_dist_sq, circular_rd_sq, 0.0f, 0.0f };
    const float32x4_t v_cam_fog    = vld1q_f32(cam_fog_arr);
    const float32x4_t v_sq_cutoffs = vld1q_f32(sq_cutoffs_arr);

    static const uint32_t k_bit_lanes[4] = { 1u, 2u, 4u, 8u };
    static const uint32_t k_0123[4] = { 0u, 1u, 2u, 3u };
    const uint32x4_t v_bit_lanes = vld1q_u32(k_bit_lanes);

    uint32_t frust_cnt = 0u;
    uint32_t fog_cnt   = 0u;
    uint32_t hiz_cnt   = 0u;
    uint32_t vis_count = 0u;
    uint32_t i = 0u;

    for (; i + 4u <= count; i += 4u) {
        const float32x4_t v_zero = vdupq_n_f32(0.0f);

        /* Load min/max per axis and immediately convert to sum (2*center) and extent (max-min)
           so all 6 min/max vectors die before entering the 6-plane frustum loop. */
        const float32x4_t v_min_x = vld1q_f32(min_x + i);
        const float32x4_t v_max_x = vld1q_f32(max_x + i);
        uint32x4_t v_frustum = vcleq_f32(v_min_x, v_max_x);
        const float32x4_t sx = vaddq_f32(v_min_x, v_max_x);
        const float32x4_t ex = vsubq_f32(v_max_x, v_min_x);

        const float32x4_t v_min_y = vld1q_f32(min_y + i);
        const float32x4_t v_max_y = vld1q_f32(max_y + i);
        v_frustum = vandq_u32(v_frustum, vcleq_f32(v_min_y, v_max_y));
        const float32x4_t sy = vaddq_f32(v_min_y, v_max_y);
        const float32x4_t ey = vsubq_f32(v_max_y, v_min_y);

        const float32x4_t v_min_z = vld1q_f32(min_z + i);
        const float32x4_t v_max_z = vld1q_f32(max_z + i);
        v_frustum = vandq_u32(v_frustum, vcleq_f32(v_min_z, v_max_z));
        const float32x4_t sz = vaddq_f32(v_min_z, v_max_z);
        const float32x4_t ez = vsubq_f32(v_max_z, v_min_z);

        if (do_frustum) {
            const float *pp = frustum_planes;
#if defined(__GNUC__) && !defined(__clang__)
            #pragma GCC unroll 1
#elif defined(__clang__)
            #pragma clang loop unroll(disable)
#endif
            for (int p = 0; p < 6; ++p, pp += 4) {
                const float32x4_t pl = vld1q_f32(pp);
                const float32x4_t ap = vabsq_f32(pl);
                float32x4_t dot = vdupq_laneq_f32(pl, 3);
                dot = vaddq_f32(dot, dot); /* 2 * d */
                dot = vfmaq_laneq_f32(dot, sx, pl, 0);
                dot = vfmaq_laneq_f32(dot, sy, pl, 1);
                dot = vfmaq_laneq_f32(dot, sz, pl, 2);
                dot = vfmaq_laneq_f32(dot, ex, ap, 0);
                dot = vfmaq_laneq_f32(dot, ey, ap, 1);
                dot = vfmaq_laneq_f32(dot, ez, ap, 2);
                v_frustum = vandq_u32(v_frustum, vcgeq_f32(dot, v_zero));
            }
        }

        const uint32_t frust_mask = vaddvq_u32(vandq_u32(v_frustum, v_bit_lanes));
        frust_cnt += (uint32_t)(4u - POPCNT4[frust_mask]);
        if (frust_mask == 0u) {
            continue;
        }

        /* Compute center offsets once; reused by both cylindrical fog and front-to-back distance! */
        const float32x4_t v_half = vdupq_n_f32(0.5f);
        const float32x4_t cx = vsubq_f32(vmulq_f32(sx, v_half), vdupq_laneq_f32(v_cam_fog, 0));
        const float32x4_t cy = vsubq_f32(vmulq_f32(sy, v_half), vdupq_laneq_f32(v_cam_fog, 1));
        const float32x4_t cz = vsubq_f32(vmulq_f32(sz, v_half), vdupq_laneq_f32(v_cam_fog, 2));

        uint32_t mask4 = frust_mask;
        float32x4_t horiz_sq = v_zero;
        if (do_circular_rd || do_fog) {
            const float32x4_t dx = vmaxq_f32(v_zero, vsubq_f32(vabsq_f32(cx), vmulq_f32(ex, v_half)));
            const float32x4_t dz = vmaxq_f32(v_zero, vsubq_f32(vabsq_f32(cz), vmulq_f32(ez, v_half)));
            horiz_sq = vfmaq_f32(vmulq_f32(dx, dx), dz, dz);
        }
        if (do_circular_rd) {
            const uint32x4_t circ_ok = vcleq_f32(horiz_sq, vdupq_laneq_f32(v_sq_cutoffs, 1));
            const uint32_t circ_mask = mask4 & vaddvq_u32(vandq_u32(circ_ok, v_bit_lanes));
            fog_cnt += (uint32_t)(POPCNT4[mask4] - POPCNT4[circ_mask]);
            mask4 = circ_mask;
            if (mask4 == 0u) {
                continue;
            }
        }
        if (do_fog) {
            const float32x4_t dy = vmaxq_f32(v_zero, vsubq_f32(vabsq_f32(cy), vmulq_f32(ey, v_half)));
            const uint32x4_t fog_ok = vandq_u32(
                vcleq_f32(horiz_sq, vdupq_laneq_f32(v_sq_cutoffs, 0)),
                vcleq_f32(dy, vdupq_laneq_f32(v_cam_fog, 3))
            );
            const uint32_t fog_mask = mask4 & vaddvq_u32(vandq_u32(fog_ok, v_bit_lanes));
            fog_cnt += (uint32_t)(POPCNT4[mask4] - POPCNT4[fog_mask]);
            mask4 = fog_mask;
            if (mask4 == 0u) {
                continue;
            }
        }

        if (use_hiz) {
            const uint32_t bits4 = (uint32_t)((hiz_visibility_bitset[i >> 6] >> (i & 63u)) & 0xFu);
            const uint32_t hiz_mask = mask4 & bits4;
            hiz_cnt += (uint32_t)(POPCNT4[mask4] - POPCNT4[hiz_mask]);
            mask4 = hiz_mask;
            if (mask4 == 0u) {
                continue;
            }
        }

        float32x4_t d2 = vfmaq_f32(vfmaq_f32(vmulq_f32(cx, cx), cy, cy), cz, cz);

        /* Bit-exact vectorized borealium_quantize_dist_sq(d2). */
        const uint32x4_t v_mask16 = vdupq_n_u32(0xFFFFu);
        const uint32x4_t gt0 = vcgtq_f32(d2, v_zero);
        const uint32x4_t eq0 = vceqq_f32(d2, v_zero);
        const uint32x4_t q = vandq_u32(vshrq_n_u32(vreinterpretq_u32_f32(d2), 15), v_mask16);
        const uint32x4_t fb = vbicq_u32(v_mask16, eq0);
        const uint32x4_t v_key = vbslq_u32(gt0, q, fb);

        if (use_pairs32) {
            const uint32x4_t v_idx = vaddq_u32(vdupq_n_u32(i), vld1q_u32(k_0123));
            const uint32x4_t packed = vorrq_u32(vshlq_n_u32(v_key, 16), v_idx);
            const uint8x16_t tbl = vld1q_u8(COMPRESS_TBL_U32[mask4]);
            const uint8x16_t comp = vqtbl1q_u8(vreinterpretq_u8_u32(packed), tbl);
            vst1q_u32(pairs32_a + vis_count, vreinterpretq_u32_u8(comp));

            const uint32_t n_vis = POPCNT4[mask4];
            for (uint32_t k = 0u; k < n_vis; ++k) {
                const uint32_t entry = pairs32_a[vis_count + k];
                hist_lo[(entry >> 16) & 0xFFu]++;
                hist_hi[entry >> 24]++;
            }
            vis_count += n_vis;
        } else {
            uint32_t key_lanes[4];
            vst1q_u32(key_lanes, v_key);
            uint32_t m = mask4;
            while (m != 0u) {
                const uint32_t lane = (uint32_t)__builtin_ctz(m);
                m &= m - 1u;
                const uint32_t key = key_lanes[lane];
                pairs64_a[vis_count++] = ((uint64_t)key << 32) | (uint64_t)(i + lane);
                hist_lo[key & 0xFFu]++;
                hist_hi[key >> 8]++;
            }
        }
    }

    *out_frustum_culled = frust_cnt;
    *out_fog_culled = fog_cnt;
    *out_hiz_culled = hiz_cnt;
    *out_vis_count = vis_count;
    return i;
}

static __attribute__((noinline)) uint32_t neon_cull_frust_fog_hiz_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 1, 0, 1, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_frust_fog_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 1, 0, 0, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_frust_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 0, 0, 0, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_frust_fog_circ_hiz_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 1, 1, 1, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_frust_fog_circ_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 1, 1, 0, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_frust_circ_hiz_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 0, 1, 1, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_frust_circ_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 1, 0, 1, 0, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_circ_p32(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc, 0, 0, 1, 0, 1);
}

static __attribute__((noinline)) uint32_t neon_cull_generic(
    uint32_t count, const float *min_x, const float *min_y, const float *min_z,
    const float *max_x, const float *max_y, const float *max_z, const float *frustum_planes,
    float cam_x, float cam_y, float cam_z, float fog_cutoff_dist, float fog_dist_sq, float circular_rd_sq,
    const uint64_t *hiz, uint32_t *p32, uint64_t *p64, uint32_t hlo[256], uint32_t hhi[256],
    uint32_t *fc, uint32_t *fgc, uint32_t *hc, uint32_t *vc,
    int do_frustum, int do_fog, int do_circular_rd, int use_hiz, int use_pairs32
) {
    return neon_cull_loop_impl(count, min_x, min_y, min_z, max_x, max_y, max_z, frustum_planes,
        cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq, hiz, p32, p64, hlo, hhi, fc, fgc, hc, vc,
        do_frustum, do_fog, do_circular_rd, use_hiz, use_pairs32);
}

#endif /* __ARM_NEON */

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
) {
    if (count == 0u) {
        if (out_stats != NULL) {
            memset(out_stats, 0, sizeof(*out_stats));
        }
        return 0;
    }
    if (min_x == NULL || min_y == NULL || min_z == NULL ||
        max_x == NULL || max_y == NULL || max_z == NULL ||
        out_sorted_indices == NULL || scratch == NULL ||
        scratch_bytes < borealium_cull_scratch_bytes(count)) {
        return -1;
    }

    const int do_frustum = (frustum_planes != NULL);
    const int do_fog = (fog_cutoff_dist > 0.0f && isfinite(fog_cutoff_dist));
    const int do_circular_rd = (circular_rd_dist > 0.0f && isfinite(circular_rd_dist));
#if defined(__ARM_NEON)
    const int use_hiz = (hiz_visibility_bitset != NULL);
#endif
    const int use_pairs32 = (count <= 65536u);
    const float fog_dist_sq = do_fog ? (fog_cutoff_dist * fog_cutoff_dist) : 0.0f;
    const float circular_rd_sq = do_circular_rd ? (circular_rd_dist * circular_rd_dist) : 0.0f;

    uint8_t px_pos[6] = {0};
    uint8_t py_pos[6] = {0};
    uint8_t pz_pos[6] = {0};
    if (do_frustum) {
        for (int p = 0; p < 6; ++p) {
            px_pos[p] = (frustum_planes[p * 4 + 0] >= 0.0f) ? 1u : 0u;
            py_pos[p] = (frustum_planes[p * 4 + 1] >= 0.0f) ? 1u : 0u;
            pz_pos[p] = (frustum_planes[p * 4 + 2] >= 0.0f) ? 1u : 0u;
        }
    }

    /* For count <= 65536, pad pairs32_a by +4 entries (16B) when NEON runs (count >= 4) so vqtbl1q_u8 vst1q_u32 never aliases pairs32_b. */
    uint32_t *pairs32_a = (uint32_t *)scratch;
    uint32_t *pairs32_b = pairs32_a + ((count >= 4u) ? (count + 4u) : count);
    uint64_t *pairs64_a = (uint64_t *)scratch;
    uint64_t *pairs64_b = pairs64_a + count;

    uint32_t hist_lo[256];
    uint32_t hist_hi[256];
    memset(hist_lo, 0, sizeof(hist_lo));
    memset(hist_hi, 0, sizeof(hist_hi));

    uint32_t frustum_culled = 0u;
    uint32_t fog_culled = 0u;
    uint32_t hiz_culled = 0u;
    uint32_t vis_count = 0u;
    uint32_t i = 0u;

#if defined(__ARM_NEON)
    if (count >= 4u) {
        if (use_pairs32 && do_frustum && do_circular_rd && do_fog && use_hiz) {
            i = neon_cull_frust_fog_circ_hiz_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && do_frustum && do_circular_rd && do_fog) {
            i = neon_cull_frust_fog_circ_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && do_frustum && do_circular_rd && use_hiz) {
            i = neon_cull_frust_circ_hiz_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && do_frustum && do_circular_rd) {
            i = neon_cull_frust_circ_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && !do_frustum && !do_fog && do_circular_rd && !use_hiz) {
            i = neon_cull_circ_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && !do_circular_rd && do_frustum && do_fog && use_hiz) {
            i = neon_cull_frust_fog_hiz_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && !do_circular_rd && do_frustum && do_fog) {
            i = neon_cull_frust_fog_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else if (use_pairs32 && !do_circular_rd && do_frustum && !use_hiz) {
            i = neon_cull_frust_p32(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count);
        } else {
            i = neon_cull_generic(count, min_x, min_y, min_z, max_x, max_y, max_z,
                frustum_planes, cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq, circular_rd_sq,
                hiz_visibility_bitset, pairs32_a, pairs64_a, hist_lo, hist_hi,
                &frustum_culled, &fog_culled, &hiz_culled, &vis_count,
                do_frustum, do_fog, do_circular_rd, use_hiz, use_pairs32);
        }
    }
#endif

    /* Scalar tail (and full x86_64 / non-NEON fallback path). */
    for (; i < count; ++i) {
        const float lx0 = min_x[i];
        const float ly0 = min_y[i];
        const float lz0 = min_z[i];
        const float lx1 = max_x[i];
        const float ly1 = max_y[i];
        const float lz1 = max_z[i];

        if (!scalar_test_frustum(lx0, ly0, lz0, lx1, ly1, lz1, frustum_planes, px_pos, py_pos, pz_pos)) {
            frustum_culled++;
            continue;
        }
        if (do_circular_rd && !scalar_test_circular_rd(lx0, lz0, lx1, lz1, cam_x, cam_z, circular_rd_sq)) {
            fog_culled++;
            continue;
        }
        if (do_fog && !scalar_test_cylindrical_fog(lx0, ly0, lz0, lx1, ly1, lz1,
                                                   cam_x, cam_y, cam_z, fog_cutoff_dist, fog_dist_sq)) {
            fog_culled++;
            continue;
        }
        if (!hiz_is_visible(hiz_visibility_bitset, i)) {
            hiz_culled++;
            continue;
        }
        float d2 = scalar_center_dist_sq(lx0, ly0, lz0, lx1, ly1, lz1, cam_x, cam_y, cam_z);
        uint16_t key = borealium_quantize_dist_sq(d2);
        if (use_pairs32) {
            pairs32_a[vis_count++] = ((uint32_t)key << 16) | i;
        } else {
            pairs64_a[vis_count++] = ((uint64_t)key << 32) | (uint64_t)i;
        }
        hist_lo[key & 0xFFu]++;
        hist_hi[key >> 8]++;
    }

    if (use_pairs32) {
        radix_sort_pairs32_2pass(vis_count, pairs32_a, pairs32_b, hist_lo, hist_hi, out_sorted_indices);
    } else {
        radix_sort_pairs64_2pass(vis_count, pairs64_a, pairs64_b, hist_lo, hist_hi, out_sorted_indices);
    }

    if (out_stats != NULL) {
        out_stats->submitted = count;
        out_stats->frustum_culled = frustum_culled;
        out_stats->fog_culled = fog_culled;
        out_stats->hiz_culled = hiz_culled;
        out_stats->visible = vis_count;
    }
    return (int32_t)vis_count;
}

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
) {
    return borealium_cull_and_sort_sections_ex(
        count,
        min_x, min_y, min_z,
        max_x, max_y, max_z,
        frustum_planes,
        cam_x, cam_y, cam_z,
        fog_cutoff_dist,
        0.0f,
        hiz_visibility_bitset,
        out_sorted_indices,
        scratch,
        scratch_bytes,
        out_stats
    );
}

/* Panama FFM Linker.Option.critical(false) single-argument entry point. */
__attribute__((visibility("default")))
int32_t borealium_cull_and_sort_job(void *job_ptr) {
    if (job_ptr == NULL) {
        return -1;
    }
    const BorealiumCullJob *j = (const BorealiumCullJob *)job_ptr;
    return borealium_cull_and_sort_sections_ex(
        j->count,
        (const float *)(uintptr_t)j->min_x_ptr,
        (const float *)(uintptr_t)j->min_y_ptr,
        (const float *)(uintptr_t)j->min_z_ptr,
        (const float *)(uintptr_t)j->max_x_ptr,
        (const float *)(uintptr_t)j->max_y_ptr,
        (const float *)(uintptr_t)j->max_z_ptr,
        (const float *)(uintptr_t)j->frustum_ptr,
        j->cam_x,
        j->cam_y,
        j->cam_z,
        j->fog_cutoff_dist,
        j->circular_rd_dist,
        (const uint64_t *)(uintptr_t)j->hiz_ptr,
        (int32_t *)(uintptr_t)j->out_indices_ptr,
        (void *)(uintptr_t)j->scratch_ptr,
        (size_t)j->scratch_bytes,
        (BorealiumCullStats *)(uintptr_t)j->stats_ptr
    );
}

int32_t borealium_radix_sort_front_to_back(
    uint32_t count,
    const float *dist_sq,
    int32_t *out_sorted_indices,
    void *scratch,
    size_t scratch_bytes
) {
    if (count == 0u) {
        return 0;
    }
    if (dist_sq == NULL || out_sorted_indices == NULL || scratch == NULL ||
        scratch_bytes < borealium_cull_scratch_bytes(count)) {
        return -1;
    }

    uint32_t hist_lo[256];
    uint32_t hist_hi[256];
    memset(hist_lo, 0, sizeof(hist_lo));
    memset(hist_hi, 0, sizeof(hist_hi));

    if (count <= 65536u) {
        uint32_t *pairs_a = (uint32_t *)scratch;
        uint32_t *pairs_b = pairs_a + count;
        for (uint32_t i = 0u; i < count; ++i) {
            uint16_t key = borealium_quantize_dist_sq(dist_sq[i]);
            pairs_a[i] = ((uint32_t)key << 16) | i;
            hist_lo[key & 0xFFu]++;
            hist_hi[key >> 8]++;
        }
        radix_sort_pairs32_2pass(count, pairs_a, pairs_b, hist_lo, hist_hi, out_sorted_indices);
    } else {
        uint64_t *pairs_a = (uint64_t *)scratch;
        uint64_t *pairs_b = pairs_a + count;
        for (uint32_t i = 0u; i < count; ++i) {
            uint16_t key = borealium_quantize_dist_sq(dist_sq[i]);
            pairs_a[i] = ((uint64_t)key << 32) | (uint64_t)i;
            hist_lo[key & 0xFFu]++;
            hist_hi[key >> 8]++;
        }
        radix_sort_pairs64_2pass(count, pairs_a, pairs_b, hist_lo, hist_hi, out_sorted_indices);
    }
    return (int32_t)count;
}

/* ==================== JNI Bindings (fallback for org.aurora.borealium.cull.NativeCuller) ==================== */

static const void *get_direct_ptr_checked(JNIEnv *env, jobject buf, size_t min_bytes) {
    if (buf == NULL) {
        return NULL;
    }
    jlong cap = (*env)->GetDirectBufferCapacity(env, buf);
    if (cap < 0 || (size_t)cap < min_bytes) {
        return NULL;
    }
    return (*env)->GetDirectBufferAddress(env, buf);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_cull_NativeCuller_nativeIsNeonEnabled(
    JNIEnv *env, jclass cls
) {
    (void)env;
    (void)cls;
    return (jint)borealium_cull_is_neon_enabled();
}

static jint jni_cull_and_sort_direct_impl(
    JNIEnv *env,
    jint count,
    jobject minXBuf,
    jobject minYBuf,
    jobject minZBuf,
    jobject maxXBuf,
    jobject maxYBuf,
    jobject maxZBuf,
    jobject frustumPlanesBuf,
    jfloat camX,
    jfloat camY,
    jfloat camZ,
    jfloat fogCutoffDist,
    jfloat circularRdDist,
    jobject hizBitsetBuf,
    jobject outSortedIndicesBuf,
    jobject scratchBuf,
    jobject outStatsBuf
) {
    if (count < 0) {
        return -1;
    }
    uint32_t n = (uint32_t)count;
    if (n == 0u) {
        if (outStatsBuf != NULL) {
            void *stats_ptr = (void *)get_direct_ptr_checked(env, outStatsBuf, sizeof(BorealiumCullStats));
            if (stats_ptr != NULL) {
                memset(stats_ptr, 0, sizeof(BorealiumCullStats));
            }
        }
        return 0;
    }

    size_t float_bytes = (size_t)n * sizeof(float);
    size_t idx_bytes = (size_t)n * sizeof(int32_t);
    size_t scratch_req = borealium_cull_scratch_bytes(n);

    const float *min_x = (const float *)get_direct_ptr_checked(env, minXBuf, float_bytes);
    const float *min_y = (const float *)get_direct_ptr_checked(env, minYBuf, float_bytes);
    const float *min_z = (const float *)get_direct_ptr_checked(env, minZBuf, float_bytes);
    const float *max_x = (const float *)get_direct_ptr_checked(env, maxXBuf, float_bytes);
    const float *max_y = (const float *)get_direct_ptr_checked(env, maxYBuf, float_bytes);
    const float *max_z = (const float *)get_direct_ptr_checked(env, maxZBuf, float_bytes);
    int32_t *out_indices = (int32_t *)get_direct_ptr_checked(env, outSortedIndicesBuf, idx_bytes);
    void *scratch = (void *)get_direct_ptr_checked(env, scratchBuf, scratch_req);

    if (min_x == NULL || min_y == NULL || min_z == NULL ||
        max_x == NULL || max_y == NULL || max_z == NULL ||
        out_indices == NULL || scratch == NULL) {
        return -1;
    }

    const float *planes = NULL;
    if (frustumPlanesBuf != NULL) {
        planes = (const float *)get_direct_ptr_checked(env, frustumPlanesBuf, 24u * sizeof(float));
        if (planes == NULL) {
            return -1;
        }
    }

    const uint64_t *hiz_bits = NULL;
    if (hizBitsetBuf != NULL) {
        size_t hiz_bytes = (size_t)((n + 63u) >> 6) * sizeof(uint64_t);
        hiz_bits = (const uint64_t *)get_direct_ptr_checked(env, hizBitsetBuf, hiz_bytes);
        if (hiz_bits == NULL) {
            return -1;
        }
    }

    BorealiumCullStats *stats = NULL;
    if (outStatsBuf != NULL) {
        stats = (BorealiumCullStats *)get_direct_ptr_checked(env, outStatsBuf, sizeof(BorealiumCullStats));
        if (stats == NULL) {
            return -1;
        }
    }

    return (jint)borealium_cull_and_sort_sections_ex(
        n,
        min_x, min_y, min_z,
        max_x, max_y, max_z,
        planes,
        camX, camY, camZ,
        fogCutoffDist,
        circularRdDist,
        hiz_bits,
        out_indices,
        scratch,
        scratch_req,
        stats
    );
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_cull_NativeCuller_nativeCullAndSortDirect(
    JNIEnv *env,
    jclass cls,
    jint count,
    jobject minXBuf,
    jobject minYBuf,
    jobject minZBuf,
    jobject maxXBuf,
    jobject maxYBuf,
    jobject maxZBuf,
    jobject frustumPlanesBuf,
    jfloat camX,
    jfloat camY,
    jfloat camZ,
    jfloat fogCutoffDist,
    jobject hizBitsetBuf,
    jobject outSortedIndicesBuf,
    jobject scratchBuf,
    jobject outStatsBuf
) {
    (void)cls;
    return jni_cull_and_sort_direct_impl(
        env, count,
        minXBuf, minYBuf, minZBuf, maxXBuf, maxYBuf, maxZBuf,
        frustumPlanesBuf, camX, camY, camZ, fogCutoffDist, 0.0f,
        hizBitsetBuf, outSortedIndicesBuf, scratchBuf, outStatsBuf
    );
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_cull_NativeCuller_nativeCullAndSortDirectEx(
    JNIEnv *env,
    jclass cls,
    jint count,
    jobject minXBuf,
    jobject minYBuf,
    jobject minZBuf,
    jobject maxXBuf,
    jobject maxYBuf,
    jobject maxZBuf,
    jobject frustumPlanesBuf,
    jfloat camX,
    jfloat camY,
    jfloat camZ,
    jfloat fogCutoffDist,
    jfloat circularRdDist,
    jobject hizBitsetBuf,
    jobject outSortedIndicesBuf,
    jobject scratchBuf,
    jobject outStatsBuf
) {
    (void)cls;
    return jni_cull_and_sort_direct_impl(
        env, count,
        minXBuf, minYBuf, minZBuf, maxXBuf, maxYBuf, maxZBuf,
        frustumPlanesBuf, camX, camY, camZ, fogCutoffDist, circularRdDist,
        hizBitsetBuf, outSortedIndicesBuf, scratchBuf, outStatsBuf
    );
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_cull_NativeCuller_nativeRadixSortDirect(
    JNIEnv *env,
    jclass cls,
    jint count,
    jobject distSqBuf,
    jobject outSortedIndicesBuf,
    jobject scratchBuf
) {
    (void)cls;
    if (count < 0) {
        return -1;
    }
    uint32_t n = (uint32_t)count;
    if (n == 0u) {
        return 0;
    }

    size_t float_bytes = (size_t)n * sizeof(float);
    size_t idx_bytes = (size_t)n * sizeof(int32_t);
    size_t scratch_req = borealium_cull_scratch_bytes(n);

    const float *dist_sq = (const float *)get_direct_ptr_checked(env, distSqBuf, float_bytes);
    int32_t *out_indices = (int32_t *)get_direct_ptr_checked(env, outSortedIndicesBuf, idx_bytes);
    void *scratch = (void *)get_direct_ptr_checked(env, scratchBuf, scratch_req);

    if (dist_sq == NULL || out_indices == NULL || scratch == NULL) {
        return -1;
    }

    return (jint)borealium_radix_sort_front_to_back(n, dist_sq, out_indices, scratch, scratch_req);
}
