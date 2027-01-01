#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

#if defined(__ARM_NEON) && defined(__aarch64__)
#include <arm_neon.h>
#include <arm_acle.h>
#include <sys/auxv.h>
#ifndef HWCAP_CRC32
#define HWCAP_CRC32 (1UL << 7)
#endif
#define BOREALIUM_USE_NEON 1
#else
#define BOREALIUM_USE_NEON 0
#endif

#include "borealium_common.h"
#include "borealium_mesh.h"

_Static_assert(sizeof(BorealiumSodiumVertex) == BOREALIUM_VERTEX_STRIDE,
               "BorealiumSodiumVertex must match Sodium 0.9.2 CompactChunkVertex (20 bytes)");

typedef struct {
    BorealiumSodiumVertex v[4];
} BorealiumQuad;

_Static_assert(sizeof(BorealiumQuad) == BOREALIUM_QUAD_STRIDE,
               "BorealiumQuad must be 80 bytes");

/*
 * Packed 256-byte off-heap FFM job header matching org.aurora.borealium.ffm.NativeFfmBridge.
 */
typedef struct __attribute__((aligned(128))) {
    uint64_t vertex_data_ptr;     /* offset 0 */
    uint64_t vertex_data_bytes;   /* offset 8 */
    uint64_t scratch_ptr;         /* offset 16 */
    uint64_t scratch_bytes;       /* offset 24 */
    int32_t  segment_array_len;   /* offset 32 */
    uint32_t flags;               /* offset 36 */
    int32_t  vertex_segments[14]; /* offset 40..95 */
    float    out_bounds[6];       /* offset 96..119 */
    uint32_t out_stats[4];        /* offset 120..135 */
    uint32_t _pad[30];            /* offset 136..255 */
} BorealiumMeshJob;

_Static_assert(sizeof(BorealiumMeshJob) == 256u, "BorealiumMeshJob must be 256 bytes");
_Static_assert(offsetof(BorealiumMeshJob, vertex_segments) == 40u, "vertex_segments offset mismatch");
_Static_assert(offsetof(BorealiumMeshJob, out_bounds) == 96u, "out_bounds offset mismatch");
_Static_assert(offsetof(BorealiumMeshJob, out_stats) == 120u, "out_stats offset mismatch");

/* Runtime ARMv8.1+ CRC32 capability probe (keeps Tier 0 ARMv8.0 SIGILL-free). */
static int g_has_hw_crc32 = 0;

__attribute__((constructor))
static void borealium_mesh_probe_isa(void) {
#if BOREALIUM_USE_NEON
    unsigned long hwcap = getauxval(AT_HWCAP);
    g_has_hw_crc32 = ((hwcap & HWCAP_CRC32) != 0UL) ? 1 : 0;
#else
    g_has_hw_crc32 = 0;
#endif
}

/* ============================================================================
 * Per-Worker Reusable Off-Heap Bump Arena (0 malloc/free in steady state)
 * ============================================================================ */

typedef struct {
    uint8_t *base;
    size_t   cap;
    size_t   off;
} MeshBumpArena;

static inline void *arena_alloc(MeshBumpArena *arena, size_t bytes, size_t align, bool *used_heap) {
    if (arena != NULL && arena->base != NULL) {
        size_t mask = align - 1u;
        size_t aligned = (arena->off + mask) & ~mask;
        if (aligned <= arena->cap && bytes <= (arena->cap - aligned)) {
            arena->off = aligned + bytes;
            *used_heap = false;
            return arena->base + aligned;
        }
    }
    *used_heap = true;
    return malloc(bytes > 0u ? bytes : 1u);
}

static inline void arena_free_if_heap(void *ptr, bool used_heap) {
    if (used_heap && ptr != NULL) {
        free(ptr);
    }
}

/* 4-bit coordinate bit-spread LUT for 3D Morton codes (0..15 -> bits at 0,3,6,9). */
static const uint16_t MORTON4_LUT[16] = {
    0x000u, 0x001u, 0x008u, 0x009u,
    0x040u, 0x041u, 0x048u, 0x049u,
    0x200u, 0x201u, 0x208u, 0x209u,
    0x240u, 0x241u, 0x248u, 0x249u
};

bool borealium_mesh_is_neon_enabled(void) {
    return BOREALIUM_USE_NEON != 0;
}

uint16_t borealium_morton3_4bit(uint32_t cx, uint32_t cy, uint32_t cz) {
    return (uint16_t)(MORTON4_LUT[cx & 0xFu] |
                      (MORTON4_LUT[cy & 0xFu] << 1) |
                      (MORTON4_LUT[cz & 0xFu] << 2));
}

static inline uint32_t pack_pos_hi(uint32_t qx, uint32_t qy, uint32_t qz) {
    return ((qx >> 10) & 0x3FFu) |
           (((qy >> 10) & 0x3FFu) << 10) |
           (((qz >> 10) & 0x3FFu) << 20);
}

static inline uint32_t pack_pos_lo(uint32_t qx, uint32_t qy, uint32_t qz) {
    return (qx & 0x3FFu) |
           ((qy & 0x3FFu) << 10) |
           ((qz & 0x3FFu) << 20);
}

static inline float dequantize_pos(uint32_t q) {
    /* Exact inverse of Sodium CompactChunkVertex: pos = q * (32 / 2^20) - 8 = q * 2^-15 - 8 */
    return ((float)q * (1.0f / 32768.0f)) - 8.0f;
}

/* ============================================================================
 * Unpack 4 vertices of a quad (20-bit quantized XYZ) — ARM64 NEON + C11 scalar
 * ============================================================================ */

#if BOREALIUM_USE_NEON

/*
 * Loads 4 x 64-bit (pos_hi, pos_lo) pairs via 4 single-instruction vld1_u32 (ldr d) loads,
 * deinterleaves via uzp1/uzp2, and combines hi/lo with single-instruction vsliq_n_u32 (sli).
 */
static inline void unpack_quad_xyz_vec(
    const BorealiumQuad *q,
    uint32x4_t *out_qx,
    uint32x4_t *out_qy,
    uint32x4_t *out_qz
) {
    const uint8_t *base = (const uint8_t *)q;
    uint32_t p0[2], p1[2], p2[2], p3[2];
    memcpy(p0, base + 0,  8);
    memcpy(p1, base + 20, 8);
    memcpy(p2, base + 40, 8);
    memcpy(p3, base + 60, 8);

    uint32x4_t a01 = vcombine_u32(vld1_u32(p0), vld1_u32(p1));
    uint32x4_t a23 = vcombine_u32(vld1_u32(p2), vld1_u32(p3));
    uint32x4_t v_hi = vuzp1q_u32(a01, a23);
    uint32x4_t v_lo = vuzp2q_u32(a01, a23);
    uint32x4_t mask10 = vdupq_n_u32(0x3FFu);
    uint32x4_t mask20 = vdupq_n_u32(0xFFFFFu);

    *out_qx = vandq_u32(vsliq_n_u32(vandq_u32(v_lo, mask10), v_hi, 10), mask20);
    *out_qy = vandq_u32(vsliq_n_u32(vandq_u32(vshrq_n_u32(v_lo, 10), mask10), vshrq_n_u32(v_hi, 10), 10), mask20);
    *out_qz = vandq_u32(vsliq_n_u32(vandq_u32(vshrq_n_u32(v_lo, 20), mask10), vshrq_n_u32(v_hi, 20), 10), mask20);
}

