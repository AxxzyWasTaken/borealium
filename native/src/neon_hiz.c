#define _GNU_SOURCE
#include "borealium_neon_hiz.h"
#include "borealium_hw.h"

#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define BOREALIUM_USE_NEON 1
#else
#define BOREALIUM_USE_NEON 0
#endif

#ifndef BOREALIUM_NO_JNI
#include <jni.h>
#endif

#define HIZ_W        BOREALIUM_NEON_HIZ_WIDTH
#define HIZ_H        BOREALIUM_NEON_HIZ_HEIGHT
#define HIZ_STRIPE_H BOREALIUM_NEON_HIZ_STRIPE_H
#define HIZ_M1_W     BOREALIUM_NEON_HIZ_MIP1_W
#define HIZ_M1_H     BOREALIUM_NEON_HIZ_MIP1_H
#define HIZ_M2_W     BOREALIUM_NEON_HIZ_MIP2_W
#define HIZ_M2_H     BOREALIUM_NEON_HIZ_MIP2_H
#define HIZ_M3_W     BOREALIUM_NEON_HIZ_MIP3_W
#define HIZ_M3_H     BOREALIUM_NEON_HIZ_MIP3_H
#define HIZ_M4_W     BOREALIUM_NEON_HIZ_MIP4_W
#define HIZ_M4_H     BOREALIUM_NEON_HIZ_MIP4_H

#define SLOT_COUNT    BOREALIUM_NEON_HIZ_SLOT_COUNT
#define MAX_OCCLUDERS BOREALIUM_NEON_HIZ_MAX_OCCLUDERS
#define MAX_SECTIONS  BOREALIUM_NEON_HIZ_MAX_SECTIONS
#define VIS_WORDS     BOREALIUM_NEON_HIZ_VIS_WORDS

#define NEAR_W_EPS      1e-3f
#define TEST_NEAR_W_EPS 1e-4f
#define QUAD_Z_GUARD    1e-5f
#define EDGE_INNER_HALF 0.502f
#define EDGE_CONST_EPS  1e-4f
#define PIXEL_BOUND_EPS 1e-4f
#define MERGE_FACE_EPS  1e-5f
#define MERGE_MAX_SPAN  64.0f

static inline uint64_t monotonic_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static inline void cpu_relax(void) {
#if defined(__aarch64__)
    __asm__ __volatile__("yield" ::: "memory");
#elif defined(__x86_64__) || defined(__i386__)
    __asm__ __volatile__("pause" ::: "memory");
#else
    __asm__ __volatile__("" ::: "memory");
#endif
}

static void *alloc_aligned64(size_t bytes) {
    void *ptr = NULL;
    size_t padded = (bytes + 63u) & ~(size_t)63u;
    if (padded == 0u) padded = 64u;
    if (posix_memalign(&ptr, 64u, padded) != 0) {
        return NULL;
    }
    memset(ptr, 0, padded);
    return ptr;
}

static inline uint32_t popcount16(uint16_t v) {
    return (uint32_t)__builtin_popcount((unsigned int)v);
}

/* ============================================================================
 * 1. Conservative Inscribed Solid Box Extraction (16x16x16 solid-only bitmask)
 * ============================================================================ */

uint32_t borealium_extract_inscribed_boxes(const uint64_t mask[64], uint32_t out_boxes[3]) {
    if (mask == NULL || out_boxes == NULL) {
        return 0u;
    }

    /* Fast path: detect all-empty or all-solid in 64 words (< 20 ns). */
    uint64_t or_all = 0ULL;
    uint64_t and_all = ~0ULL;
    for (uint32_t i = 0; i < 64u; i++) {
        or_all |= mask[i];
        and_all &= mask[i];
    }
    if (or_all == 0ULL) {
        return 0u;
    }
    if (and_all == ~0ULL) {
        out_boxes[0] = borealium_pack_inscribed_box(0u, 0u, 0u, 16u, 16u, 16u);
        return 1u;
    }

    /* Unpack into slices[y][z] = 16-bit x mask (bit layout: x | (z << 4) | (y << 8)). */
    uint16_t slices[16][16];
    uint32_t total_solid = 0u;
    for (uint32_t y = 0; y < 16u; y++) {
        for (uint32_t q = 0; q < 4u; q++) {
            uint64_t w = mask[y * 4u + q];
            uint16_t r0 = (uint16_t)(w & 0xFFFFu);
            uint16_t r1 = (uint16_t)((w >> 16) & 0xFFFFu);
            uint16_t r2 = (uint16_t)((w >> 32) & 0xFFFFu);
            uint16_t r3 = (uint16_t)((w >> 48) & 0xFFFFu);
            slices[y][q * 4u + 0u] = r0;
            slices[y][q * 4u + 1u] = r1;
            slices[y][q * 4u + 2u] = r2;
            slices[y][q * 4u + 3u] = r3;
            total_solid += (uint32_t)__builtin_popcountll(w);
        }
    }

    if (total_solid < 24u) {
        return 0u;
    }

    uint32_t box_count = 0u;
    for (uint32_t iter = 0; iter < BOREALIUM_NEON_HIZ_MAX_BOXES; iter++) {
        if (total_solid < 24u) {
            break;
        }

        uint32_t best_score = 0u;
        uint32_t best_x0 = 0u, best_x1 = 0u;
        uint32_t best_y0 = 0u, best_y1 = 0u;
        uint32_t best_z0 = 0u, best_z1 = 0u;

        for (uint32_t y0 = 0; y0 < 16u; y0++) {
            uint16_t acc[16];
            uint32_t acc_bits = 0u;
            for (uint32_t z = 0; z < 16u; z++) {
                acc[z] = slices[y0][z];
                acc_bits += popcount16(acc[z]);
            }
            if (acc_bits == 0u) {
                continue;
            }

            for (uint32_t y1 = y0; y1 < 16u; y1++) {
                if (y1 > y0) {
                    acc_bits = 0u;
                    for (uint32_t z = 0; z < 16u; z++) {
                        acc[z] = (uint16_t)(acc[z] & slices[y1][z]);
                        acc_bits += popcount16(acc[z]);
                    }
                    if (acc_bits == 0u) {
                        break;
                    }
                }

                uint32_t dy = y1 - y0 + 1u;
                /* Fast upper bound prune: max volume <= dy * acc_bits; max face <= max(acc_bits, 16 * dy). */
                uint32_t max_vol = dy * acc_bits;
                uint32_t max_f = acc_bits > (16u * dy) ? acc_bits : (16u * dy);
                if (max_vol < 32u && max_f < 24u) {
                    continue;
                }
                if (max_vol + 2u * max_f <= best_score) {
                    continue;
                }

                /* Exact maximality pruning in +Y: if next layer contains all of acc, y1+1 strictly dominates y1. */
                if (y1 + 1u < 16u) {
                    int subset_next = 1;
                    for (uint32_t z = 0; z < 16u; z++) {
                        if ((acc[z] & slices[y1 + 1u][z]) != acc[z]) {
                            subset_next = 0;
                            break;
                        }
                    }
                    if (subset_next) {
                        continue;
                    }
                }

                /* Exact maximality pruning in -Y: if prev layer contains all of acc, y0-1 already evaluated taller box. */
                if (y0 > 0u) {
                    int subset_prev = 1;
                    for (uint32_t z = 0; z < 16u; z++) {
                        if ((acc[z] & slices[y0 - 1u][z]) != acc[z]) {
                            subset_prev = 0;
                            break;
                        }
                    }
                    if (subset_prev) {
                        continue;
                    }
                }

                /* 2D maximal rectangle histogram over 16x16 XZ slice acc[0..15]. */
                uint8_t heights[16];
                memset(heights, 0, sizeof(heights));
                for (uint32_t z = 0; z < 16u; z++) {
                    uint16_t row = acc[z];
                    if (row == 0u) {
                        memset(heights, 0, sizeof(heights));
                        continue;
                    }
                    for (uint32_t x = 0; x < 16u; x++) {
                        heights[x] = ((row >> x) & 1u) ? (uint8_t)(heights[x] + 1u) : 0u;
                    }

                    int stack[17];
                    int top = 0;
                    for (int x = 0; x <= 16; x++) {
                        uint32_t cur_h = (x < 16) ? (uint32_t)heights[x] : 0u;
                        while (top > 0 && (uint32_t)heights[stack[top - 1]] > cur_h) {
                            uint32_t dz = (uint32_t)heights[stack[--top]];
                            int x0 = (top == 0) ? 0 : (stack[top - 1] + 1);
                            int x1 = x - 1;
                            uint32_t dx = (uint32_t)(x1 - x0 + 1);
                            uint32_t vol = dx * dy * dz;
                            uint32_t f_xy = dx * dy;
                            uint32_t f_xz = dx * dz;
                            uint32_t f_yz = dy * dz;
                            uint32_t max_face = f_xy > f_xz ? f_xy : f_xz;
                            if (f_yz > max_face) max_face = f_yz;

                            if (vol >= 32u || max_face >= 24u) {
                                uint32_t score = vol + 2u * max_face;
                                if (score > best_score) {
                                    best_score = score;
                                    best_x0 = (uint32_t)x0;
                                    best_x1 = (uint32_t)x1;
                                    best_y0 = y0;
                                    best_y1 = y1;
                                    best_z0 = z + 1u - dz;
                                    best_z1 = z;
                                }
                            }
                        }
                        stack[top++] = x;
                    }
                }
            }
        }

        if (best_score == 0u) {
            break;
        }

        out_boxes[box_count++] = borealium_pack_inscribed_box(
            best_x0, best_y0, best_z0,
            best_x1 + 1u, best_y1 + 1u, best_z1 + 1u);

        /* Mask out accepted box voxels so subsequent boxes extract disjoint solid geometry. */
        uint32_t dx = best_x1 - best_x0 + 1u;
        uint16_t x_mask = (dx == 16u) ? 0xFFFFu : (uint16_t)(((1u << dx) - 1u) << best_x0);
        uint16_t inv_mask = (uint16_t)(~x_mask);
        uint32_t removed = dx * (best_y1 - best_y0 + 1u) * (best_z1 - best_z0 + 1u);
        total_solid = (total_solid > removed) ? (total_solid - removed) : 0u;

        for (uint32_t y = best_y0; y <= best_y1; y++) {
            for (uint32_t z = best_z0; z <= best_z1; z++) {
                slices[y][z] = (uint16_t)(slices[y][z] & inv_mask);
            }
        }
    }

    return box_count;
}