static inline void unpack_quad_xyz_arrays(
    const BorealiumQuad *q,
    uint32_t qx[4],
    uint32_t qy[4],
    uint32_t qz[4]
) {
    uint32x4_t vx, vy, vz;
    unpack_quad_xyz_vec(q, &vx, &vy, &vz);
    vst1q_u32(qx, vx);
    vst1q_u32(qy, vy);
    vst1q_u32(qz, vz);
}

#else

static inline void unpack_quad_xyz_arrays(
    const BorealiumQuad *q,
    uint32_t qx[4],
    uint32_t qy[4],
    uint32_t qz[4]
) {
    for (int i = 0; i < 4; ++i) {
        uint32_t hi = q->v[i].pos_hi;
        uint32_t lo = q->v[i].pos_lo;
        qx[i] = ((hi & 0x3FFu) << 10) | (lo & 0x3FFu);
        qy[i] = (((hi >> 10) & 0x3FFu) << 10) | ((lo >> 10) & 0x3FFu);
        qz[i] = (((hi >> 20) & 0x3FFu) << 10) | ((lo >> 20) & 0x3FFu);
    }
}

#endif

/* ============================================================================
 * Pass A: Degenerate / Zero-Area & Exact-Duplicate Quad Elimination
 * Pure scalar 64-bit smull/smsubl cross product (zero GPR<->NEON crossing!).
 * ============================================================================ */

static inline bool is_tri_nonzero_scalar(
    int32_t ax, int32_t ay, int32_t az,
    int32_t bx, int32_t by, int32_t bz
) {
    int64_t cx = (int64_t)ay * (int64_t)bz - (int64_t)az * (int64_t)by;
    int64_t cy = (int64_t)az * (int64_t)bx - (int64_t)ax * (int64_t)bz;
    int64_t cz = (int64_t)ax * (int64_t)by - (int64_t)ay * (int64_t)bx;
    return (cx | cy | cz) != 0;
}

static inline bool quad_is_degenerate(const BorealiumQuad *q) {
    uint32_t qx[4], qy[4], qz[4];
    for (int i = 0; i < 4; ++i) {
        uint32_t hi = q->v[i].pos_hi;
        uint32_t lo = q->v[i].pos_lo;
        qx[i] = ((hi & 0x3FFu) << 10) | (lo & 0x3FFu);
        qy[i] = (((hi >> 10) & 0x3FFu) << 10) | ((lo >> 10) & 0x3FFu);
        qz[i] = (((hi >> 20) & 0x3FFu) << 10) | ((lo >> 20) & 0x3FFu);
    }

    int32_t e1x = (int32_t)qx[1] - (int32_t)qx[0];
    int32_t e1y = (int32_t)qy[1] - (int32_t)qy[0];
    int32_t e1z = (int32_t)qz[1] - (int32_t)qz[0];

    int32_t e2x = (int32_t)qx[2] - (int32_t)qx[0];
    int32_t e2y = (int32_t)qy[2] - (int32_t)qy[0];
    int32_t e2z = (int32_t)qz[2] - (int32_t)qz[0];

    if (is_tri_nonzero_scalar(e1x, e1y, e1z, e2x, e2y, e2z)) {
        return false;
    }

    int32_t e3x = (int32_t)qx[3] - (int32_t)qx[0];
    int32_t e3y = (int32_t)qy[3] - (int32_t)qy[0];
    int32_t e3z = (int32_t)qz[3] - (int32_t)qz[0];

    return !is_tri_nonzero_scalar(e2x, e2y, e2z, e3x, e3y, e3z);
}

static inline int compare_vertex(const BorealiumSodiumVertex *a, const BorealiumSodiumVertex *b) {
    if (a->pos_hi != b->pos_hi) return (a->pos_hi < b->pos_hi) ? -1 : 1;
    if (a->pos_lo != b->pos_lo) return (a->pos_lo < b->pos_lo) ? -1 : 1;
    if (a->color != b->color) return (a->color < b->color) ? -1 : 1;
    if (a->tex != b->tex) return (a->tex < b->tex) ? -1 : 1;
    if (a->light_and_data != b->light_and_data) {
        return (a->light_and_data < b->light_and_data) ? -1 : 1;
    }
    return 0;
}

static inline uint32_t canonical_rotation_start(const BorealiumQuad *q) {
    uint32_t best = 0;
    for (uint32_t cand = 1; cand < 4; ++cand) {
        for (uint32_t off = 0; off < 4; ++off) {
            int cmp = compare_vertex(&q->v[(cand + off) & 3u], &q->v[(best + off) & 3u]);
            if (cmp != 0) {
                if (cmp < 0) best = cand;
                break;
            }
        }
    }
    return best;
}

static inline uint64_t hash_quad_canonical_fnv(const BorealiumQuad *q, uint32_t rot) {
    uint64_t h = 0xCBF29CE484222325ull;
    for (uint32_t i = 0; i < 4; ++i) {
        const BorealiumSodiumVertex *v = &q->v[(rot + i) & 3u];
        uint32_t words[5] = { v->pos_hi, v->pos_lo, v->color, v->tex, v->light_and_data };
        for (int w = 0; w < 5; ++w) {
            h ^= (uint64_t)words[w];
            h *= 0x100000001B3ull;
        }
    }
    h ^= h >> 33;
    h *= 0xFF51AFD7ED558CCDull;
    h ^= h >> 33;
    return h;
}

static inline bool quads_equal_canonical(const BorealiumQuad *a, uint32_t rot_a,
                                         const BorealiumQuad *b, uint32_t rot_b) {
    for (uint32_t i = 0; i < 4; ++i) {
        const BorealiumSodiumVertex *va = &a->v[(rot_a + i) & 3u];
        const BorealiumSodiumVertex *vb = &b->v[(rot_b + i) & 3u];
        if (va->pos_hi != vb->pos_hi ||
            va->pos_lo != vb->pos_lo ||
            va->color != vb->color ||
            va->tex != vb->tex ||
            va->light_and_data != vb->light_and_data) {
            return false;
        }
    }
    return true;
}

typedef struct {
    uint32_t quad_idx_plus1; /* 0 = empty slot */
    uint8_t  rot;
    uint8_t  tag;
} DedupSlot;

#if BOREALIUM_USE_NEON

/*
 * Tier 1+ hardware CRC32C Pass A — strictly isolated inside target("+crc") and only dispatched
 * when runtime getauxval(AT_HWCAP) confirms HWCAP_CRC32, keeping Tier 0 ARMv8.0 SIGILL-free!
 * Uses 2-way parallel crc32cx/crc32cw (~8-10 cycles/quad vs ~60-cycle serial FNV-1a).
 */
__attribute__((noinline, target("+crc")))
static int pass_a_dedup_and_cull_slice_crc32(
    BorealiumQuad *dst_base,
    const BorealiumQuad *src_slice,
    uint32_t quad_count,
    MeshBumpArena *arena,
    uint32_t *out_surviving,
    uint32_t *out_culled
) {
    size_t table_cap = 16u;
    size_t target = (size_t)quad_count * 2u;
    while (table_cap < target && table_cap <= (1u << 24)) {
        table_cap <<= 1;
    }

    size_t arena_mark = (arena != NULL) ? arena->off : 0u;
    DedupSlot stack_table[512];
    DedupSlot *table = stack_table;
    bool used_heap = false;
    if (table_cap > 512u) {
        table = (DedupSlot *)arena_alloc(arena, table_cap * sizeof(DedupSlot), 16u, &used_heap);
        if (!table) {
            return BOREALIUM_MESH_ERR_OOM;
        }
    }
    memset(table, 0, table_cap * sizeof(DedupSlot));

    const size_t mask = table_cap - 1u;
    uint32_t kept = 0u;
    uint32_t culled = 0u;

    for (uint32_t i = 0u; i < quad_count; ++i) {
        const BorealiumQuad *q = &src_slice[i];
        if (quad_is_degenerate(q)) {
            culled++;
            continue;
        }

        uint32_t rot = canonical_rotation_start(q);
        uint32_t c0 = 0x811C9DC5u;
        uint32_t c1 = 0x9E3779B9u;
        for (uint32_t vi = 0u; vi < 4u; ++vi) {
            const BorealiumSodiumVertex *v = &q->v[(rot + vi) & 3u];
            uint64_t w01 = ((uint64_t)v->pos_lo << 32) | (uint64_t)v->pos_hi;
            uint64_t w23 = ((uint64_t)v->tex << 32) | (uint64_t)v->color;
            c0 = __crc32cd(c0, w01);
            c1 = __crc32cd(c1, w23);
            c0 = __crc32cw(c0, v->light_and_data);
        }
        uint64_t h = ((uint64_t)c1 << 32) | (uint64_t)c0;
        uint8_t tag = (uint8_t)(c1 >> 24);
        size_t slot = (size_t)h & mask;
        bool is_dup = false;

        for (size_t probes = 0u; probes < table_cap; ++probes) {
            DedupSlot entry = table[slot];
            if (entry.quad_idx_plus1 == 0u) {
                if (&dst_base[kept] != q) {
                    memmove(&dst_base[kept], q, sizeof(BorealiumQuad));
                }
                table[slot].quad_idx_plus1 = kept + 1u;
                table[slot].rot = (uint8_t)rot;
                table[slot].tag = tag;
                kept++;
                break;
            }
            if (entry.tag == tag &&
                quads_equal_canonical(&dst_base[entry.quad_idx_plus1 - 1u], entry.rot, q, rot)) {
                is_dup = true;
                break;
            }
            slot = (slot + 1u) & mask;
        }

        if (is_dup) {
            culled++;
        }
    }

    arena_free_if_heap(table, used_heap);
    if (arena != NULL && !used_heap && table_cap > 512u) {
        arena->off = arena_mark;
    }

    *out_surviving = kept;
    *out_culled += culled;
    return BOREALIUM_MESH_OK;
}

#endif /* BOREALIUM_USE_NEON */

static int pass_a_dedup_and_cull_slice_tier0(
    BorealiumQuad *dst_base,
    const BorealiumQuad *src_slice,
    uint32_t quad_count,
    MeshBumpArena *arena,
    uint32_t *out_surviving,
    uint32_t *out_culled
) {
    size_t table_cap = 16u;
    size_t target = (size_t)quad_count * 2u;
    while (table_cap < target && table_cap <= (1u << 24)) {
        table_cap <<= 1;
    }

    size_t arena_mark = (arena != NULL) ? arena->off : 0u;
    DedupSlot stack_table[512];
    DedupSlot *table = stack_table;
    bool used_heap = false;
    if (table_cap > 512u) {
        table = (DedupSlot *)arena_alloc(arena, table_cap * sizeof(DedupSlot), 16u, &used_heap);
        if (!table) {
            return BOREALIUM_MESH_ERR_OOM;
        }
    }
    memset(table, 0, table_cap * sizeof(DedupSlot));

    const size_t mask = table_cap - 1u;
    uint32_t kept = 0u;
    uint32_t culled = 0u;

    for (uint32_t i = 0u; i < quad_count; ++i) {
        const BorealiumQuad *q = &src_slice[i];
        if (quad_is_degenerate(q)) {
            culled++;
            continue;
        }

        uint32_t rot = canonical_rotation_start(q);
        uint64_t h = hash_quad_canonical_fnv(q, rot);
        uint8_t tag = (uint8_t)(h >> 56);
        size_t slot = (size_t)h & mask;
        bool is_dup = false;

        for (size_t probes = 0u; probes < table_cap; ++probes) {
            DedupSlot entry = table[slot];
            if (entry.quad_idx_plus1 == 0u) {
                if (&dst_base[kept] != q) {
                    memmove(&dst_base[kept], q, sizeof(BorealiumQuad));
                }
                table[slot].quad_idx_plus1 = kept + 1u;
                table[slot].rot = (uint8_t)rot;
                table[slot].tag = tag;
                kept++;
                break;
            }
            if (entry.tag == tag &&
                quads_equal_canonical(&dst_base[entry.quad_idx_plus1 - 1u], entry.rot, q, rot)) {
                is_dup = true;
                break;
            }
            slot = (slot + 1u) & mask;
        }

        if (is_dup) {
            culled++;
        }
    }

    arena_free_if_heap(table, used_heap);
    if (arena != NULL && !used_heap && table_cap > 512u) {
        arena->off = arena_mark;
    }

    *out_surviving = kept;
    *out_culled += culled;
    return BOREALIUM_MESH_OK;
}

static int pass_a_dedup_and_cull_slice(
    BorealiumQuad *dst_base,
    const BorealiumQuad *src_slice,
    uint32_t quad_count,
    MeshBumpArena *arena,
    uint32_t *out_surviving,
    uint32_t *out_culled
) {
    if (quad_count == 0u) {
        *out_surviving = 0u;
        return BOREALIUM_MESH_OK;
    }
#if BOREALIUM_USE_NEON
    if (g_has_hw_crc32) {
        return pass_a_dedup_and_cull_slice_crc32(dst_base, src_slice, quad_count, arena, out_surviving, out_culled);
    }
#endif
    return pass_a_dedup_and_cull_slice_tier0(dst_base, src_slice, quad_count, arena, out_surviving, out_culled);
}

/* ============================================================================
 * Pass D: Optional Lossless Constant-UV / TileWrap Coplanar Greedy Quad Merger
 * Replaces glibc qsort with inline type-specialized introsort + bump scratch.
 * ============================================================================ */

typedef struct {
    uint32_t w;
    uint32_t u_min;
    uint32_t u_max;
    uint32_t v_min;
    uint32_t v_max;
    uint32_t color;
    uint32_t light_and_data;
    uint32_t tex_c[4];
    uint8_t  corner_order[4];
    int8_t   winding_sign;
    uint8_t  merged;
    uint32_t orig_idx;
} GreedyRect;

static inline int compare_greedy_group(const GreedyRect *a, const GreedyRect *b) {
    if (a->w != b->w) return (a->w < b->w) ? -1 : 1;
    if (a->color != b->color) return (a->color < b->color) ? -1 : 1;
    if (a->light_and_data != b->light_and_data) {
        return (a->light_and_data < b->light_and_data) ? -1 : 1;
    }
    if (a->winding_sign != b->winding_sign) {
        return (a->winding_sign < b->winding_sign) ? -1 : 1;
    }
    for (int i = 0; i < 4; ++i) {
        if (a->tex_c[i] != b->tex_c[i]) return (a->tex_c[i] < b->tex_c[i]) ? -1 : 1;
    }
    return 0;
}