/* ============================================================================
 * 2. Context Layout & Persistent 2-Worker E-Core Pool
 * ============================================================================ */

typedef struct {
    float    *occluders; /* MAX_OCCLUDERS * 6 floats */
    float    *aabbs;     /* MAX_SECTIONS  * 6 floats */
    uint32_t *vis_words; /* VIS_WORDS uint32_t */
} HiZSlot;

struct BorealiumNeonHiZContext {
    HiZSlot slots[SLOT_COUNT];

    /* Seam-merged occluder working buffer (merges coplanar touching solid boxes up to 64 blocks). */
    float   *merged_occluders; /* MAX_OCCLUDERS * 6 floats */
    uint32_t merged_occluder_count;

    /* 256x144 Reverse-Z base depth + 4-level Hi-Z pyramid (192 KiB total, L2-resident). */
    float *depth_mip0; /* 256 x 144 */
    float *depth_mip1; /* 128 x 72  */
    float *depth_mip2; /*  64 x 36  */
    float *depth_mip3; /*  32 x 18  */
    float *depth_mip4; /*  16 x 9   */

    /* Worker pool synchronization */
    pthread_mutex_t wake_mtx;
    pthread_cond_t  wake_cond;
    pthread_cond_t  idle_cond;
    int             sync_inited;
    pthread_t       threads[2];
    int             threads_started;
    int             shutdown;

    /* Current job descriptor (written by producer while busy == 0) */
    uint64_t submit_gen;
    int32_t  active_slot;
    uint32_t occluder_count;
    uint32_t section_count;
    float    vp[16];
    float    expand_margin;
    float    depth_bias;
    uint64_t job_start_ns;

    /* Intra-job atomic coordination */
    _Atomic uint32_t merge_ready;
    _Atomic uint32_t phase1_done;
    _Atomic uint32_t mip4_ready;
    _Atomic uint32_t phase2_done;
    uint32_t         culled_per_worker[2];

    /* Producer/consumer atomic visibility */
    _Atomic int32_t  busy;
    _Atomic uint64_t completed_gen;
    _Atomic int32_t  completed_slot;
    _Atomic uint32_t completed_sections;
    _Atomic uint32_t completed_culled;
    _Atomic uint64_t last_elapsed_ns;
};

typedef struct {
    BorealiumNeonHiZContext *ctx;
    int worker_id;
} WorkerArg;

/* ============================================================================
 * 3. Strictly Conservative Reverse-Z Rasterizer (NEON + Scalar Fallback)
 * ============================================================================ */

typedef struct {
    float x, y, z, w;
} ClipVert;

static inline ClipVert transform_point(const float vp[16], float x, float y, float z) {
    ClipVert v;
    v.x = vp[0] * x + vp[4] * y + vp[8]  * z + vp[12];
    v.y = vp[1] * x + vp[5] * y + vp[9]  * z + vp[13];
    v.z = vp[2] * x + vp[6] * y + vp[10] * z + vp[14];
    v.w = vp[3] * x + vp[7] * y + vp[11] * z + vp[15];
    return v;
}

/* Sutherland-Hodgman clip against scalar plane d(v) >= 0. */
static int clip_poly_plane(const ClipVert *in_v, int in_n, ClipVert *out_v, int mode) {
    if (in_n < 3) return 0;
    int out_n = 0;
    ClipVert prev = in_v[in_n - 1];
    float prev_d = (mode == 0) ? (prev.w - prev.z) : (prev.w - NEAR_W_EPS);
    int prev_in = (prev_d >= 0.0f);

    for (int i = 0; i < in_n; i++) {
        ClipVert cur = in_v[i];
        float cur_d = (mode == 0) ? (cur.w - cur.z) : (cur.w - NEAR_W_EPS);
        int cur_in = (cur_d >= 0.0f);

        if (cur_in != prev_in) {
            float denom = prev_d - cur_d;
            float t = (fabsf(denom) > 1e-12f) ? (prev_d / denom) : 0.0f;
            if (t < 0.0f) t = 0.0f;
            if (t > 1.0f) t = 1.0f;
            ClipVert inter;
            inter.x = prev.x + t * (cur.x - prev.x);
            inter.y = prev.y + t * (cur.y - prev.y);
            inter.z = prev.z + t * (cur.z - prev.z);
            inter.w = prev.w + t * (cur.w - prev.w);
            if (out_n < 8) out_v[out_n++] = inter;
        }
        if (cur_in && out_n < 8) {
            out_v[out_n++] = cur;
        }
        prev = cur;
        prev_d = cur_d;
        prev_in = cur_in;
    }
    return out_n;
}

static inline void clear_depth_stripe(float *depth, uint32_t y0, uint32_t y1) {
    float *dst = depth + (size_t)y0 * HIZ_W;
    size_t count = (size_t)(y1 - y0) * HIZ_W;
#if BOREALIUM_USE_NEON
    float32x4_t vzero = vdupq_n_f32(0.0f);
    size_t i = 0;
    for (; i + 16u <= count; i += 16u) {
        vst1q_f32(dst + i + 0u, vzero);
        vst1q_f32(dst + i + 4u, vzero);
        vst1q_f32(dst + i + 8u, vzero);
        vst1q_f32(dst + i + 12u, vzero);
    }
    for (; i < count; i++) {
        dst[i] = 0.0f;
    }
#else
    memset(dst, 0, count * sizeof(float));
#endif
}

static inline void fill_span_max_z(float *row, int x0, int x1, float z_val) {
    int x = x0;
#if BOREALIUM_USE_NEON
    float32x4_t vz = vdupq_n_f32(z_val);
    for (; x + 3 <= x1; x += 4) {
        float32x4_t cur = vld1q_f32(row + x);
        vst1q_f32(row + x, vmaxq_f32(cur, vz));
    }
#endif
    for (; x <= x1; x++) {
        if (z_val > row[x]) {
            row[x] = z_val;
        }
    }
}

/*
 * Strictly conservative inner half-space rasterizer for a convex n-gon (n in [3..8])
 * with constant farthest Reverse-Z depth z_min across the polygon.
 *
 * A pixel [px, px+1] x [py, py+1] is written ONLY if ALL 4 of its corners lie strictly
 * inside every edge of the polygon (zero edge bleed, zero internal quad diagonal seam).
 */
static void rasterize_convex_poly_stripe(
    float *depth,
    int stripe_y0,
    int stripe_y1,
    const float *sx,
    const float *sy,
    int n,
    float z_min)
{
    if (n < 3 || z_min <= 0.0f) {
        return;
    }

    float px_v[8];
    float py_v[8];
    float area2 = 0.0f;
    for (int i = 0; i < n; i++) {
        int j = (i + 1 == n) ? 0 : (i + 1);
        area2 += sx[i] * sy[j] - sx[j] * sy[i];
    }
    if (fabsf(area2) < 1e-4f) {
        return;
    }

    /* Enforce CCW orientation (area2 > 0) independent of Vulkan/OpenGL Y-flip. */
    if (area2 > 0.0f) {
        for (int i = 0; i < n; i++) {
            px_v[i] = sx[i];
            py_v[i] = sy[i];
        }
    } else {
        for (int i = 0; i < n; i++) {
            px_v[i] = sx[n - 1 - i];
            py_v[i] = sy[n - 1 - i];
        }
    }

    float min_x = px_v[0], max_x = px_v[0];
    float min_y = py_v[0], max_y = py_v[0];
    for (int i = 1; i < n; i++) {
        if (px_v[i] < min_x) min_x = px_v[i];
        if (px_v[i] > max_x) max_x = px_v[i];
        if (py_v[i] < min_y) min_y = py_v[i];
        if (py_v[i] > max_y) max_y = py_v[i];
    }

    /* Inner conservative pixels [px, px+1] x [py, py+1] must lie inside [min_x, max_x] x [min_y, max_y]. */
    int ix0 = (int)ceilf(min_x);
    int ix1 = (int)floorf(max_x) - 1;
    int iy0 = (int)ceilf(min_y);
    int iy1 = (int)floorf(max_y) - 1;

    if (ix0 < 0) ix0 = 0;
    if (ix1 >= (int)HIZ_W) ix1 = (int)HIZ_W - 1;
    if (iy0 < stripe_y0) iy0 = stripe_y0;
    if (iy1 >= stripe_y1) iy1 = stripe_y1 - 1;
    if (ix0 > ix1 || iy0 > iy1) {
        return;
    }

    float nx[8], ny[8], inv_nx[8], row_e[8];
    int edge_count = 0;
    for (int i = 0; i < n; i++) {
        int j = (i + 1 == n) ? 0 : (i + 1);
        float enx = py_v[i] - py_v[j];
        float eny = px_v[j] - px_v[i];
        float norm_l1 = fabsf(enx) + fabsf(eny);
        if (norm_l1 < 1e-7f) {
            continue;
        }
        float margin = EDGE_INNER_HALF * norm_l1 + EDGE_CONST_EPS;
        nx[edge_count] = enx;
        ny[edge_count] = eny;
        inv_nx[edge_count] = (fabsf(enx) > 1e-12f) ? (1.0f / enx) : 0.0f;
        row_e[edge_count] = enx * ((float)ix0 + 0.5f - px_v[i])
                          + eny * ((float)iy0 + 0.5f - py_v[i])
                          - margin;
        edge_count++;
    }
    if (edge_count < 3) {
        return;
    }

    for (int py = iy0; py <= iy1; py++) {
        int span0 = ix0;
        int span1 = ix1;

        for (int e = 0; e < edge_count; e++) {
            float r = row_e[e];
            float enx = nx[e];
            if (fabsf(enx) <= 1e-12f) {
                if (r < 0.0f) {
                    span0 = 1;
                    span1 = 0;
                    break;
                }
            } else if (enx > 0.0f) {
                if (r < 0.0f) {
                    float t = -r * inv_nx[e];
                    int lo = ix0 + (int)floorf(t);
                    if (lo > span0) span0 = lo;
                }
            } else {
                float t = -r * inv_nx[e];
                if (t < 0.0f) {
                    span0 = 1;
                    span1 = 0;
                    break;
                }
                int hi = ix0 + (int)ceilf(t);
                if (hi < span1) span1 = hi;
            }
        }

        /* Exact monotonic endpoint verification guarantees bit-exact inner half-space coverage. */
        while (span0 <= span1) {
            int ok = 1;
            float dx = (float)(span0 - ix0);
            for (int e = 0; e < edge_count; e++) {
                if (row_e[e] + nx[e] * dx < 0.0f) {
                    ok = 0;
                    break;
                }
            }
            if (ok) break;
            span0++;
        }
        while (span0 <= span1) {
            int ok = 1;
            float dx = (float)(span1 - ix0);
            for (int e = 0; e < edge_count; e++) {
                if (row_e[e] + nx[e] * dx < 0.0f) {
                    ok = 0;
                    break;
                }
            }
            if (ok) break;
            span1--;
        }

        if (span0 <= span1) {
            fill_span_max_z(depth + (size_t)py * HIZ_W, span0, span1, z_min);
        }

        for (int e = 0; e < edge_count; e++) {
            row_e[e] += ny[e];
        }
    }
}