static inline bool greedy_u_less(const GreedyRect *a, const GreedyRect *b) {
    int g = compare_greedy_group(a, b);
    if (g != 0) return g < 0;
    if (a->v_min != b->v_min) return a->v_min < b->v_min;
    if (a->v_max != b->v_max) return a->v_max < b->v_max;
    if (a->u_min != b->u_min) return a->u_min < b->u_min;
    return a->u_max < b->u_max;
}

static inline bool greedy_v_less(const GreedyRect *a, const GreedyRect *b) {
    int g = compare_greedy_group(a, b);
    if (g != 0) return g < 0;
    if (a->u_min != b->u_min) return a->u_min < b->u_min;
    if (a->u_max != b->u_max) return a->u_max < b->u_max;
    if (a->v_min != b->v_min) return a->v_min < b->v_min;
    return a->v_max < b->v_max;
}

#define DEFINE_GREEDY_INTROSORT(NAME, LESS_FN) \
static void NAME##_insertion(GreedyRect *arr, uint32_t lo, uint32_t hi) { \
    for (uint32_t i = lo + 1u; i < hi; ++i) { \
        GreedyRect key = arr[i]; \
        uint32_t j = i; \
        while (j > lo && LESS_FN(&key, &arr[j - 1u])) { \
            arr[j] = arr[j - 1u]; \
            --j; \
        } \
        arr[j] = key; \
    } \
} \
static void NAME##_sift_down(GreedyRect *arr, uint32_t base, uint32_t root, uint32_t n) { \
    for (;;) { \
        uint32_t child = (root << 1) + 1u; \
        if (child >= n) break; \
        if (child + 1u < n && LESS_FN(&arr[base + child], &arr[base + child + 1u])) { \
            child++; \
        } \
        if (!LESS_FN(&arr[base + root], &arr[base + child])) break; \
        GreedyRect tmp = arr[base + root]; \
        arr[base + root] = arr[base + child]; \
        arr[base + child] = tmp; \
        root = child; \
    } \
} \
static void NAME##_heapsort(GreedyRect *arr, uint32_t lo, uint32_t hi) { \
    uint32_t n = hi - lo; \
    if (n <= 1u) return; \
    for (uint32_t start = n >> 1; start > 0u; --start) { \
        NAME##_sift_down(arr, lo, start - 1u, n); \
    } \
    for (uint32_t end = n - 1u; end > 0u; --end) { \
        GreedyRect tmp = arr[lo]; \
        arr[lo] = arr[lo + end]; \
        arr[lo + end] = tmp; \
        NAME##_sift_down(arr, lo, 0u, end); \
    } \
} \
static void NAME##_impl(GreedyRect *arr, uint32_t lo, uint32_t hi, int depth_limit) { \
    while (hi - lo > 16u) { \
        if (depth_limit == 0) { \
            NAME##_heapsort(arr, lo, hi); \
            return; \
        } \
        --depth_limit; \
        uint32_t mid = lo + ((hi - lo) >> 1); \
        uint32_t last = hi - 1u; \
        if (LESS_FN(&arr[mid], &arr[lo]))   { GreedyRect t = arr[mid]; arr[mid] = arr[lo]; arr[lo] = t; } \
        if (LESS_FN(&arr[last], &arr[lo]))  { GreedyRect t = arr[last]; arr[last] = arr[lo]; arr[lo] = t; } \
        if (LESS_FN(&arr[last], &arr[mid])) { GreedyRect t = arr[last]; arr[last] = arr[mid]; arr[mid] = t; } \
        GreedyRect pivot = arr[mid]; \
        uint32_t i = lo; \
        uint32_t j = last; \
        for (;;) { \
            while (LESS_FN(&arr[i], &pivot)) ++i; \
            while (LESS_FN(&pivot, &arr[j])) --j; \
            if (i >= j) break; \
            GreedyRect t = arr[i]; arr[i] = arr[j]; arr[j] = t; \
            ++i; --j; \
        } \
        uint32_t cut = j + 1u; \
        if (cut - lo < hi - cut) { \
            NAME##_impl(arr, lo, cut, depth_limit); \
            lo = cut; \
        } else { \
            NAME##_impl(arr, cut, hi, depth_limit); \
            hi = cut; \
        } \
    } \
    NAME##_insertion(arr, lo, hi); \
} \
static void NAME(GreedyRect *arr, uint32_t n) { \
    if (n <= 1u) return; \
    int depth = 2 * (31 - __builtin_clz(n)); \
    NAME##_impl(arr, 0u, n, depth); \
}

DEFINE_GREEDY_INTROSORT(introsort_greedy_u, greedy_u_less)
DEFINE_GREEDY_INTROSORT(introsort_greedy_v, greedy_v_less)

static bool extract_mergeable_rect(
    const BorealiumQuad *q,
    int facing,
    bool tile_wrap,
    uint32_t orig_idx,
    GreedyRect *out_rect
) {
    uint32_t color0 = q->v[0].color;
    uint32_t light0 = q->v[0].light_and_data;
    if (q->v[1].color != color0 || q->v[2].color != color0 || q->v[3].color != color0) {
        return false;
    }
    if (q->v[1].light_and_data != light0 ||
        q->v[2].light_and_data != light0 ||
        q->v[3].light_and_data != light0) {
        return false;
    }

    if (!tile_wrap) {
        uint32_t tex0 = q->v[0].tex;
        if (q->v[1].tex != tex0 || q->v[2].tex != tex0 || q->v[3].tex != tex0) {
            return false;
        }
    }

    uint32_t coords[3][4];
    unpack_quad_xyz_arrays(q, coords[0], coords[1], coords[2]);

    int axis_w, axis_u, axis_v;
    switch (facing) {
        case BOREALIUM_FACING_POS_X:
        case BOREALIUM_FACING_NEG_X:
            axis_w = 0; axis_u = 1; axis_v = 2;
            break;
        case BOREALIUM_FACING_POS_Y:
        case BOREALIUM_FACING_NEG_Y:
            axis_w = 1; axis_u = 0; axis_v = 2;
            break;
        case BOREALIUM_FACING_POS_Z:
        case BOREALIUM_FACING_NEG_Z:
            axis_w = 2; axis_u = 0; axis_v = 1;
            break;
        default:
            return false;
    }

    const uint32_t *pw = coords[axis_w];
    uint32_t w0 = pw[0];
    if (pw[1] != w0 || pw[2] != w0 || pw[3] != w0) {
        return false;
    }

    const uint32_t *pu = coords[axis_u];
    const uint32_t *pv = coords[axis_v];

    uint32_t u_min = pu[0], u_max = pu[0];
    uint32_t v_min = pv[0], v_max = pv[0];
    for (int i = 1; i < 4; ++i) {
        if (pu[i] < u_min) u_min = pu[i];
        if (pu[i] > u_max) u_max = pu[i];
        if (pv[i] < v_min) v_min = pv[i];
        if (pv[i] > v_max) v_max = pv[i];
    }

    if (u_min >= u_max || v_min >= v_max) {
        return false;
    }

    uint8_t seen = 0u;
    uint8_t c[4];
    uint32_t tex_c[4] = { 0u, 0u, 0u, 0u };
    for (int i = 0; i < 4; ++i) {
        bool is_u_min = (pu[i] == u_min);
        bool is_u_max = (pu[i] == u_max);
        bool is_v_min = (pv[i] == v_min);
        bool is_v_max = (pv[i] == v_max);
        if ((!is_u_min && !is_u_max) || (!is_v_min && !is_v_max)) {
            return false;
        }
        uint8_t cid = (uint8_t)((is_u_max ? 1u : 0u) | (is_v_max ? 2u : 0u));
        seen |= (uint8_t)(1u << cid);
        c[i] = cid;
        tex_c[cid] = q->v[i].tex;
    }
    if (seen != 0x0Fu) {
        return false;
    }
    for (int i = 0; i < 4; ++i) {
        uint8_t diff = (uint8_t)(c[i] ^ c[(i + 1) & 3]);
        if (diff != 1u && diff != 2u) {
            return false;
        }
    }

    int64_t cross_uv = (int64_t)((int32_t)pu[1] - (int32_t)pu[0]) *
                       (int64_t)((int32_t)pv[2] - (int32_t)pv[0]) -
                       (int64_t)((int32_t)pv[1] - (int32_t)pv[0]) *
                       (int64_t)((int32_t)pu[2] - (int32_t)pu[0]);
    if (cross_uv == 0) {
        return false;
    }

    out_rect->w = w0;
    out_rect->u_min = u_min;
    out_rect->u_max = u_max;
    out_rect->v_min = v_min;
    out_rect->v_max = v_max;
    out_rect->color = color0;
    out_rect->light_and_data = light0;
    for (int i = 0; i < 4; ++i) {
        out_rect->tex_c[i] = tex_c[i];
        out_rect->corner_order[i] = c[i];
    }
    out_rect->winding_sign = (cross_uv > 0) ? 1 : -1;
    out_rect->merged = 0u;
    out_rect->orig_idx = orig_idx;
    return true;
}

static void emit_merged_rect(const GreedyRect *r, int facing, BorealiumQuad *dst) {
    int axis_w, axis_u, axis_v;
    switch (facing) {
        case BOREALIUM_FACING_POS_X:
        case BOREALIUM_FACING_NEG_X:
            axis_w = 0; axis_u = 1; axis_v = 2;
            break;
        case BOREALIUM_FACING_POS_Y:
        case BOREALIUM_FACING_NEG_Y:
            axis_w = 1; axis_u = 0; axis_v = 2;
            break;
        default:
            axis_w = 2; axis_u = 0; axis_v = 1;
            break;
    }

    for (int i = 0; i < 4; ++i) {
        uint8_t cid = r->corner_order[i];
        uint32_t pos[3];
        pos[axis_w] = r->w;
        pos[axis_u] = (cid & 1u) ? r->u_max : r->u_min;
        pos[axis_v] = (cid & 2u) ? r->v_max : r->v_min;

        dst->v[i].pos_hi = pack_pos_hi(pos[0], pos[1], pos[2]);
        dst->v[i].pos_lo = pack_pos_lo(pos[0], pos[1], pos[2]);
        dst->v[i].color = r->color;
        dst->v[i].tex = r->tex_c[cid];
        dst->v[i].light_and_data = r->light_and_data;
    }
}