static void rasterize_quad_clip_verts(
    float *depth,
    int stripe_y0,
    int stripe_y1,
    const ClipVert q[4])
{
    /* Clip-space trivial reject (Reverse-Z: 0 <= cz <= cw, -cw <= cx,cy <= cw, cw > 0). */
    int out_l = 1, out_r = 1, out_b = 1, out_t = 1, out_far = 1, out_near = 1;
    int need_clip = 0;
    for (int i = 0; i < 4; i++) {
        float cx = q[i].x, cy = q[i].y, cz = q[i].z, cw = q[i].w;
        if (cw > 0.0f) {
            if (cx >= -cw) out_l = 0;
            if (cx <=  cw) out_r = 0;
            if (cy >= -cw) out_b = 0;
            if (cy <=  cw) out_t = 0;
            if (cz >= 0.0f) out_far = 0;
            if (cz <=  cw) out_near = 0;
        }
        if (cw < NEAR_W_EPS || cz > cw) {
            need_clip = 1;
        }
    }
    if (out_l | out_r | out_b | out_t | out_far | out_near) {
        return;
    }

    ClipVert poly_a[8];
    ClipVert poly_b[8];
    const ClipVert *final_v = q;
    int final_n = 4;

    if (need_clip) {
        int n1 = clip_poly_plane(q, 4, poly_a, 0); /* cw - cz >= 0 */
        if (n1 < 3) return;
        int n2 = clip_poly_plane(poly_a, n1, poly_b, 1); /* cw - NEAR_W_EPS >= 0 */
        if (n2 < 3) return;
        final_v = poly_b;
        final_n = n2;
    }

    float sx[8], sy[8];
    float z_min = 1.0f;
    for (int i = 0; i < final_n; i++) {
        float inv_w = 1.0f / final_v[i].w;
        float ndc_x = final_v[i].x * inv_w;
        float ndc_y = final_v[i].y * inv_w;
        float ndc_z = final_v[i].z * inv_w;
        if (ndc_z < z_min) z_min = ndc_z;
        sx[i] = (ndc_x * 0.5f + 0.5f) * (float)HIZ_W;
        sy[i] = (ndc_y * 0.5f + 0.5f) * (float)HIZ_H;
    }

    /* Strictly conservative quad depth: minimum (farthest in Reverse-Z) vertex depth minus guard. */
    z_min -= QUAD_Z_GUARD;
    if (z_min <= 0.0f) {
        return;
    }
    if (z_min > 1.0f) {
        z_min = 1.0f;
    }

    rasterize_convex_poly_stripe(depth, stripe_y0, stripe_y1, sx, sy, final_n, z_min);
}

static inline void rasterize_projected_quad_stripe(
    float *depth,
    int stripe_y0,
    int stripe_y1,
    const float px[8],
    const float py[8],
    const float pz[8],
    int k0, int k1, int k2, int k3)
{
    float z0 = pz[k0], z1 = pz[k1], z2 = pz[k2], z3 = pz[k3];
    float z01 = z0 < z1 ? z0 : z1;
    float z23 = z2 < z3 ? z2 : z3;
    float z_min = (z01 < z23 ? z01 : z23) - QUAD_Z_GUARD;
    if (z_min <= 0.0f) {
        return;
    }
    if (z_min > 1.0f) {
        z_min = 1.0f;
    }

    float qy[4] = { py[k0], py[k1], py[k2], py[k3] };
    float y_min = qy[0], y_max = qy[0];
    for (int i = 1; i < 4; i++) {
        if (qy[i] < y_min) y_min = qy[i];
        if (qy[i] > y_max) y_max = qy[i];
    }
    if (y_max < (float)(stripe_y0 + 1) || y_min > (float)(stripe_y1 - 1)) {
        return;
    }

    float qx[4] = { px[k0], px[k1], px[k2], px[k3] };
    rasterize_convex_poly_stripe(depth, stripe_y0, stripe_y1, qx, qy, 4, z_min);
}

static inline int merge_box_less(
    const float *boxes,
    uint16_t ia,
    uint16_t ib,
    int axis,
    int a1,
    int a2)
{
    const float *ba = boxes + (size_t)ia * 6u;
    const float *bb = boxes + (size_t)ib * 6u;
    if (ba[a1] != bb[a1]) return ba[a1] < bb[a1];
    if (ba[a1 + 3] != bb[a1 + 3]) return ba[a1 + 3] < bb[a1 + 3];
    if (ba[a2] != bb[a2]) return ba[a2] < bb[a2];
    if (ba[a2 + 3] != bb[a2 + 3]) return ba[a2 + 3] < bb[a2 + 3];
    return ba[axis] < bb[axis];
}

/*
 * Strictly conservative O(N log N) coplanar face-aligned box merger (X -> Y -> Z passes).
 * Sorts compact uint16 indices by transverse face intervals + merge-axis start and sweeps once,
 * eliminating the O(N^2 * 4 * 3) Worker-0 stall while preserving exact geometric merge criteria.
 */
static uint32_t merge_adjacent_occluders(const float *src, uint32_t count, float *dst) {
    if (count == 0u) {
        return 0u;
    }
    memcpy(dst, src, (size_t)count * 6u * sizeof(float));
    if (count == 1u) {
        return 1u;
    }

    static const uint32_t ciura_gaps[6] = { 132u, 57u, 23u, 10u, 4u, 1u };
    uint16_t order[MAX_OCCLUDERS];
    uint8_t  alive[MAX_OCCLUDERS];
    uint32_t n = count;

    for (int axis = 0; axis < 3 && n > 1u; axis++) {
        int a1 = (axis + 1) % 3;
        int a2 = (axis + 2) % 3;

        for (uint32_t i = 0; i < n; i++) {
            order[i] = (uint16_t)i;
            alive[i] = 1u;
        }

        for (int g = 0; g < 6; g++) {
            uint32_t gap = ciura_gaps[g];
            if (gap >= n) {
                continue;
            }
            for (uint32_t i = gap; i < n; i++) {
                uint16_t key = order[i];
                uint32_t j = i;
                while (j >= gap && merge_box_less(dst, key, order[j - gap], axis, a1, a2)) {
                    order[j] = order[j - gap];
                    j -= gap;
                }
                order[j] = key;
            }
        }

        uint32_t merged_any = 0u;
        for (uint32_t oi = 0; oi < n; oi++) {
            uint16_t idx_i = order[oi];
            if (!alive[idx_i]) {
                continue;
            }
            float *bi = dst + (size_t)idx_i * 6u;

            for (uint32_t oj = oi + 1u; oj < n; oj++) {
                uint16_t idx_j = order[oj];
                if (!alive[idx_j]) {
                    continue;
                }
                const float *bj = dst + (size_t)idx_j * 6u;

                float da1 = bj[a1] - bi[a1];
                if (da1 > MERGE_FACE_EPS) {
                    break;
                }
                if (da1 == 0.0f) {
                    float da1h = bj[a1 + 3] - bi[a1 + 3];
                    if (da1h > MERGE_FACE_EPS) {
                        break;
                    }
                    if (da1h == 0.0f) {
                        float da2 = bj[a2] - bi[a2];
                        if (da2 > MERGE_FACE_EPS) {
                            break;
                        }
                        if (da2 == 0.0f) {
                            float da2h = bj[a2 + 3] - bi[a2 + 3];
                            if (da2h > MERGE_FACE_EPS) {
                                break;
                            }
                            if (da2h == 0.0f && (bj[axis] - bi[axis + 3]) > MERGE_FACE_EPS) {
                                break;
                            }
                        }
                    }
                }

                if (fabsf(bi[a1] - bj[a1]) <= MERGE_FACE_EPS
                        && fabsf(bi[a1 + 3] - bj[a1 + 3]) <= MERGE_FACE_EPS
                        && fabsf(bi[a2] - bj[a2]) <= MERGE_FACE_EPS
                        && fabsf(bi[a2 + 3] - bj[a2 + 3]) <= MERGE_FACE_EPS) {
                    int touch_hi = fabsf(bi[axis + 3] - bj[axis]) <= MERGE_FACE_EPS;
                    int touch_lo = fabsf(bj[axis + 3] - bi[axis]) <= MERGE_FACE_EPS;
                    if (touch_hi || touch_lo) {
                        float nlo = touch_lo ? bj[axis] : bi[axis];
                        float nhi = touch_hi ? bj[axis + 3] : bi[axis + 3];
                        if (nhi - nlo <= MERGE_MAX_SPAN + MERGE_FACE_EPS) {
                            bi[axis] = nlo;
                            bi[axis + 3] = nhi;
                            alive[idx_j] = 0u;
                            merged_any = 1u;
                        }
                    }
                }
            }
        }

        if (merged_any) {
            uint32_t out_n = 0u;
            for (uint32_t i = 0; i < n; i++) {
                if (alive[i]) {
                    if (out_n != i) {
                        memcpy(dst + (size_t)out_n * 6u, dst + (size_t)i * 6u, 6u * sizeof(float));
                    }
                    out_n++;
                }
            }
            n = out_n;
        }
    }
    return n;
}

static void rasterize_occluders_stripe(
    float *depth,
    int stripe_y0,
    int stripe_y1,
    const float vp[16],
    const float *occluders,
    uint32_t occluder_count)
{
    for (uint32_t i = 0; i < occluder_count; i++) {
        const float *b = occluders + (size_t)i * 6u;
        float x0 = b[0], y0 = b[1], z0 = b[2];
        float x1 = b[3], y1 = b[4], z1 = b[5];
        if (x0 >= x1 || y0 >= y1 || z0 >= z1) {
            continue;
        }
        /* Skip if camera (0,0,0) is inside this occluder box. */
        if (x0 <= 0.0f && x1 >= 0.0f && y0 <= 0.0f && y1 >= 0.0f && z0 <= 0.0f && z1 >= 0.0f) {
            continue;
        }

        /* Pre-transform all 8 AABB corners once via base + 3 edge vectors (eliminates up to 12
         * redundant matrix-vector multiplies per box across visible faces). */
        float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        ClipVert c0 = transform_point(vp, x0, y0, z0);
        ClipVert ex = { vp[0] * dx, vp[1] * dx, vp[2] * dx, vp[3] * dx };
        ClipVert ey = { vp[4] * dy, vp[5] * dy, vp[6] * dy, vp[7] * dy };
        ClipVert ez = { vp[8] * dz, vp[9] * dz, vp[10] * dz, vp[11] * dz };

        ClipVert c[8];
        c[0] = c0;
        c[1] = (ClipVert){ c0.x + ex.x, c0.y + ex.y, c0.z + ex.z, c0.w + ex.w };
        c[2] = (ClipVert){ c0.x + ey.x, c0.y + ey.y, c0.z + ey.z, c0.w + ey.w };
        c[3] = (ClipVert){ c[1].x + ey.x, c[1].y + ey.y, c[1].z + ey.z, c[1].w + ey.w };
        c[4] = (ClipVert){ c0.x + ez.x, c0.y + ez.y, c0.z + ez.z, c0.w + ez.w };
        c[5] = (ClipVert){ c[1].x + ez.x, c[1].y + ez.y, c[1].z + ez.z, c[1].w + ez.w };
        c[6] = (ClipVert){ c[2].x + ez.x, c[2].y + ez.y, c[2].z + ez.z, c[2].w + ez.w };
        c[7] = (ClipVert){ c[3].x + ez.x, c[3].y + ez.y, c[3].z + ez.z, c[3].w + ez.w };

        /* Box-level clip-space frustum & stripe trivial rejection (0 divisions). */
        int out_l = 1, out_r = 1, out_b = 1, out_t = 1, out_far = 1, out_near = 1;
        int all_in_front = 1, all_y_pos = 1, all_y_neg = 1;
        for (int k = 0; k < 8; k++) {
            float cx = c[k].x, cy = c[k].y, cz = c[k].z, cw = c[k].w;
            if (cw > 0.0f) {
                if (cx >= -cw) out_l = 0;
                if (cx <=  cw) out_r = 0;
                if (cy >= -cw) out_b = 0;
                if (cy <=  cw) out_t = 0;
                if (cz >= 0.0f) out_far = 0;
                if (cz <=  cw) out_near = 0;
            }
            if (cw < NEAR_W_EPS || cz > cw) {
                all_in_front = 0;
            }
            if (cy <= 0.0f) all_y_pos = 0;
            if (cy >= 0.0f) all_y_neg = 0;
        }
        if (out_l | out_r | out_b | out_t | out_far | out_near) {
            continue;
        }

        if (all_in_front) {
            /* Zero-division clip-space stripe reject: screen_y > 72 iff cy > 0; < 72 iff cy < 0. */
            if (stripe_y1 <= (int)HIZ_STRIPE_H && all_y_pos) {
                continue;
            }
            if (stripe_y0 >= (int)HIZ_STRIPE_H && all_y_neg) {
                continue;
            }

            /* Project 8 corners once and share across all <= 3 visible faces. */
            float px[8], py[8], pz[8];
            for (int k = 0; k < 8; k++) {
                float inv_w = 1.0f / c[k].w;
                px[k] = (c[k].x * inv_w * 0.5f + 0.5f) * (float)HIZ_W;
                py[k] = (c[k].y * inv_w * 0.5f + 0.5f) * (float)HIZ_H;
                pz[k] = c[k].z * inv_w;
            }

            if (x0 > 0.0f) {
                rasterize_projected_quad_stripe(depth, stripe_y0, stripe_y1, px, py, pz, 0, 4, 6, 2);
            } else if (x1 < 0.0f) {
                rasterize_projected_quad_stripe(depth, stripe_y0, stripe_y1, px, py, pz, 1, 3, 7, 5);
            }

            if (y0 > 0.0f) {
                rasterize_projected_quad_stripe(depth, stripe_y0, stripe_y1, px, py, pz, 0, 1, 5, 4);
            } else if (y1 < 0.0f) {
                rasterize_projected_quad_stripe(depth, stripe_y0, stripe_y1, px, py, pz, 2, 6, 7, 3);
            }

            if (z0 > 0.0f) {
                rasterize_projected_quad_stripe(depth, stripe_y0, stripe_y1, px, py, pz, 0, 2, 3, 1);
            } else if (z1 < 0.0f) {
                rasterize_projected_quad_stripe(depth, stripe_y0, stripe_y1, px, py, pz, 4, 5, 7, 6);
            }
        } else {
            /* Near-plane straddling box: clip each visible front face using pre-transformed verts. */
            if (x0 > 0.0f) {
                ClipVert q[4] = { c[0], c[4], c[6], c[2] };
                rasterize_quad_clip_verts(depth, stripe_y0, stripe_y1, q);
            } else if (x1 < 0.0f) {
                ClipVert q[4] = { c[1], c[3], c[7], c[5] };
                rasterize_quad_clip_verts(depth, stripe_y0, stripe_y1, q);
            }

            if (y0 > 0.0f) {
                ClipVert q[4] = { c[0], c[1], c[5], c[4] };
                rasterize_quad_clip_verts(depth, stripe_y0, stripe_y1, q);
            } else if (y1 < 0.0f) {
                ClipVert q[4] = { c[2], c[6], c[7], c[3] };
                rasterize_quad_clip_verts(depth, stripe_y0, stripe_y1, q);
            }

            if (z0 > 0.0f) {
                ClipVert q[4] = { c[0], c[2], c[3], c[1] };
                rasterize_quad_clip_verts(depth, stripe_y0, stripe_y1, q);
            } else if (z1 < 0.0f) {
                ClipVert q[4] = { c[4], c[5], c[7], c[6] };
                rasterize_quad_clip_verts(depth, stripe_y0, stripe_y1, q);
            }
        }
    }
}

/* ============================================================================
 * 4. 4-Level Reverse-Z Hi-Z Pyramid Downsample (NEON vpminq_f32 + Scalar)
 * ============================================================================ */

static void downsample_2x2_rows(
    const float *src,
    uint32_t src_w,
    float *dst,
    uint32_t dst_w,
    uint32_t dst_y0,
    uint32_t dst_y1)
{
    for (uint32_t dy = dst_y0; dy < dst_y1; dy++) {
        const float *r0 = src + (size_t)(dy * 2u) * src_w;
        const float *r1 = r0 + src_w;
        float *out = dst + (size_t)dy * dst_w;

        uint32_t dx = 0u;
#if BOREALIUM_USE_NEON
        for (; dx + 4u <= dst_w; dx += 4u) {
            uint32_t sx = dx * 2u;
            float32x4_t a0 = vld1q_f32(r0 + sx);
            float32x4_t a1 = vld1q_f32(r0 + sx + 4u);
            float32x4_t b0 = vld1q_f32(r1 + sx);
            float32x4_t b1 = vld1q_f32(r1 + sx + 4u);
            float32x4_t m0 = vminq_f32(a0, b0);
            float32x4_t m1 = vminq_f32(a1, b1);
            vst1q_f32(out + dx, vpminq_f32(m0, m1));
        }
#endif
        for (; dx < dst_w; dx++) {
            uint32_t sx = dx * 2u;
            float v0 = r0[sx] < r0[sx + 1u] ? r0[sx] : r0[sx + 1u];
            float v1 = r1[sx] < r1[sx + 1u] ? r1[sx] : r1[sx + 1u];
            out[dx] = v0 < v1 ? v0 : v1;
        }
    }
}

/* ============================================================================
 * 5. Conservative 4-Tap Reverse-Z AABB Occlusion Test (NEON + Scalar)
 * ============================================================================ */