static int pass_d_greedy_merge_slice(
    BorealiumQuad *slice,
    uint32_t quad_count,
    int facing,
    bool tile_wrap,
    MeshBumpArena *arena,
    uint32_t *out_new_count,
    uint32_t *out_merged
) {
    *out_new_count = quad_count;
    if (quad_count < 2u || facing < 0 || facing >= BOREALIUM_FACING_UNASSIGNED) {
        return BOREALIUM_MESH_OK;
    }

    size_t arena_mark = (arena != NULL) ? arena->off : 0u;
    bool rects_heap = false;
    bool non_heap = false;
    GreedyRect *rects = (GreedyRect *)arena_alloc(arena, (size_t)quad_count * sizeof(GreedyRect), 16u, &rects_heap);
    uint32_t *non_mergeable = (uint32_t *)arena_alloc(arena, (size_t)quad_count * sizeof(uint32_t), 16u, &non_heap);
    if (!rects || !non_mergeable) {
        arena_free_if_heap(rects, rects_heap);
        arena_free_if_heap(non_mergeable, non_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_ERR_OOM;
    }

    uint32_t rect_count = 0u;
    uint32_t non_count = 0u;

    for (uint32_t i = 0u; i < quad_count; ++i) {
        if (extract_mergeable_rect(&slice[i], facing, tile_wrap, i, &rects[rect_count])) {
            rect_count++;
        } else {
            non_mergeable[non_count++] = i;
        }
    }

    if (rect_count < 2u) {
        arena_free_if_heap(rects, rects_heap);
        arena_free_if_heap(non_mergeable, non_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_OK;
    }

    /* Stage 1: Merge touching coplanar rectangles along U (inline introsort, zero qsort). */
    introsort_greedy_u(rects, rect_count);
    uint32_t u_out = 0u;
    for (uint32_t i = 0u; i < rect_count; ++i) {
        if (u_out > 0u) {
            GreedyRect *prev = &rects[u_out - 1u];
            const GreedyRect *cur = &rects[i];
            if (compare_greedy_group(prev, cur) == 0 &&
                prev->v_min == cur->v_min &&
                prev->v_max == cur->v_max &&
                prev->u_max == cur->u_min) {
                prev->u_max = cur->u_max;
                prev->merged = 1u;
                continue;
            }
        }
        if (u_out != i) {
            rects[u_out] = rects[i];
        }
        u_out++;
    }

    /* Stage 2: Merge touching coplanar rectangles along V. */
    introsort_greedy_v(rects, u_out);
    uint32_t v_out = 0u;
    for (uint32_t i = 0u; i < u_out; ++i) {
        if (v_out > 0u) {
            GreedyRect *prev = &rects[v_out - 1u];
            const GreedyRect *cur = &rects[i];
            if (compare_greedy_group(prev, cur) == 0 &&
                prev->u_min == cur->u_min &&
                prev->u_max == cur->u_max &&
                prev->v_max == cur->v_min) {
                prev->v_max = cur->v_max;
                prev->merged = 1u;
                continue;
            }
        }
        if (v_out != i) {
            rects[v_out] = rects[i];
        }
        v_out++;
    }

    uint32_t merged_now = rect_count - v_out;
    if (merged_now == 0u) {
        arena_free_if_heap(rects, rects_heap);
        arena_free_if_heap(non_mergeable, non_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_OK;
    }

    uint32_t new_total = non_count + v_out;
    bool tmp_heap = false;
    BorealiumQuad *tmp = (BorealiumQuad *)arena_alloc(arena, (size_t)new_total * sizeof(BorealiumQuad), 16u, &tmp_heap);
    if (!tmp) {
        arena_free_if_heap(rects, rects_heap);
        arena_free_if_heap(non_mergeable, non_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_ERR_OOM;
    }

    uint32_t out_idx = 0u;
    for (uint32_t i = 0u; i < non_count; ++i) {
        tmp[out_idx++] = slice[non_mergeable[i]];
    }
    for (uint32_t i = 0u; i < v_out; ++i) {
        if (rects[i].merged) {
            emit_merged_rect(&rects[i], facing, &tmp[out_idx++]);
        } else {
            tmp[out_idx++] = slice[rects[i].orig_idx];
        }
    }

    memcpy(slice, tmp, (size_t)new_total * sizeof(BorealiumQuad));

    arena_free_if_heap(tmp, tmp_heap);
    arena_free_if_heap(rects, rects_heap);
    arena_free_if_heap(non_mergeable, non_heap);
    if (arena != NULL) arena->off = arena_mark;

    *out_new_count = new_total;
    *out_merged += merged_now;
    return BOREALIUM_MESH_OK;
}

/* ============================================================================
 * Pass C: Spatial Cache-Locality Ordering (12-bit 3D Morton / Z-Order Radix Sort)
 * Uses NEON vaddvq_u32 centroid + packed 4-byte uint32_t entries + bump scratch.
 * ============================================================================ */

static inline uint32_t quant_to_cell4(uint32_t q_avg) {
    if (q_avg <= (uint32_t)BOREALIUM_POS_ORIGIN_Q) {
        return 0u;
    }
    uint32_t cell = (q_avg - (uint32_t)BOREALIUM_POS_ORIGIN_Q) >> BOREALIUM_POS_BLOCK_SHIFT;
    return (cell > 15u) ? 15u : cell;
}

static inline uint16_t compute_quad_morton_key(const BorealiumQuad *q) {
#if BOREALIUM_USE_NEON
    uint32x4_t vx, vy, vz;
    unpack_quad_xyz_vec(q, &vx, &vy, &vz);
    uint32_t ax = vaddvq_u32(vx) >> 2;
    uint32_t ay = vaddvq_u32(vy) >> 2;
    uint32_t az = vaddvq_u32(vz) >> 2;
    return borealium_morton3_4bit(quant_to_cell4(ax), quant_to_cell4(ay), quant_to_cell4(az));
#else
    uint32_t qx[4], qy[4], qz[4];
    unpack_quad_xyz_arrays(q, qx, qy, qz);
    uint32_t ax = (qx[0] + qx[1] + qx[2] + qx[3]) >> 2;
    uint32_t ay = (qy[0] + qy[1] + qy[2] + qy[3]) >> 2;
    uint32_t az = (qz[0] + qz[1] + qz[2] + qz[3]) >> 2;
    return borealium_morton3_4bit(quant_to_cell4(ax), quant_to_cell4(ay), quant_to_cell4(az));
#endif
}

static int pass_c_spatial_order_slice(BorealiumQuad *slice, uint32_t quad_count, MeshBumpArena *arena) {
    if (quad_count < BOREALIUM_SPATIAL_ORDER_THRESHOLD || quad_count >= (1u << 20)) {
        return BOREALIUM_MESH_OK;
    }

    size_t arena_mark = (arena != NULL) ? arena->off : 0u;
    bool a_heap = false;
    bool b_heap = false;
    /* Packed 4-byte Morton entries: (key12 << 20) | idx20 -> 2x less radix memory traffic. */
    uint32_t *buf_a = (uint32_t *)arena_alloc(arena, (size_t)quad_count * sizeof(uint32_t), 16u, &a_heap);
    uint32_t *buf_b = (uint32_t *)arena_alloc(arena, (size_t)quad_count * sizeof(uint32_t), 16u, &b_heap);
    if (!buf_a || !buf_b) {
        arena_free_if_heap(buf_a, a_heap);
        arena_free_if_heap(buf_b, b_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_ERR_OOM;
    }

    uint32_t counts_lo[64];
    uint32_t counts_hi[64];
    memset(counts_lo, 0, sizeof(counts_lo));
    memset(counts_hi, 0, sizeof(counts_hi));

    bool already_sorted = true;
    uint16_t prev_key = 0u;
    for (uint32_t i = 0u; i < quad_count; ++i) {
        uint16_t k = compute_quad_morton_key(&slice[i]);
        buf_a[i] = ((uint32_t)k << 20) | i;
        counts_lo[k & 63u]++;
        counts_hi[(k >> 6) & 63u]++;
        if (i > 0u && k < prev_key) {
            already_sorted = false;
        }
        prev_key = k;
    }

    if (already_sorted) {
        arena_free_if_heap(buf_a, a_heap);
        arena_free_if_heap(buf_b, b_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_OK;
    }

    /* Stable 2-pass 6-bit LSD radix sort over 12-bit Morton keys (64 buckets). */
    uint32_t sum_lo = 0u, sum_hi = 0u;
    for (int b = 0; b < 64; ++b) {
        uint32_t cl = counts_lo[b]; counts_lo[b] = sum_lo; sum_lo += cl;
        uint32_t ch = counts_hi[b]; counts_hi[b] = sum_hi; sum_hi += ch;
    }

    for (uint32_t i = 0u; i < quad_count; ++i) {
        uint32_t e = buf_a[i];
        buf_b[counts_lo[(e >> 20) & 63u]++] = e;
    }
    for (uint32_t i = 0u; i < quad_count; ++i) {
        uint32_t e = buf_b[i];
        buf_a[counts_hi[(e >> 26) & 63u]++] = e;
    }

    bool tmp_heap = false;
    BorealiumQuad *tmp = (BorealiumQuad *)arena_alloc(arena, (size_t)quad_count * sizeof(BorealiumQuad), 16u, &tmp_heap);
    if (!tmp) {
        arena_free_if_heap(buf_a, a_heap);
        arena_free_if_heap(buf_b, b_heap);
        if (arena != NULL) arena->off = arena_mark;
        return BOREALIUM_MESH_ERR_OOM;
    }

    for (uint32_t i = 0u; i < quad_count; ++i) {
        tmp[i] = slice[buf_a[i] & 0xFFFFFu];
    }
    memcpy(slice, tmp, (size_t)quad_count * sizeof(BorealiumQuad));

    arena_free_if_heap(tmp, tmp_heap);
    arena_free_if_heap(buf_a, a_heap);
    arena_free_if_heap(buf_b, b_heap);
    if (arena != NULL) arena->off = arena_mark;
    return BOREALIUM_MESH_OK;
}

/* ============================================================================
 * Pass B: Tight Per-Section AABB Computation (2x unrolled NEON uzp+sli+vmin/vmax)
 * ============================================================================ */

static void pass_b_compute_tight_aabb(
    const BorealiumQuad *quads,
    uint32_t total_quads,
    BorealiumSectionBounds *out_bounds
) {
    if (total_quads == 0u) {
        out_bounds->min_x = 0.0f;
        out_bounds->min_y = 0.0f;
        out_bounds->min_z = 0.0f;
        out_bounds->max_x = 0.0f;
        out_bounds->max_y = 0.0f;
        out_bounds->max_z = 0.0f;
        return;
    }

#if BOREALIUM_USE_NEON
    uint32x4_t min_x0 = vdupq_n_u32(BOREALIUM_POS_MASK);
    uint32x4_t min_y0 = vdupq_n_u32(BOREALIUM_POS_MASK);
    uint32x4_t min_z0 = vdupq_n_u32(BOREALIUM_POS_MASK);
    uint32x4_t max_x0 = vdupq_n_u32(0u);
    uint32x4_t max_y0 = vdupq_n_u32(0u);
    uint32x4_t max_z0 = vdupq_n_u32(0u);

    uint32x4_t min_x1 = min_x0, min_y1 = min_y0, min_z1 = min_z0;
    uint32x4_t max_x1 = max_x0, max_y1 = max_y0, max_z1 = max_z0;

    uint32_t i = 0u;
    for (; i + 2u <= total_quads; i += 2u) {
        uint32x4_t qx0, qy0, qz0;
        uint32x4_t qx1, qy1, qz1;
        unpack_quad_xyz_vec(&quads[i], &qx0, &qy0, &qz0);
        unpack_quad_xyz_vec(&quads[i + 1u], &qx1, &qy1, &qz1);

        min_x0 = vminq_u32(min_x0, qx0); max_x0 = vmaxq_u32(max_x0, qx0);
        min_y0 = vminq_u32(min_y0, qy0); max_y0 = vmaxq_u32(max_y0, qy0);
        min_z0 = vminq_u32(min_z0, qz0); max_z0 = vmaxq_u32(max_z0, qz0);

        min_x1 = vminq_u32(min_x1, qx1); max_x1 = vmaxq_u32(max_x1, qx1);
        min_y1 = vminq_u32(min_y1, qy1); max_y1 = vmaxq_u32(max_y1, qy1);
        min_z1 = vminq_u32(min_z1, qz1); max_z1 = vmaxq_u32(max_z1, qz1);
    }

    min_x0 = vminq_u32(min_x0, min_x1); max_x0 = vmaxq_u32(max_x0, max_x1);
    min_y0 = vminq_u32(min_y0, min_y1); max_y0 = vmaxq_u32(max_y0, max_y1);
    min_z0 = vminq_u32(min_z0, min_z1); max_z0 = vmaxq_u32(max_z0, max_z1);

    for (; i < total_quads; ++i) {
        uint32x4_t qx, qy, qz;
        unpack_quad_xyz_vec(&quads[i], &qx, &qy, &qz);
        min_x0 = vminq_u32(min_x0, qx); max_x0 = vmaxq_u32(max_x0, qx);
        min_y0 = vminq_u32(min_y0, qy); max_y0 = vmaxq_u32(max_y0, qy);
        min_z0 = vminq_u32(min_z0, qz); max_z0 = vmaxq_u32(max_z0, qz);
    }

    uint32_t f_min_x = vminvq_u32(min_x0);
    uint32_t f_max_x = vmaxvq_u32(max_x0);
    uint32_t f_min_y = vminvq_u32(min_y0);
    uint32_t f_max_y = vmaxvq_u32(max_y0);
    uint32_t f_min_z = vminvq_u32(min_z0);
    uint32_t f_max_z = vmaxvq_u32(max_z0);
#else
    uint32_t f_min_x = BOREALIUM_POS_MASK, f_max_x = 0u;
    uint32_t f_min_y = BOREALIUM_POS_MASK, f_max_y = 0u;
    uint32_t f_min_z = BOREALIUM_POS_MASK, f_max_z = 0u;

    for (uint32_t i = 0u; i < total_quads; ++i) {
        uint32_t qx[4], qy[4], qz[4];
        unpack_quad_xyz_arrays(&quads[i], qx, qy, qz);
        for (int k = 0; k < 4; ++k) {
            if (qx[k] < f_min_x) f_min_x = qx[k];
            if (qx[k] > f_max_x) f_max_x = qx[k];
            if (qy[k] < f_min_y) f_min_y = qy[k];
            if (qy[k] > f_max_y) f_max_y = qy[k];
            if (qz[k] < f_min_z) f_min_z = qz[k];
            if (qz[k] > f_max_z) f_max_z = qz[k];
        }
    }
#endif

    out_bounds->min_x = dequantize_pos(f_min_x);
    out_bounds->min_y = dequantize_pos(f_min_y);
    out_bounds->min_z = dequantize_pos(f_min_z);
    out_bounds->max_x = dequantize_pos(f_max_x);
    out_bounds->max_y = dequantize_pos(f_max_y);
    out_bounds->max_z = dequantize_pos(f_max_z);
}

/* ============================================================================
 * Top-Level Section Mesh Optimizer Entry Points
 * ============================================================================ */

static int optimize_section_mesh_internal(
    void *vertex_data,
    size_t vertex_data_bytes,
    int32_t *vertex_segments,
    int32_t segment_array_len,
    uint32_t flags,
    BorealiumSectionBounds *out_bounds,
    MeshBumpArena *arena
) {
    if (!vertex_segments || !out_bounds) {
        return BOREALIUM_MESH_ERR_ARGS;
    }

    bool paired_format;
    if (segment_array_len == BOREALIUM_FACING_COUNT * 2) {
        paired_format = true;
    } else if (segment_array_len == BOREALIUM_FACING_COUNT) {
        paired_format = false;
    } else {
        return BOREALIUM_MESH_ERR_ARGS;
    }

    memset(out_bounds, 0, sizeof(*out_bounds));

    uint32_t slice_quads[BOREALIUM_FACING_COUNT];
    int32_t slice_facing[BOREALIUM_FACING_COUNT];
    uint64_t total_verts = 0u;

    for (int s = 0; s < BOREALIUM_FACING_COUNT; ++s) {
        int32_t vcount = paired_format ? vertex_segments[s * 2] : vertex_segments[s];
        int32_t facing = paired_format ? vertex_segments[s * 2 + 1] : s;
        if (vcount < 0 || (vcount & 3) != 0) {
            return BOREALIUM_MESH_ERR_BOUNDS;
        }
        if (vcount > 0 && (facing < 0 || facing >= BOREALIUM_FACING_COUNT)) {
            return BOREALIUM_MESH_ERR_BOUNDS;
        }
        slice_quads[s] = (uint32_t)(vcount >> 2);
        slice_facing[s] = facing;
        total_verts += (uint64_t)(uint32_t)vcount;
    }

    uint64_t required_bytes = total_verts * (uint64_t)BOREALIUM_VERTEX_STRIDE;
    if (required_bytes > (uint64_t)vertex_data_bytes) {
        return BOREALIUM_MESH_ERR_BOUNDS;
    }

    uint32_t total_quads_before = (uint32_t)(total_verts >> 2);
    out_bounds->quad_count_before = total_quads_before;

    if (total_quads_before == 0u) {
        out_bounds->quad_count_after = 0u;
        return BOREALIUM_MESH_OK;
    }

    if (!vertex_data) {
        return BOREALIUM_MESH_ERR_ARGS;
    }

    BorealiumQuad *quads = (BorealiumQuad *)vertex_data;

    if ((flags & BOREALIUM_OPT_BOUNDS_ONLY) != 0u) {
        pass_b_compute_tight_aabb(quads, total_quads_before, out_bounds);
        out_bounds->quad_count_after = total_quads_before;
        return BOREALIUM_MESH_OK;
    }

    const bool do_dedup  = (flags & BOREALIUM_OPT_DEDUP_DEGEN) != 0u;
    const bool do_greedy = (flags & (BOREALIUM_OPT_GREEDY_MERGE | BOREALIUM_OPT_GREEDY_TILEWRAP)) != 0u;
    const bool tile_wrap = (flags & BOREALIUM_OPT_GREEDY_TILEWRAP) != 0u;
    const bool do_order  = (flags & BOREALIUM_OPT_SPATIAL_ORDER) != 0u;
    const bool do_bounds = (flags & BOREALIUM_OPT_TIGHT_AABB) != 0u;

    uint32_t read_offset = 0u;
    uint32_t write_offset = 0u;
    uint32_t total_culled = 0u;
    uint32_t total_merged = 0u;

    for (int s = 0; s < BOREALIUM_FACING_COUNT; ++s) {
        uint32_t qcount = slice_quads[s];
        int32_t facing = slice_facing[s];

        if (qcount == 0u) {
            if (paired_format) {
                vertex_segments[s * 2] = 0;
            } else {
                vertex_segments[s] = 0;
            }
            continue;
        }

        BorealiumQuad *src_slice = &quads[read_offset];
        BorealiumQuad *dst_slice = &quads[write_offset];
        uint32_t cur_count = qcount;
        int rc = BOREALIUM_MESH_OK;

        if (do_dedup) {
            rc = pass_a_dedup_and_cull_slice(dst_slice, src_slice, qcount, arena, &cur_count, &total_culled);
            if (rc != BOREALIUM_MESH_OK) {
                return rc;
            }
        } else if (dst_slice != src_slice) {
            memmove(dst_slice, src_slice, (size_t)qcount * sizeof(BorealiumQuad));
        }

        if (do_greedy && cur_count >= 2u && facing >= 0 && facing < BOREALIUM_FACING_UNASSIGNED) {
            uint32_t after_merge = cur_count;
            rc = pass_d_greedy_merge_slice(dst_slice, cur_count, facing, tile_wrap, arena,
                                           &after_merge, &total_merged);
            if (rc != BOREALIUM_MESH_OK) {
                return rc;
            }
            cur_count = after_merge;
        }

        if (do_order && cur_count >= BOREALIUM_SPATIAL_ORDER_THRESHOLD) {
            rc = pass_c_spatial_order_slice(dst_slice, cur_count, arena);
            if (rc != BOREALIUM_MESH_OK) {
                return rc;
            }
        }

        int32_t new_vcount = (int32_t)(cur_count << 2);
        if (paired_format) {
            vertex_segments[s * 2] = new_vcount;
        } else {
            vertex_segments[s] = new_vcount;
        }

        read_offset += qcount;
        write_offset += cur_count;
    }

    out_bounds->quad_count_after = write_offset;
    out_bounds->merged_quads = total_merged;
    out_bounds->degenerate_culled = total_culled;

    if (do_bounds) {
        pass_b_compute_tight_aabb(quads, write_offset, out_bounds);
    }

    return BOREALIUM_MESH_OK;
}

int borealium_optimize_section_mesh(
    void *vertex_data,
    size_t vertex_data_bytes,
    int32_t *vertex_segments,
    int32_t segment_array_len,
    uint32_t flags,
    BorealiumSectionBounds *out_bounds
) {
    return optimize_section_mesh_internal(
        vertex_data, vertex_data_bytes, vertex_segments, segment_array_len, flags, out_bounds, NULL);
}

/* Panama FFM entry point backed by per-worker off-heap scratch arena (zero malloc/free). */
__attribute__((visibility("default")))
int32_t borealium_optimize_section_mesh_job(void *job_ptr) {
    if (job_ptr == NULL) {
        return BOREALIUM_MESH_ERR_ARGS;
    }
    BorealiumMeshJob *job = (BorealiumMeshJob *)job_ptr;
    MeshBumpArena arena = {
        .base = (uint8_t *)(uintptr_t)job->scratch_ptr,
        .cap  = (size_t)job->scratch_bytes,
        .off  = 0u
    };
    BorealiumSectionBounds bounds;
    void *ptr = (job->vertex_data_ptr != 0u) ? (void *)(uintptr_t)job->vertex_data_ptr : NULL;
    int rc = optimize_section_mesh_internal(
        ptr,
        (size_t)job->vertex_data_bytes,
        job->vertex_segments,
        job->segment_array_len,
        job->flags,
        &bounds,
        (arena.base != NULL && arena.cap > 0u) ? &arena : NULL
    );
    if (rc == BOREALIUM_MESH_OK) {
        job->out_bounds[0] = bounds.min_x;
        job->out_bounds[1] = bounds.min_y;
        job->out_bounds[2] = bounds.min_z;
        job->out_bounds[3] = bounds.max_x;
        job->out_bounds[4] = bounds.max_y;
        job->out_bounds[5] = bounds.max_z;
        job->out_stats[0]  = bounds.quad_count_before;
        job->out_stats[1]  = bounds.quad_count_after;
        job->out_stats[2]  = bounds.merged_quads;
        job->out_stats[3]  = bounds.degenerate_culled;
    }
    return (int32_t)rc;
}

/* ============================================================================
 * JNI Bindings (fallback for org.aurora.borealium.mesh.NeonQuadOptimizer)
 * ============================================================================ */

JNIEXPORT jboolean JNICALL
Java_org_aurora_borealium_mesh_NeonQuadOptimizer_nativeIsNeonEnabled(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return borealium_mesh_is_neon_enabled() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_mesh_NeonQuadOptimizer_nativeOptimizeMesh(
    JNIEnv *env,
    jclass cls,
    jlong vertexAddress,
    jint vertexByteLength,
    jintArray vertexSegments,
    jint flags,
    jfloatArray outBounds6,
    jintArray outStats4
) {
    (void)cls;

    if (vertexByteLength < 0 || !vertexSegments) {
        return (jint)BOREALIUM_MESH_ERR_ARGS;
    }

    jsize seg_len = (*env)->GetArrayLength(env, vertexSegments);
    if (seg_len != (jsize)(BOREALIUM_FACING_COUNT * 2) &&
        seg_len != (jsize)BOREALIUM_FACING_COUNT) {
        return (jint)BOREALIUM_MESH_ERR_ARGS;
    }

    jint seg_buf[BOREALIUM_FACING_COUNT * 2];
    (*env)->GetIntArrayRegion(env, vertexSegments, 0, seg_len, seg_buf);
    if ((*env)->ExceptionCheck(env)) {
        return (jint)BOREALIUM_MESH_ERR_ARGS;
    }

    int32_t c_segs[BOREALIUM_FACING_COUNT * 2];
    for (jsize i = 0; i < seg_len; ++i) {
        c_segs[i] = (int32_t)seg_buf[i];
    }

    BorealiumSectionBounds bounds;
    void *ptr = (vertexAddress != 0) ? (void *)(uintptr_t)vertexAddress : NULL;
    int rc = borealium_optimize_section_mesh(
        ptr,
        (size_t)(uint32_t)vertexByteLength,
        c_segs,
        (int32_t)seg_len,
        (uint32_t)flags,
        &bounds
    );

    if (rc != BOREALIUM_MESH_OK) {
        return (jint)rc;
    }

    if (((uint32_t)flags & BOREALIUM_OPT_BOUNDS_ONLY) == 0u) {
        for (jsize i = 0; i < seg_len; ++i) {
            seg_buf[i] = (jint)c_segs[i];
        }
        (*env)->SetIntArrayRegion(env, vertexSegments, 0, seg_len, seg_buf);
    }

    if (outBounds6 && (*env)->GetArrayLength(env, outBounds6) >= 6) {
        jfloat b[6] = {
            bounds.min_x, bounds.min_y, bounds.min_z,
            bounds.max_x, bounds.max_y, bounds.max_z
        };
        (*env)->SetFloatArrayRegion(env, outBounds6, 0, 6, b);
    }

    if (outStats4 && (*env)->GetArrayLength(env, outStats4) >= 4) {
        jint s[4] = {
            (jint)bounds.quad_count_before,
            (jint)bounds.quad_count_after,
            (jint)bounds.merged_quads,
            (jint)bounds.degenerate_culled
        };
        (*env)->SetIntArrayRegion(env, outStats4, 0, 4, s);
    }

    return (jint)BOREALIUM_MESH_OK;
}