static inline bool test_single_aabb_visible(
    const BorealiumNeonHiZContext *ctx,
    const float vp[16],
    const float *aabb6,
    float expand_margin,
    float depth_bias)
{
    float x0 = aabb6[0] - expand_margin;
    float y0 = aabb6[1] - expand_margin;
    float z0 = aabb6[2] - expand_margin;
    float x1 = aabb6[3] + expand_margin;
    float y1 = aabb6[4] + expand_margin;
    float z1 = aabb6[5] + expand_margin;

    /* Invalid / inverted AABB -> conservatively visible. */
    if (x0 > x1 || y0 > y1 || z0 > z1) {
        return true;
    }

    /* Camera at (0,0,0) inside expanded AABB -> always visible. */
    if (x0 <= 0.0f && x1 >= 0.0f && y0 <= 0.0f && y1 >= 0.0f && z0 <= 0.0f && z1 >= 0.0f) {
        return true;
    }

    float min_sx, max_sx, min_sy, max_sy, max_z;

#if BOREALIUM_USE_NEON
    /* Project 8 AABB corners in two 4-wide NEON batches using incremental dz delta + 2 reciprocals. */
    const float cx_in[4] = { x0, x1, x0, x1 };
    const float cy_in[4] = { y0, y0, y1, y1 };
    float32x4_t vx = vld1q_f32(cx_in);
    float32x4_t vy = vld1q_f32(cy_in);
    float dz = z1 - z0;

    float32x4_t c0x = vmlaq_n_f32(vmlaq_n_f32(vdupq_n_f32(vp[12] + z0 * vp[8]),  vx, vp[0]), vy, vp[4]);
    float32x4_t c0y = vmlaq_n_f32(vmlaq_n_f32(vdupq_n_f32(vp[13] + z0 * vp[9]),  vx, vp[1]), vy, vp[5]);
    float32x4_t c0z = vmlaq_n_f32(vmlaq_n_f32(vdupq_n_f32(vp[14] + z0 * vp[10]), vx, vp[2]), vy, vp[6]);
    float32x4_t c0w = vmlaq_n_f32(vmlaq_n_f32(vdupq_n_f32(vp[15] + z0 * vp[11]), vx, vp[3]), vy, vp[7]);

    float32x4_t c1x = vaddq_f32(c0x, vdupq_n_f32(dz * vp[8]));
    float32x4_t c1y = vaddq_f32(c0y, vdupq_n_f32(dz * vp[9]));
    float32x4_t c1z = vaddq_f32(c0z, vdupq_n_f32(dz * vp[10]));
    float32x4_t c1w = vaddq_f32(c0w, vdupq_n_f32(dz * vp[11]));

    /* Near-plane / behind-camera guard: any corner with w <= eps or z >= w -> visible. */
    float32x4_t veps = vdupq_n_f32(TEST_NEAR_W_EPS);
    uint32x4_t bad0 = vorrq_u32(vcleq_f32(c0w, veps), vcgeq_f32(c0z, c0w));
    uint32x4_t bad1 = vorrq_u32(vcleq_f32(c1w, veps), vcgeq_f32(c1z, c1w));
    if (vmaxvq_u32(vorrq_u32(bad0, bad1)) != 0u) {
        return true;
    }

    /* Clip-space off-screen trivial reject before divisions (0 FDIVs on off-screen boxes). */
    float32x4_t vzero = vdupq_n_f32(0.0f);
    if (vmaxvq_u32(vorrq_u32(vcgeq_f32(vaddq_f32(c0x, c0w), vzero),
                             vcgeq_f32(vaddq_f32(c1x, c1w), vzero))) == 0u) {
        return true;
    }
    if (vmaxvq_u32(vorrq_u32(vcgeq_f32(vsubq_f32(c0w, c0x), vzero),
                             vcgeq_f32(vsubq_f32(c1w, c1x), vzero))) == 0u) {
        return true;
    }
    if (vmaxvq_u32(vorrq_u32(vcgeq_f32(vaddq_f32(c0y, c0w), vzero),
                             vcgeq_f32(vaddq_f32(c1y, c1w), vzero))) == 0u) {
        return true;
    }
    if (vmaxvq_u32(vorrq_u32(vcgeq_f32(vsubq_f32(c0w, c0y), vzero),
                             vcgeq_f32(vsubq_f32(c1w, c1y), vzero))) == 0u) {
        return true;
    }

    /* 2 vector reciprocals + 6 FMULs instead of 6 FDIVs (3x fewer dividers on Apple E-cores). */
    float32x4_t vone  = vdupq_n_f32(1.0f);
    float32x4_t inv0w = vdivq_f32(vone, c0w);
    float32x4_t inv1w = vdivq_f32(vone, c1w);

    float32x4_t ndc0x = vmulq_f32(c0x, inv0w);
    float32x4_t ndc0y = vmulq_f32(c0y, inv0w);
    float32x4_t ndc0z = vmulq_f32(c0z, inv0w);

    float32x4_t ndc1x = vmulq_f32(c1x, inv1w);
    float32x4_t ndc1y = vmulq_f32(c1y, inv1w);
    float32x4_t ndc1z = vmulq_f32(c1z, inv1w);

    float min_nx = vminvq_f32(vminq_f32(ndc0x, ndc1x));
    float max_nx = vmaxvq_f32(vmaxq_f32(ndc0x, ndc1x));
    float min_ny = vminvq_f32(vminq_f32(ndc0y, ndc1y));
    float max_ny = vmaxvq_f32(vmaxq_f32(ndc0y, ndc1y));
    max_z = vmaxvq_f32(vmaxq_f32(ndc0z, ndc1z));

    min_sx = (min_nx * 0.5f + 0.5f) * (float)HIZ_W;
    max_sx = (max_nx * 0.5f + 0.5f) * (float)HIZ_W;
    min_sy = (min_ny * 0.5f + 0.5f) * (float)HIZ_H;
    max_sy = (max_ny * 0.5f + 0.5f) * (float)HIZ_H;
#else
    /* Incremental edge-vector projection + zero-division affine near-plane & off-screen reject. */
    float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
    float c0x = vp[0] * x0 + vp[4] * y0 + vp[8]  * z0 + vp[12];
    float c0y = vp[1] * x0 + vp[5] * y0 + vp[9]  * z0 + vp[13];
    float c0z = vp[2] * x0 + vp[6] * y0 + vp[10] * z0 + vp[14];
    float c0w = vp[3] * x0 + vp[7] * y0 + vp[11] * z0 + vp[15];

    float exx = vp[0] * dx, exy = vp[1] * dx, exz = vp[2] * dx, exw = vp[3] * dx;
    float eyx = vp[4] * dy, eyy = vp[5] * dy, eyz = vp[6] * dy, eyw = vp[7] * dy;
    float ezx = vp[8] * dz, ezy = vp[9] * dz, ezz = vp[10] * dz, ezw = vp[11] * dz;

    /* Exact affine near-plane / behind-camera guard (0 divisions, strictly conservative margin). */
    float min_w = c0w
        + (exw < 0.0f ? exw : 0.0f)
        + (eyw < 0.0f ? eyw : 0.0f)
        + (ezw < 0.0f ? ezw : 0.0f);
    float ex_wmz = exw - exz;
    float ey_wmz = eyw - eyz;
    float ez_wmz = ezw - ezz;
    float min_wmz = (c0w - c0z)
        + (ex_wmz < 0.0f ? ex_wmz : 0.0f)
        + (ey_wmz < 0.0f ? ey_wmz : 0.0f)
        + (ez_wmz < 0.0f ? ez_wmz : 0.0f);
    if (min_w <= TEST_NEAR_W_EPS + 1e-5f || min_wmz <= 1e-5f) {
        return true;
    }

    /* Exact affine off-screen clip-plane reject (0 divisions on off-screen boxes). */
    float dxl = exx + exw, dyl = eyx + eyw, dzl = ezx + ezw;
    if ((c0x + c0w) + (dxl > 0.0f ? dxl : 0.0f) + (dyl > 0.0f ? dyl : 0.0f) + (dzl > 0.0f ? dzl : 0.0f) < 0.0f) {
        return true;
    }
    float dxr = exw - exx, dyr = eyw - eyx, dzr = ezw - ezx;
    if ((c0w - c0x) + (dxr > 0.0f ? dxr : 0.0f) + (dyr > 0.0f ? dyr : 0.0f) + (dzr > 0.0f ? dzr : 0.0f) < 0.0f) {
        return true;
    }
    float dxb = exy + exw, dyb = eyy + eyw, dzb = ezy + ezw;
    if ((c0y + c0w) + (dxb > 0.0f ? dxb : 0.0f) + (dyb > 0.0f ? dyb : 0.0f) + (dzb > 0.0f ? dzb : 0.0f) < 0.0f) {
        return true;
    }
    float dxt = exw - exy, dyt = eyw - eyy, dzt = ezw - ezy;
    if ((c0w - c0y) + (dxt > 0.0f ? dxt : 0.0f) + (dyt > 0.0f ? dyt : 0.0f) + (dzt > 0.0f ? dzt : 0.0f) < 0.0f) {
        return true;
    }

    const float cx_arr[8] = {
        c0x, c0x + exx, c0x + eyx, c0x + exx + eyx,
        c0x + ezx, c0x + exx + ezx, c0x + eyx + ezx, c0x + exx + eyx + ezx
    };
    const float cy_arr[8] = {
        c0y, c0y + exy, c0y + eyy, c0y + exy + eyy,
        c0y + ezy, c0y + exy + ezy, c0y + eyy + ezy, c0y + exy + eyy + ezy
    };
    const float cz_arr[8] = {
        c0z, c0z + exz, c0z + eyz, c0z + exz + eyz,
        c0z + ezz, c0z + exz + ezz, c0z + eyz + ezz, c0z + exz + eyz + ezz
    };
    const float cw_arr[8] = {
        c0w, c0w + exw, c0w + eyw, c0w + exw + eyw,
        c0w + ezw, c0w + exw + ezw, c0w + eyw + ezw, c0w + exw + eyw + ezw
    };

    float min_nx =  1e30f, max_nx = -1e30f;
    float min_ny =  1e30f, max_ny = -1e30f;
    max_z = -1e30f;

    for (int k = 0; k < 8; k++) {
        float inv_w = 1.0f / cw_arr[k];
        float nx = cx_arr[k] * inv_w;
        float ny = cy_arr[k] * inv_w;
        float nz = cz_arr[k] * inv_w;
        if (nx < min_nx) min_nx = nx;
        if (nx > max_nx) max_nx = nx;
        if (ny < min_ny) min_ny = ny;
        if (ny > max_ny) max_ny = ny;
        if (nz > max_z)  max_z  = nz;
    }

    min_sx = (min_nx * 0.5f + 0.5f) * (float)HIZ_W;
    max_sx = (max_nx * 0.5f + 0.5f) * (float)HIZ_W;
    min_sy = (min_ny * 0.5f + 0.5f) * (float)HIZ_H;
    max_sy = (max_ny * 0.5f + 0.5f) * (float)HIZ_H;
#endif

    /* Completely off-screen -> defer conservatively to frustum culler (visible). */
    if (max_sx < 0.0f || min_sx >= (float)HIZ_W || max_sy < 0.0f || min_sy >= (float)HIZ_H) {
        return true;
    }

    /* Conservative pixel range [px0..px1] x [py0..py1] covering entire projected footprint. */
    int px0 = (int)floorf(min_sx - PIXEL_BOUND_EPS);
    int py0 = (int)floorf(min_sy - PIXEL_BOUND_EPS);
    int px1 = (int)floorf(max_sx + PIXEL_BOUND_EPS);
    int py1 = (int)floorf(max_sy + PIXEL_BOUND_EPS);

    if (px0 < 0) px0 = 0;
    if (py0 < 0) py0 = 0;
    if (px1 >= (int)HIZ_W) px1 = (int)HIZ_W - 1;
    if (py1 >= (int)HIZ_H) py1 = (int)HIZ_H - 1;
    if (px0 > px1 || py0 > py1) {
        return true;
    }

    float test_z = (max_z < 0.0f ? 0.0f : max_z) + depth_bias;

    /* Select coarsest pyramid level L in [0..4] where 2x2 taps cover [px0..px1] x [py0..py1]. */
    int level = 0;
    while (level < 4 && (((px1 >> level) - (px0 >> level)) > 1 || ((py1 >> level) - (py0 >> level)) > 1)) {
        level++;
    }

    const float *mips[5] = {
        ctx->depth_mip0, ctx->depth_mip1, ctx->depth_mip2, ctx->depth_mip3, ctx->depth_mip4
    };
    const uint32_t mip_w[5] = {
        HIZ_W, HIZ_M1_W, HIZ_M2_W, HIZ_M3_W, HIZ_M4_W
    };

    const float *mip = mips[level];
    uint32_t mw = mip_w[level];
    int tx0 = px0 >> level;
    int ty0 = py0 >> level;
    int tx1 = px1 >> level;
    int ty1 = py1 >> level;

    if (tx1 - tx0 <= 1 && ty1 - ty0 <= 1) {
        /* Exact O(1) 4-tap conservative Reverse-Z min test. */
        float d00 = mip[(size_t)ty0 * mw + (size_t)tx0];
        float d10 = mip[(size_t)ty0 * mw + (size_t)tx1];
        float d01 = mip[(size_t)ty1 * mw + (size_t)tx0];
        float d11 = mip[(size_t)ty1 * mw + (size_t)tx1];
        float m0 = d00 < d10 ? d00 : d10;
        float m1 = d01 < d11 ? d01 : d11;
        float hiz_min = m0 < m1 ? m0 : m1;
        /* Reverse-Z: occluded strictly iff farthest covered occluder depth > nearest AABB depth + bias. */
        return !(hiz_min > test_z);
    }

    /* Large near box spanning > 2 texels at mip 4 (16x9): exact rectangle scan with early-out. */
    for (int ty = ty0; ty <= ty1; ty++) {
        const float *row = mip + (size_t)ty * mw;
        for (int tx = tx0; tx <= tx1; tx++) {
            if (!(row[tx] > test_z)) {
                return true;
            }
        }
    }
    return false;
}

static uint32_t test_aabb_word_range(
    const BorealiumNeonHiZContext *ctx,
    const float vp[16],
    const float *aabbs,
    uint32_t section_count,
    uint32_t word_start,
    uint32_t word_end,
    float expand_margin,
    float depth_bias,
    uint32_t *out_vis_words)
{
    uint32_t culled = 0u;
    for (uint32_t w = word_start; w < word_end; w++) {
        uint32_t base = w << 5;
        uint32_t end = base + 32u;
        if (end > section_count) {
            end = section_count;
        }
        uint32_t mask = 0u;
        for (uint32_t i = base; i < end; i++) {
            if (test_single_aabb_visible(ctx, vp, aabbs + (size_t)i * 6u, expand_margin, depth_bias)) {
                mask |= (1u << (i - base));
            } else {
                culled++;
            }
        }
        out_vis_words[w] = mask;
    }
    return culled;
}

/* ============================================================================
 * 6. Persistent 2-Worker E-Core Thread Routine
 * ============================================================================ */

static void *hiz_worker_main(void *arg) {
    WorkerArg *wa = (WorkerArg *)arg;
    BorealiumNeonHiZContext *ctx = wa->ctx;
    int id = wa->worker_id;
    free(wa);

    /* Pin to Apple Silicon E-cores when present (safe no-op on x86_64 / homogeneous CPUs). */
    (void)borealium_hw_pin_current_thread_e_cores();

    uint64_t seen_gen = 0ULL;
    const int stripe_y0 = (id == 0) ? 0 : (int)HIZ_STRIPE_H;
    const int stripe_y1 = (id == 0) ? (int)HIZ_STRIPE_H : (int)HIZ_H;

    for (;;) {
        pthread_mutex_lock(&ctx->wake_mtx);
        while (!ctx->shutdown && ctx->submit_gen == seen_gen) {
            pthread_cond_wait(&ctx->wake_cond, &ctx->wake_mtx);
        }
        if (ctx->shutdown) {
            pthread_mutex_unlock(&ctx->wake_mtx);
            return NULL;
        }
        seen_gen = ctx->submit_gen;
        pthread_mutex_unlock(&ctx->wake_mtx);

        int32_t slot_idx = ctx->active_slot;
        HiZSlot *slot = &ctx->slots[slot_idx];
        uint32_t sec_count = ctx->section_count;
        float expand_margin = ctx->expand_margin;
        float depth_bias = ctx->depth_bias;

        uint32_t occ_count = ctx->occluder_count;
        if (occ_count == 0u) {
            /* Zero-occluder fast path (open ocean / sky / void): skip clear + merge + raster +
             * mip downsample + AABB tests completely and publish all-visible bitset in ~2 us! */
            if (id == 0) {
                uint32_t total_words = (sec_count + 31u) >> 5;
                if (total_words > 0u) {
                    memset(slot->vis_words, 0xFF, (size_t)total_words * sizeof(uint32_t));
                    uint32_t rem = sec_count & 31u;
                    if (rem != 0u) {
                        slot->vis_words[total_words - 1u] = (1u << rem) - 1u;
                    }
                }
                uint64_t elapsed = monotonic_now_ns() - ctx->job_start_ns;
                atomic_store_explicit(&ctx->completed_slot, slot_idx, memory_order_relaxed);
                atomic_store_explicit(&ctx->completed_sections, sec_count, memory_order_relaxed);
                atomic_store_explicit(&ctx->completed_culled, 0u, memory_order_relaxed);
                atomic_store_explicit(&ctx->last_elapsed_ns, elapsed, memory_order_relaxed);
                atomic_fetch_add_explicit(&ctx->completed_gen, 1ULL, memory_order_release);
                pthread_mutex_lock(&ctx->wake_mtx);
                atomic_store_explicit(&ctx->busy, 0, memory_order_release);
                pthread_cond_broadcast(&ctx->idle_cond);
                pthread_mutex_unlock(&ctx->wake_mtx);
            }
            continue;
        }

        /* Phase 1: Parallel 72-row clear while Worker 0 merges adjacent occluders off Render Thread. */
        clear_depth_stripe(ctx->depth_mip0, (uint32_t)stripe_y0, (uint32_t)stripe_y1);

        if (id == 0) {
            occ_count = merge_adjacent_occluders(
                slot->occluders, occ_count, ctx->merged_occluders);
            ctx->merged_occluder_count = occ_count;
            atomic_store_explicit(&ctx->merge_ready, 1u, memory_order_release);
        } else {
            uint32_t mspins = 0u;
            while (atomic_load_explicit(&ctx->merge_ready, memory_order_acquire) == 0u) {
                if (++mspins > 4096u) {
                    sched_yield();
                    mspins = 0u;
                } else {
                    cpu_relax();
                }
            }
            occ_count = ctx->merged_occluder_count;
        }

        rasterize_occluders_stripe(ctx->depth_mip0, stripe_y0, stripe_y1, ctx->vp, ctx->merged_occluders, occ_count);

        if (id == 0) {
            downsample_2x2_rows(ctx->depth_mip0, HIZ_W,    ctx->depth_mip1, HIZ_M1_W, 0u, 36u);
            downsample_2x2_rows(ctx->depth_mip1, HIZ_M1_W, ctx->depth_mip2, HIZ_M2_W, 0u, 18u);
            downsample_2x2_rows(ctx->depth_mip2, HIZ_M2_W, ctx->depth_mip3, HIZ_M3_W, 0u, 9u);
        } else {
            downsample_2x2_rows(ctx->depth_mip0, HIZ_W,    ctx->depth_mip1, HIZ_M1_W, 36u, 72u);
            downsample_2x2_rows(ctx->depth_mip1, HIZ_M1_W, ctx->depth_mip2, HIZ_M2_W, 18u, 36u);
            downsample_2x2_rows(ctx->depth_mip2, HIZ_M2_W, ctx->depth_mip3, HIZ_M3_W, 9u, 18u);
        }

        /* Single mid-job atomic barrier: 2nd finisher builds tiny 16x9 Mip 4 and releases sibling. */
        uint32_t arrived = atomic_fetch_add_explicit(&ctx->phase1_done, 1u, memory_order_acq_rel) + 1u;
        if (arrived == 2u) {
            downsample_2x2_rows(ctx->depth_mip3, HIZ_M3_W, ctx->depth_mip4, HIZ_M4_W, 0u, HIZ_M4_H);
            atomic_store_explicit(&ctx->mip4_ready, 1u, memory_order_release);
        } else {
            uint32_t spins = 0u;
            while (atomic_load_explicit(&ctx->mip4_ready, memory_order_acquire) == 0u) {
                if (++spins > 4096u) {
                    sched_yield();
                    spins = 0u;
                } else {
                    cpu_relax();
                }
            }
        }

        /* Phase 2: Parallel AABB cull across disjoint 32-section bitset words. */
        uint32_t total_words = (sec_count + 31u) >> 5;
        uint32_t mid_word = total_words >> 1;
        uint32_t w0 = (id == 0) ? 0u : mid_word;
        uint32_t w1 = (id == 0) ? mid_word : total_words;
        ctx->culled_per_worker[id] = test_aabb_word_range(
            ctx, ctx->vp, slot->aabbs, sec_count, w0, w1, expand_margin, depth_bias, slot->vis_words);

        /* Publish completion from the 2nd worker to finish. */
        uint32_t finished = atomic_fetch_add_explicit(&ctx->phase2_done, 1u, memory_order_acq_rel) + 1u;
        if (finished == 2u) {
            uint32_t total_culled = ctx->culled_per_worker[0] + ctx->culled_per_worker[1];
            uint64_t elapsed = monotonic_now_ns() - ctx->job_start_ns;
            atomic_store_explicit(&ctx->completed_slot, slot_idx, memory_order_relaxed);
            atomic_store_explicit(&ctx->completed_sections, sec_count, memory_order_relaxed);
            atomic_store_explicit(&ctx->completed_culled, total_culled, memory_order_relaxed);
            atomic_store_explicit(&ctx->last_elapsed_ns, elapsed, memory_order_relaxed);
            atomic_fetch_add_explicit(&ctx->completed_gen, 1ULL, memory_order_release);
            pthread_mutex_lock(&ctx->wake_mtx);
            atomic_store_explicit(&ctx->busy, 0, memory_order_release);
            pthread_cond_broadcast(&ctx->idle_cond);
            pthread_mutex_unlock(&ctx->wake_mtx);
        }
    }
}

/* ============================================================================
 * 7. Public C API
 * ============================================================================ */

int borealium_neon_hiz_is_neon_enabled(void) {
    return BOREALIUM_USE_NEON;
}

BorealiumNeonHiZContext *borealium_neon_hiz_create(void) {
    BorealiumNeonHiZContext *ctx = (BorealiumNeonHiZContext *)calloc(1u, sizeof(*ctx));
    if (ctx == NULL) {
        return NULL;
    }

    ctx->merged_occluders = (float *)alloc_aligned64((size_t)MAX_OCCLUDERS * 6u * sizeof(float));
    ctx->depth_mip0 = (float *)alloc_aligned64((size_t)HIZ_W    * HIZ_H    * sizeof(float));
    ctx->depth_mip1 = (float *)alloc_aligned64((size_t)HIZ_M1_W * HIZ_M1_H * sizeof(float));
    ctx->depth_mip2 = (float *)alloc_aligned64((size_t)HIZ_M2_W * HIZ_M2_H * sizeof(float));
    ctx->depth_mip3 = (float *)alloc_aligned64((size_t)HIZ_M3_W * HIZ_M3_H * sizeof(float));
    ctx->depth_mip4 = (float *)alloc_aligned64((size_t)HIZ_M4_W * HIZ_M4_H * sizeof(float));

    if (!ctx->merged_occluders || !ctx->depth_mip0 || !ctx->depth_mip1 || !ctx->depth_mip2 || !ctx->depth_mip3 || !ctx->depth_mip4) {
        borealium_neon_hiz_destroy(ctx);
        return NULL;
    }

    for (uint32_t s = 0; s < SLOT_COUNT; s++) {
        ctx->slots[s].occluders = (float *)alloc_aligned64((size_t)MAX_OCCLUDERS * 6u * sizeof(float));
        ctx->slots[s].aabbs     = (float *)alloc_aligned64((size_t)MAX_SECTIONS  * 6u * sizeof(float));
        ctx->slots[s].vis_words = (uint32_t *)alloc_aligned64((size_t)VIS_WORDS * sizeof(uint32_t));
        if (!ctx->slots[s].occluders || !ctx->slots[s].aabbs || !ctx->slots[s].vis_words) {
            borealium_neon_hiz_destroy(ctx);
            return NULL;
        }
    }

    atomic_init(&ctx->merge_ready, 0u);
    atomic_init(&ctx->phase1_done, 0u);
    atomic_init(&ctx->mip4_ready, 0u);
    atomic_init(&ctx->phase2_done, 0u);
    atomic_init(&ctx->busy, 0);
    atomic_init(&ctx->completed_gen, 0ULL);
    atomic_init(&ctx->completed_slot, -1);
    atomic_init(&ctx->completed_sections, 0u);
    atomic_init(&ctx->completed_culled, 0u);
    atomic_init(&ctx->last_elapsed_ns, 0ULL);

    pthread_mutex_init(&ctx->wake_mtx, NULL);
    pthread_cond_init(&ctx->wake_cond, NULL);
    pthread_condattr_t idle_attr;
    pthread_condattr_init(&idle_attr);
#if defined(CLOCK_MONOTONIC)
    pthread_condattr_setclock(&idle_attr, CLOCK_MONOTONIC);
#endif
    pthread_cond_init(&ctx->idle_cond, &idle_attr);
    pthread_condattr_destroy(&idle_attr);
    ctx->sync_inited = 1;

    for (int i = 0; i < 2; i++) {
        WorkerArg *wa = (WorkerArg *)malloc(sizeof(*wa));
        if (wa == NULL) {
            borealium_neon_hiz_destroy(ctx);
            return NULL;
        }
        wa->ctx = ctx;
        wa->worker_id = i;
        if (pthread_create(&ctx->threads[i], NULL, hiz_worker_main, wa) != 0) {
            free(wa);
            borealium_neon_hiz_destroy(ctx);
            return NULL;
        }
        ctx->threads_started++;
    }

    return ctx;
}

void borealium_neon_hiz_destroy(BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) {
        return;
    }

    if (ctx->threads_started > 0) {
        /* Wait on condvar (zero busy-spin) for any active job before tearing down workers. */
        while (!borealium_neon_hiz_wait_idle(ctx, 1000u)) {
            /* keep waiting cleanly until in-flight E-core job completes */
        }
        pthread_mutex_lock(&ctx->wake_mtx);
        ctx->shutdown = 1;
        pthread_cond_broadcast(&ctx->wake_cond);
        pthread_mutex_unlock(&ctx->wake_mtx);

        for (int i = 0; i < ctx->threads_started; i++) {
            pthread_join(ctx->threads[i], NULL);
        }
        ctx->threads_started = 0;
    }

    if (ctx->sync_inited) {
        pthread_cond_destroy(&ctx->idle_cond);
        pthread_cond_destroy(&ctx->wake_cond);
        pthread_mutex_destroy(&ctx->wake_mtx);
        ctx->sync_inited = 0;
    }

    for (uint32_t s = 0; s < SLOT_COUNT; s++) {
        free(ctx->slots[s].occluders);
        free(ctx->slots[s].aabbs);
        free(ctx->slots[s].vis_words);
    }
    free(ctx->merged_occluders);
    free(ctx->depth_mip0);
    free(ctx->depth_mip1);
    free(ctx->depth_mip2);
    free(ctx->depth_mip3);
    free(ctx->depth_mip4);
    free(ctx);
}

float *borealium_neon_hiz_get_occluder_ptr(BorealiumNeonHiZContext *ctx, int32_t slot) {
    if (ctx == NULL || slot < 0 || (uint32_t)slot >= SLOT_COUNT) return NULL;
    return ctx->slots[slot].occluders;
}

float *borealium_neon_hiz_get_aabb_ptr(BorealiumNeonHiZContext *ctx, int32_t slot) {
    if (ctx == NULL || slot < 0 || (uint32_t)slot >= SLOT_COUNT) return NULL;
    return ctx->slots[slot].aabbs;
}

uint32_t *borealium_neon_hiz_get_vis_ptr(BorealiumNeonHiZContext *ctx, int32_t slot) {
    if (ctx == NULL || slot < 0 || (uint32_t)slot >= SLOT_COUNT) return NULL;
    return ctx->slots[slot].vis_words;
}

const float *borealium_neon_hiz_get_depth_mip0(const BorealiumNeonHiZContext *ctx) {
    return ctx != NULL ? ctx->depth_mip0 : NULL;
}

bool borealium_neon_hiz_submit_async(
    BorealiumNeonHiZContext *ctx,
    int32_t slot,
    const float view_proj_16[16],
    uint32_t occluder_count,
    uint32_t section_count,
    float expand_margin,
    float depth_bias)
{
    if (ctx == NULL || view_proj_16 == NULL || slot < 0 || (uint32_t)slot >= SLOT_COUNT) {
        return false;
    }
    if (occluder_count > MAX_OCCLUDERS || section_count > MAX_SECTIONS) {
        return false;
    }
    if (atomic_load_explicit(&ctx->busy, memory_order_acquire) != 0) {
        return false;
    }

    memcpy(ctx->vp, view_proj_16, 16u * sizeof(float));
    ctx->active_slot = slot;
    ctx->occluder_count = occluder_count;
    ctx->merged_occluder_count = 0u;
    ctx->section_count = section_count;
    ctx->expand_margin = expand_margin;
    ctx->depth_bias = depth_bias;
    ctx->job_start_ns = monotonic_now_ns();

    atomic_store_explicit(&ctx->merge_ready, 0u, memory_order_relaxed);
    atomic_store_explicit(&ctx->phase1_done, 0u, memory_order_relaxed);
    atomic_store_explicit(&ctx->mip4_ready, 0u, memory_order_relaxed);
    atomic_store_explicit(&ctx->phase2_done, 0u, memory_order_relaxed);
    ctx->culled_per_worker[0] = 0u;
    ctx->culled_per_worker[1] = 0u;

    atomic_store_explicit(&ctx->busy, 1, memory_order_release);

    pthread_mutex_lock(&ctx->wake_mtx);
    ctx->submit_gen++;
    pthread_cond_broadcast(&ctx->wake_cond);
    pthread_mutex_unlock(&ctx->wake_mtx);
    return true;
}

bool borealium_neon_hiz_is_busy(const BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) return false;
    return atomic_load_explicit(&ctx->busy, memory_order_acquire) != 0;
}

bool borealium_neon_hiz_wait_idle(BorealiumNeonHiZContext *ctx, uint32_t timeout_ms) {
    if (ctx == NULL) {
        return true;
    }
    if (atomic_load_explicit(&ctx->busy, memory_order_acquire) == 0) {
        return true;
    }
    if (timeout_ms == 0u || !ctx->sync_inited) {
        return false;
    }

    struct timespec ts;
#if defined(CLOCK_MONOTONIC)
    clock_gettime(CLOCK_MONOTONIC, &ts);
#else
    clock_gettime(CLOCK_REALTIME, &ts);
#endif
    uint64_t add_ns = (uint64_t)timeout_ms * 1000000ULL;
    ts.tv_sec += (time_t)(add_ns / 1000000000ULL);
    ts.tv_nsec += (long)(add_ns % 1000000000ULL);
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec += 1;
        ts.tv_nsec -= 1000000000L;
    }

    pthread_mutex_lock(&ctx->wake_mtx);
    while (atomic_load_explicit(&ctx->busy, memory_order_acquire) != 0) {
        int rc = pthread_cond_timedwait(&ctx->idle_cond, &ctx->wake_mtx, &ts);
        if (rc == ETIMEDOUT) {
            break;
        }
    }
    bool idle = (atomic_load_explicit(&ctx->busy, memory_order_acquire) == 0);
    pthread_mutex_unlock(&ctx->wake_mtx);
    return idle;
}

uint64_t borealium_neon_hiz_completed_gen(const BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) return 0ULL;
    return atomic_load_explicit(&ctx->completed_gen, memory_order_acquire);
}

int32_t borealium_neon_hiz_completed_slot(const BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) return -1;
    return atomic_load_explicit(&ctx->completed_slot, memory_order_relaxed);
}

uint32_t borealium_neon_hiz_completed_sections(const BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) return 0u;
    return atomic_load_explicit(&ctx->completed_sections, memory_order_relaxed);
}

uint32_t borealium_neon_hiz_completed_culled(const BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) return 0u;
    return atomic_load_explicit(&ctx->completed_culled, memory_order_relaxed);
}

uint64_t borealium_neon_hiz_last_elapsed_ns(const BorealiumNeonHiZContext *ctx) {
    if (ctx == NULL) return 0ULL;
    return atomic_load_explicit(&ctx->last_elapsed_ns, memory_order_relaxed);
}

uint32_t borealium_neon_hiz_run_sync(
    BorealiumNeonHiZContext *ctx,
    int32_t slot,
    const float view_proj_16[16],
    uint32_t occluder_count,
    uint32_t section_count,
    float expand_margin,
    float depth_bias)
{
    if (ctx == NULL || view_proj_16 == NULL || slot < 0 || (uint32_t)slot >= SLOT_COUNT) {
        return 0u;
    }
    if (occluder_count > MAX_OCCLUDERS || section_count > MAX_SECTIONS) {
        return 0u;
    }
    if (atomic_load_explicit(&ctx->busy, memory_order_acquire) != 0) {
        return 0u;
    }

    uint64_t t0 = monotonic_now_ns();
    HiZSlot *s = &ctx->slots[slot];
    uint32_t culled = 0u;
    uint32_t total_words = (section_count + 31u) >> 5;
    if (occluder_count == 0u) {
        if (total_words > 0u) {
            memset(s->vis_words, 0xFF, (size_t)total_words * sizeof(uint32_t));
            uint32_t rem = section_count & 31u;
            if (rem != 0u) {
                s->vis_words[total_words - 1u] = (1u << rem) - 1u;
            }
        }
    } else {
        uint32_t merged_count = merge_adjacent_occluders(s->occluders, occluder_count, ctx->merged_occluders);

        clear_depth_stripe(ctx->depth_mip0, 0u, HIZ_H);
        rasterize_occluders_stripe(ctx->depth_mip0, 0, (int)HIZ_H, view_proj_16, ctx->merged_occluders, merged_count);

        downsample_2x2_rows(ctx->depth_mip0, HIZ_W,    ctx->depth_mip1, HIZ_M1_W, 0u, HIZ_M1_H);
        downsample_2x2_rows(ctx->depth_mip1, HIZ_M1_W, ctx->depth_mip2, HIZ_M2_W, 0u, HIZ_M2_H);
        downsample_2x2_rows(ctx->depth_mip2, HIZ_M2_W, ctx->depth_mip3, HIZ_M3_W, 0u, HIZ_M3_H);
        downsample_2x2_rows(ctx->depth_mip3, HIZ_M3_W, ctx->depth_mip4, HIZ_M4_W, 0u, HIZ_M4_H);

        culled = test_aabb_word_range(
            ctx, view_proj_16, s->aabbs, section_count, 0u, total_words, expand_margin, depth_bias, s->vis_words);
    }

    uint64_t elapsed = monotonic_now_ns() - t0;
    atomic_store_explicit(&ctx->completed_slot, slot, memory_order_relaxed);
    atomic_store_explicit(&ctx->completed_sections, section_count, memory_order_relaxed);
    atomic_store_explicit(&ctx->completed_culled, culled, memory_order_relaxed);
    atomic_store_explicit(&ctx->last_elapsed_ns, elapsed, memory_order_relaxed);
    atomic_fetch_add_explicit(&ctx->completed_gen, 1ULL, memory_order_release);
    return culled;
}

/* ============================================================================
 * 8. JNI Bridge (Zero-Copy DirectByteBuffer Off-Heap Exposure)
 * ============================================================================ */

#ifndef BOREALIUM_NO_JNI

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeIsNeonEnabled(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)borealium_neon_hiz_is_neon_enabled();
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeExtractInscribedBoxes(
    JNIEnv *env, jclass cls, jlongArray mask64, jintArray outBoxes3)
{
    (void)cls;
    if (mask64 == NULL || outBoxes3 == NULL) {
        return 0;
    }
    if ((*env)->GetArrayLength(env, mask64) < 64 || (*env)->GetArrayLength(env, outBoxes3) < 3) {
        return 0;
    }
    jlong jmask[64];
    (*env)->GetLongArrayRegion(env, mask64, 0, 64, jmask);
    uint64_t cmask[64];
    memcpy(cmask, jmask, sizeof(cmask));

    uint32_t boxes[3] = { 0u, 0u, 0u };
    uint32_t count = borealium_extract_inscribed_boxes(cmask, boxes);
    jint jboxes[3] = { (jint)boxes[0], (jint)boxes[1], (jint)boxes[2] };
    (*env)->SetIntArrayRegion(env, outBoxes3, 0, 3, jboxes);
    return (jint)count;
}

JNIEXPORT jlong JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeCreate(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jlong)(uintptr_t)borealium_neon_hiz_create();
}

JNIEXPORT void JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeDestroy(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    borealium_neon_hiz_destroy((BorealiumNeonHiZContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jobject JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeGetOccluderBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)cls;
    float *ptr = borealium_neon_hiz_get_occluder_ptr((BorealiumNeonHiZContext *)(uintptr_t)ctxPtr, (int32_t)slot);
    if (ptr == NULL) return NULL;
    return (*env)->NewDirectByteBuffer(env, ptr, (jlong)((size_t)MAX_OCCLUDERS * 6u * sizeof(float)));
}

JNIEXPORT jobject JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeGetAabbBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)cls;
    float *ptr = borealium_neon_hiz_get_aabb_ptr((BorealiumNeonHiZContext *)(uintptr_t)ctxPtr, (int32_t)slot);
    if (ptr == NULL) return NULL;
    return (*env)->NewDirectByteBuffer(env, ptr, (jlong)((size_t)MAX_SECTIONS * 6u * sizeof(float)));
}

JNIEXPORT jobject JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeGetVisBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)cls;
    uint32_t *ptr = borealium_neon_hiz_get_vis_ptr((BorealiumNeonHiZContext *)(uintptr_t)ctxPtr, (int32_t)slot);
    if (ptr == NULL) return NULL;
    return (*env)->NewDirectByteBuffer(env, ptr, (jlong)((size_t)VIS_WORDS * sizeof(uint32_t)));
}

JNIEXPORT jboolean JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeSubmitAsync(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot,
    jfloatArray viewProj16, jint occluderCount, jint sectionCount,
    jfloat expandMargin, jfloat depthBias)
{
    (void)cls;
    if (ctxPtr == 0L || viewProj16 == NULL || (*env)->GetArrayLength(env, viewProj16) < 16) {
        return JNI_FALSE;
    }
    jfloat vp[16];
    (*env)->GetFloatArrayRegion(env, viewProj16, 0, 16, vp);
    bool ok = borealium_neon_hiz_submit_async(
        (BorealiumNeonHiZContext *)(uintptr_t)ctxPtr,
        (int32_t)slot, vp,
        (uint32_t)(occluderCount < 0 ? 0 : occluderCount),
        (uint32_t)(sectionCount < 0 ? 0 : sectionCount),
        (float)expandMargin, (float)depthBias);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeRunSync(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot,
    jfloatArray viewProj16, jint occluderCount, jint sectionCount,
    jfloat expandMargin, jfloat depthBias)
{
    (void)cls;
    if (ctxPtr == 0L || viewProj16 == NULL || (*env)->GetArrayLength(env, viewProj16) < 16) {
        return 0;
    }
    jfloat vp[16];
    (*env)->GetFloatArrayRegion(env, viewProj16, 0, 16, vp);
    return (jint)borealium_neon_hiz_run_sync(
        (BorealiumNeonHiZContext *)(uintptr_t)ctxPtr,
        (int32_t)slot, vp,
        (uint32_t)(occluderCount < 0 ? 0 : occluderCount),
        (uint32_t)(sectionCount < 0 ? 0 : sectionCount),
        (float)expandMargin, (float)depthBias);
}

JNIEXPORT jboolean JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeIsBusy(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    return borealium_neon_hiz_is_busy((const BorealiumNeonHiZContext *)(uintptr_t)ctxPtr) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeWaitIdle(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint timeoutMs)
{
    (void)env;
    (void)cls;
    uint32_t ms = (timeoutMs > 0) ? (uint32_t)timeoutMs : 0u;
    return borealium_neon_hiz_wait_idle((BorealiumNeonHiZContext *)(uintptr_t)ctxPtr, ms)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeCompletedGen(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    return (jlong)borealium_neon_hiz_completed_gen((const BorealiumNeonHiZContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeCompletedSlot(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    return (jint)borealium_neon_hiz_completed_slot((const BorealiumNeonHiZContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeCompletedSections(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    return (jint)borealium_neon_hiz_completed_sections((const BorealiumNeonHiZContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeCompletedCulled(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    return (jint)borealium_neon_hiz_completed_culled((const BorealiumNeonHiZContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jlong JNICALL
Java_org_aurora_borealium_hiz2_SoftwareHiZNative_nativeLastElapsedNs(JNIEnv *env, jclass cls, jlong ctxPtr) {
    (void)env;
    (void)cls;
    return (jlong)borealium_neon_hiz_last_elapsed_ns((const BorealiumNeonHiZContext *)(uintptr_t)ctxPtr);
}

#endif /* BOREALIUM_NO_JNI */
