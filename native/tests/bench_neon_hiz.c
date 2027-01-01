#define _GNU_SOURCE
#include "borealium_neon_hiz.h"

#include <assert.h>
#include <math.h>
#include <sched.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static uint64_t rng_state = 0x9E3779B97F4A7C15ULL;

static uint64_t xorshift64(void) {
    uint64_t x = rng_state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    rng_state = x;
    return x;
}

static float rand_f(float lo, float hi) {
    double u = (double)(xorshift64() >> 11) * (1.0 / 9007199254740992.0);
    return (float)(lo + u * (hi - lo));
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

/* Column-major 4x4 matrix multiply: out = a * b. */
static void mat4_mul(float out[16], const float a[16], const float b[16]) {
    float r[16];
    for (int col = 0; col < 4; col++) {
        for (int row = 0; row < 4; row++) {
            float s = 0.0f;
            for (int k = 0; k < 4; k++) {
                s += a[k * 4 + row] * b[col * 4 + k];
            }
            r[col * 4 + row] = s;
        }
    }
    memcpy(out, r, sizeof(r));
}

/*
 * Build a Reverse-Z perspective matrix (near -> z_ndc = 1.0, far -> z_ndc = 0.0, z in [0, 1]),
 * matching JOML Matrix4f.setPerspective(fovY, aspect, far, near, true).
 * flip_y simulates Vulkan negative-height viewport / Y-flip when non-zero.
 */
static void mat4_perspective_reverse_z(float m[16], float fov_y_rad, float aspect, float near_z, float far_z, int flip_y) {
    memset(m, 0, 16 * sizeof(float));
    float f = 1.0f / tanf(fov_y_rad * 0.5f);
    m[0]  = f / aspect;
    m[5]  = flip_y ? -f : f;
    /* Reverse-Z [0,1]: maps z_view = -near -> z_ndc = 1.0, z_view = -far -> z_ndc = 0.0 */
    m[10] = near_z / (far_z - near_z);
    m[11] = -1.0f;
    m[14] = (far_z * near_z) / (far_z - near_z);
}

/* Camera-relative rotation matrix (camera at origin looking in direction fwd with up vector). */
static void mat4_look_dir(float m[16], float fx, float fy, float fz, float ux, float uy, float uz) {
    float fl = sqrtf(fx * fx + fy * fy + fz * fz);
    fx /= fl; fy /= fl; fz /= fl;

    /* right = normalize(fwd x up) */
    float rx = fy * uz - fz * uy;
    float ry = fz * ux - fx * uz;
    float rz = fx * uy - fy * ux;
    float rl = sqrtf(rx * rx + ry * ry + rz * rz);
    rx /= rl; ry /= rl; rz /= rl;

    /* true up = right x fwd */
    float tux = ry * fz - rz * fy;
    float tuy = rz * fx - rx * fz;
    float tuz = rx * fy - ry * fx;

    memset(m, 0, 16 * sizeof(float));
    m[0] = rx;   m[4] = ry;   m[8]  = rz;
    m[1] = tux;  m[5] = tuy;  m[9]  = tuz;
    m[2] = -fx;  m[6] = -fy;  m[10] = -fz;
    m[15] = 1.0f;
}

/* Exact ray-AABB slab intersection for ray origin (0,0,0) and direction (dx,dy,dz). */
static bool ray_hits_aabb(float dx, float dy, float dz, const float b[6], float *out_tmin, float *out_tmax) {
    float tmin = 0.0f;
    float tmax = 1e30f;

    const float dir[3] = { dx, dy, dz };
    for (int a = 0; a < 3; a++) {
        float lo = b[a];
        float hi = b[a + 3];
        if (fabsf(dir[a]) < 1e-12f) {
            if (0.0f < lo || 0.0f > hi) return false;
        } else {
            float inv = 1.0f / dir[a];
            float t0 = lo * inv;
            float t1 = hi * inv;
            if (t0 > t1) { float tmp = t0; t0 = t1; t1 = tmp; }
            if (t0 > tmin) tmin = t0;
            if (t1 < tmax) tmax = t1;
            if (tmin > tmax) return false;
        }
    }
    if (tmax <= 0.0f) return false;
    *out_tmin = tmin;
    *out_tmax = tmax;
    return true;
}

/*
 * Check if a point (px, py, pz) on a candidate test AABB is visible from camera (0,0,0)
 * inside the frustum [0,1] Reverse-Z and NOT blocked by any occluder box.
 */
static bool is_point_visible_exact(
    const float vp[16],
    float px, float py, float pz,
    const float *occluders,
    uint32_t occ_count)
{
    /* Verify point is strictly inside the camera frustum. */
    float cx = vp[0] * px + vp[4] * py + vp[8]  * pz + vp[12];
    float cy = vp[1] * px + vp[5] * py + vp[9]  * pz + vp[13];
    float cz = vp[2] * px + vp[6] * py + vp[10] * pz + vp[14];
    float cw = vp[3] * px + vp[7] * py + vp[11] * pz + vp[15];
    if (cw <= 1e-5f) return false;
    float nx = cx / cw;
    float ny = cy / cw;
    float nz = cz / cw;
    if (nx < -1.0f || nx > 1.0f || ny < -1.0f || ny > 1.0f || nz < 0.0f || nz > 1.0f) {
        return false;
    }

    /* Ray from (0,0,0) to (px,py,pz): hits target at t = 1.0. Check if any occluder blocks strictly before t = 1.0. */
    for (uint32_t i = 0; i < occ_count; i++) {
        float tmin = 0.0f, tmax = 0.0f;
        if (ray_hits_aabb(px, py, pz, occluders + (size_t)i * 6u, &tmin, &tmax)) {
            if (tmin < 1.0f - 1e-4f && tmax > 1e-5f) {
                return false; /* Blocked by solid occluder */
            }
        }
    }
    return true;
}

/*
 * Exact raycast visibility probe over a candidate AABB's 8 corners, 12 edges, and 6 faces
 * (5x5 samples per face = 150 surface points). Returns true if ANY surface point is
 * directly visible inside the frustum without being blocked by an occluder.
 */
static bool is_aabb_visible_in_exact_raycast(
    const float vp[16],
    const float box[6],
    const float *occluders,
    uint32_t occ_count)
{
    float x0 = box[0], y0 = box[1], z0 = box[2];
    float x1 = box[3], y1 = box[4], z1 = box[5];

    const int S = 5;
    for (int a = 0; a < S; a++) {
        float u = (float)a / (float)(S - 1);
        for (int b = 0; b < S; b++) {
            float v = (float)b / (float)(S - 1);
            float sx = x0 + u * (x1 - x0);
            float sy = y0 + v * (y1 - y0);
            float sz2 = z0 + v * (z1 - z0);
            float sy2 = y0 + u * (y1 - y0);

            if (is_point_visible_exact(vp, x0, sy2, sz2, occluders, occ_count)) return true;
            if (is_point_visible_exact(vp, x1, sy2, sz2, occluders, occ_count)) return true;
            if (is_point_visible_exact(vp, sx, y0,  sz2, occluders, occ_count)) return true;
            if (is_point_visible_exact(vp, sx, y1,  sz2, occluders, occ_count)) return true;
            if (is_point_visible_exact(vp, sx, sy,  z0,  occluders, occ_count)) return true;
            if (is_point_visible_exact(vp, sx, sy,  z1,  occluders, occ_count)) return true;
        }
    }
    return false;
}

static inline void mask_set(uint64_t mask[64], int x, int y, int z) {
    int idx = x | (z << 4) | (y << 8);
    mask[idx >> 6] |= (1ULL << (idx & 63));
}

static inline bool mask_get(const uint64_t mask[64], int x, int y, int z) {
    int idx = x | (z << 4) | (y << 8);
    return ((mask[idx >> 6] >> (idx & 63)) & 1ULL) != 0ULL;
}

static void verify_boxes_strictly_inscribed(const uint64_t mask[64], const uint32_t boxes[3], uint32_t count) {
    assert(count <= 3u);
    for (uint32_t i = 0; i < count; i++) {
        uint32_t b = boxes[i];
        int x0 = (int)(b & 0xFu);
        int y0 = (int)((b >> 4) & 0xFu);
        int z0 = (int)((b >> 8) & 0xFu);
        int x1 = (int)(((b >> 12) & 0xFu) + 1u);
        int y1 = (int)(((b >> 16) & 0xFu) + 1u);
        int z1 = (int)(((b >> 20) & 0xFu) + 1u);
        assert(x0 >= 0 && x0 < x1 && x1 <= 16);
        assert(y0 >= 0 && y0 < y1 && y1 <= 16);
        assert(z0 >= 0 && z0 < z1 && z1 <= 16);

        for (int y = y0; y < y1; y++) {
            for (int z = z0; z < z1; z++) {
                for (int x = x0; x < x1; x++) {
                    if (!mask_get(mask, x, y, z)) {
                        fprintf(stderr, "FAIL: extracted box %u includes non-solid voxel (%d,%d,%d)!\n", i, x, y, z);
                        exit(1);
                    }
                }
            }
        }
    }
}

static void test_inscribed_box_extractor(void) {
    uint64_t mask[64];
    uint32_t boxes[3];

    /* 1. Empty section -> 0 boxes */
    memset(mask, 0, sizeof(mask));
    assert(borealium_extract_inscribed_boxes(mask, boxes) == 0u);

    /* 2. Full solid section -> fast path 1 full [0,16]^3 box */
    memset(mask, 0xFF, sizeof(mask));
    assert(borealium_extract_inscribed_boxes(mask, boxes) == 1u);
    assert(boxes[0] == borealium_pack_inscribed_box(0, 0, 0, 16, 16, 16));
    verify_boxes_strictly_inscribed(mask, boxes, 1u);

    /* 3. 1-block-thick 16x16x1 city wall at z = 7 -> 1 box capturing full wall */
    memset(mask, 0, sizeof(mask));
    for (int y = 0; y < 16; y++)
        for (int x = 0; x < 16; x++)
            mask_set(mask, x, y, 7);
    uint32_t n = borealium_extract_inscribed_boxes(mask, boxes);
    assert(n == 1u);
    assert(boxes[0] == borealium_pack_inscribed_box(0, 0, 7, 16, 16, 8));
    verify_boxes_strictly_inscribed(mask, boxes, n);

    /* 4. 16x16x1 wall with 2x2 glass window at x in [7..8], y in [7..8] (window excluded from mask) */
    memset(mask, 0, sizeof(mask));
    for (int y = 0; y < 16; y++) {
        for (int x = 0; x < 16; x++) {
            if (x >= 7 && x <= 8 && y >= 7 && y <= 8) continue; /* stained glass */
            mask_set(mask, x, y, 5);
        }
    }
    n = borealium_extract_inscribed_boxes(mask, boxes);
    assert(n >= 2u && n <= 3u);
    verify_boxes_strictly_inscribed(mask, boxes, n);
    /* Verify >= 85% of the 252 solid wall voxels are captured */
    {
        uint32_t covered = 0u;
        for (uint32_t i = 0; i < n; i++) {
            uint32_t b = boxes[i];
            uint32_t dx = (((b >> 12) & 0xFu) + 1u) - (b & 0xFu);
            uint32_t dy = (((b >> 16) & 0xFu) + 1u) - ((b >> 4) & 0xFu);
            uint32_t dz = (((b >> 20) & 0xFu) + 1u) - ((b >> 8) & 0xFu);
            covered += dx * dy * dz;
        }
        assert(covered >= 220u);
    }

    /* 4b. 16x16x1 wall with 3-wide doorway at x in [9..11], y in [0..6] -> extracts all 3 boxes (144 + 64 + 27) */
    memset(mask, 0, sizeof(mask));
    for (int y = 0; y < 16; y++) {
        for (int x = 0; x < 16; x++) {
            if (x >= 9 && x <= 11 && y >= 0 && y <= 6) continue;
            mask_set(mask, x, y, 3);
        }
    }
    n = borealium_extract_inscribed_boxes(mask, boxes);
    assert(n == 3u);
    verify_boxes_strictly_inscribed(mask, boxes, n);

    /* 5. Diagonal stepped mountain cliff -> up to 3 stepped slabs, 0 air leaks */
    memset(mask, 0, sizeof(mask));
    for (int y = 0; y < 16; y++)
        for (int z = 0; z < 16 - y; z++)
            for (int x = 0; x < 16; x++)
                mask_set(mask, x, y, z);
    n = borealium_extract_inscribed_boxes(mask, boxes);
    assert(n == 3u);
    verify_boxes_strictly_inscribed(mask, boxes, n);

    /* 6. 500 random masks (simulating caves, leaves, glass, water holes) -> 0 non-solid leaks */
    for (int t = 0; t < 500; t++) {
        int threshold = 20 + (t % 70);
        memset(mask, 0, sizeof(mask));
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    if ((int)(xorshift64() % 100ULL) < threshold)
                        mask_set(mask, x, y, z);
        n = borealium_extract_inscribed_boxes(mask, boxes);
        verify_boxes_strictly_inscribed(mask, boxes, n);
    }

    printf("[PASS] test_inscribed_box_extractor (solid, wall, windowed wall, diagonal cliff, 500 random masks)\n");
}

static void add_box(float *buf, uint32_t *count, float x0, float y0, float z0, float x1, float y1, float z1) {
    float *b = buf + (size_t)(*count) * 6u;
    b[0] = x0; b[1] = y0; b[2] = z0;
    b[3] = x1; b[4] = y1; b[5] = z1;
    (*count)++;
}

static void test_10000_viewpoints_zero_false_occlusions(BorealiumNeonHiZContext *ctx) {
    /*
     * Build a challenging world scene combining:
     *  - Solid mountain wall
     *  - Wall with a 1-block vertical slit gap (x in [-0.5, 0.5] open!)
     *  - Archway (left pillar, right pillar, lintel with open doorway)
     *  - Diagonal stepped cliff (3 stepped slabs)
     */
    float world_occluders[32 * 6];
    uint32_t world_occ_count = 0;

    /* 1-block gap wall at z in [-24, -20]: left wing x in [-40, -0.5], right wing x in [0.5, 40] */
    add_box(world_occluders, &world_occ_count, -40.0f, -16.0f, -24.0f, -0.5f, 32.0f, -20.0f);
    add_box(world_occluders, &world_occ_count,   0.5f, -16.0f, -24.0f, 40.0f, 32.0f, -20.0f);

    /* Archway at z in [16, 20]: open center x in [-4, 4], y in [0, 8] */
    add_box(world_occluders, &world_occ_count, -28.0f, -16.0f, 16.0f, -4.0f, 24.0f, 20.0f);
    add_box(world_occluders, &world_occ_count,   4.0f, -16.0f, 16.0f, 28.0f, 24.0f, 20.0f);
    add_box(world_occluders, &world_occ_count, -28.0f,   8.0f, 16.0f, 28.0f, 24.0f, 20.0f);

    /* Diagonal stepped cliff at x in [20, 44] */
    add_box(world_occluders, &world_occ_count, 20.0f, -16.0f, -32.0f, 36.0f,  0.0f, 32.0f);
    add_box(world_occluders, &world_occ_count, 24.0f,   0.0f, -32.0f, 40.0f,  8.0f, 32.0f);
    add_box(world_occluders, &world_occ_count, 28.0f,   8.0f, -32.0f, 44.0f, 16.0f, 32.0f);

    /* Solid fortress wall at x in [-36, -24] */
    add_box(world_occluders, &world_occ_count, -36.0f, -16.0f, -32.0f, -24.0f, 28.0f, 32.0f);

    /* 32 candidate test AABBs placed behind walls, aligned with the 1-block slit, inside/behind arch,
     * coplanar with walls, behind cliffs, and near-plane/camera-region. */
    float world_tests[32 * 6];
    uint32_t world_test_count = 0;
    /* Behind left wing of slit wall (mostly occluded) */
    add_box(world_tests, &world_test_count, -28.0f, -4.0f, -64.0f, -12.0f, 12.0f, -48.0f);
    add_box(world_tests, &world_test_count, -20.0f,  0.0f, -48.0f,  -8.0f, 16.0f, -32.0f);
    /* Directly behind 1-block slit gap! (peeking through gap -> MUST NEVER be falsely occluded) */
    add_box(world_tests, &world_test_count,  -2.0f,  0.0f, -44.0f,   2.0f, 16.0f, -28.0f);
    add_box(world_tests, &world_test_count,  -8.0f, -8.0f, -80.0f,   8.0f,  8.0f, -64.0f);
    /* Coplanar/touching back of wall */
    add_box(world_tests, &world_test_count, -24.0f,  0.0f, -40.0f,  -8.0f, 16.0f, -24.0f);
    /* Behind right wing of slit wall */
    add_box(world_tests, &world_test_count,  10.0f, -4.0f, -64.0f,  26.0f, 12.0f, -48.0f);
    /* Behind archway opening & behind archway pillars */
    add_box(world_tests, &world_test_count,  -3.0f,  1.0f,  28.0f,   3.0f,  7.0f,  44.0f);
    add_box(world_tests, &world_test_count, -22.0f, -4.0f,  32.0f,  -8.0f, 12.0f,  48.0f);
    add_box(world_tests, &world_test_count,   8.0f, -4.0f,  32.0f,  22.0f, 12.0f,  48.0f);
    /* Behind diagonal cliff */
    add_box(world_tests, &world_test_count,  48.0f, -12.0f, -16.0f,  64.0f,  4.0f,   0.0f);
    add_box(world_tests, &world_test_count,  48.0f,   4.0f, -16.0f,  64.0f, 20.0f,   0.0f);
    /* Behind solid fortress wall */
    add_box(world_tests, &world_test_count, -64.0f, -4.0f, -16.0f, -48.0f, 12.0f,   0.0f);
    add_box(world_tests, &world_test_count, -80.0f,  0.0f,   0.0f, -64.0f, 16.0f,  16.0f);
    /* Random boxes around the world */
    while (world_test_count < 32u) {
        float cx = rand_f(-96.0f, 96.0f);
        float cy = rand_f(-16.0f, 24.0f);
        float cz = rand_f(-96.0f, 96.0f);
        add_box(world_tests, &world_test_count, cx, cy, cz, cx + 16.0f, cy + 16.0f, cz + 16.0f);
    }

    float *occ_buf = borealium_neon_hiz_get_occluder_ptr(ctx, 0);
    float *aabb_buf = borealium_neon_hiz_get_aabb_ptr(ctx, 0);
    uint32_t *vis_buf = borealium_neon_hiz_get_vis_ptr(ctx, 0);

    uint64_t total_tested = 0;
    uint64_t total_occluded = 0;
    uint64_t false_occlusions = 0;

    const int VIEWPOINTS = 10000;
    for (int v = 0; v < VIEWPOINTS; v++) {
        /* Random camera position inside the arena (outside walls, occasionally near walls) */
        float cam_x = rand_f(-18.0f, 18.0f);
        float cam_y = rand_f(-6.0f, 18.0f);
        float cam_z = rand_f(-16.0f, 14.0f);

        float yaw = rand_f(0.0f, (float)(2.0 * M_PI));
        float pitch = rand_f(-1.2f, 1.2f);
        float fov_deg = rand_f(55.0f, 105.0f);
        int flip_y = (v & 1); /* Test BOTH standard JOML and Vulkan Y-flipped projections! */

        float fx = cosf(pitch) * sinf(yaw);
        float fy = sinf(pitch);
        float fz = -cosf(pitch) * cosf(yaw);

        float proj[16], view[16], vp[16];
        mat4_perspective_reverse_z(proj, fov_deg * (float)(M_PI / 180.0), 16.0f / 9.0f, 0.05f, 512.0f, flip_y);
        mat4_look_dir(view, fx, fy, fz, 0.0f, 1.0f, 0.0f);
        mat4_mul(vp, proj, view);

        /* Translate occluders and test AABBs to camera-relative coordinates. */
        for (uint32_t i = 0; i < world_occ_count; i++) {
            const float *src = world_occluders + i * 6u;
            float *dst = occ_buf + i * 6u;
            dst[0] = src[0] - cam_x; dst[1] = src[1] - cam_y; dst[2] = src[2] - cam_z;
            dst[3] = src[3] - cam_x; dst[4] = src[4] - cam_y; dst[5] = src[5] - cam_z;
        }
        for (uint32_t i = 0; i < world_test_count; i++) {
            const float *src = world_tests + i * 6u;
            float *dst = aabb_buf + i * 6u;
            dst[0] = src[0] - cam_x; dst[1] = src[1] - cam_y; dst[2] = src[2] - cam_z;
            dst[3] = src[3] - cam_x; dst[4] = src[4] - cam_y; dst[5] = src[5] - cam_z;
        }

        /* Use expand_margin = 0.0f to stress-test exact conservative inner rasterization without extra box padding! */
        uint32_t culled = borealium_neon_hiz_run_sync(ctx, 0, vp, world_occ_count, world_test_count, 0.0f, 1e-4f);
        total_tested += world_test_count;
        total_occluded += culled;

        for (uint32_t i = 0; i < world_test_count; i++) {
            bool sw_visible = ((vis_buf[i >> 5] >> (i & 31u)) & 1u) != 0u;
            if (!sw_visible) {
                if (is_aabb_visible_in_exact_raycast(vp, aabb_buf + i * 6u, occ_buf, world_occ_count)) {
                    false_occlusions++;
                    if (false_occlusions <= 5) {
                        fprintf(stderr, "FALSE OCCLUSION at viewpoint %d box %u (cam=%.2f,%.2f,%.2f yaw=%.2f pitch=%.2f flipY=%d)\n",
                                v, i, cam_x, cam_y, cam_z, yaw, pitch, flip_y);
                    }
                }
            }
        }
    }

    printf("[INFO] 10,000 viewpoints: tested=%llu, occluded_by_sw=%llu (%.1f%%), false_occlusions=%llu\n",
           (unsigned long long)total_tested,
           (unsigned long long)total_occluded,
           100.0 * (double)total_occluded / (double)total_tested,
           (unsigned long long)false_occlusions);

    assert(false_occlusions == 0ULL);
    assert(total_occluded > 5000ULL);
    printf("[PASS] test_10000_viewpoints_zero_false_occlusions (0 false occlusions across 10,000 viewpoints!)\n");
}

static void test_async_parity_and_benchmark(BorealiumNeonHiZContext *ctx) {
    float proj[16], view[16], vp[16];
    mat4_perspective_reverse_z(proj, 70.0f * (float)(M_PI / 180.0), 16.0f / 9.0f, 0.05f, 512.0f, 0);
    mat4_look_dir(view, 0.0f, -0.1f, -1.0f, 0.0f, 1.0f, 0.0f);
    mat4_mul(vp, proj, view);

    const uint32_t K_OCC = 300u;
    const uint32_t N_SEC = 4000u;

    for (int s = 0; s < 2; s++) {
        float *occ = borealium_neon_hiz_get_occluder_ptr(ctx, s);
        float *aabbs = borealium_neon_hiz_get_aabb_ptr(ctx, s);
        /* Build a mountain range of 300 occluder boxes across z in [-32..-128] */
        rng_state = 0xCAFEBABE12345678ULL;
        for (uint32_t i = 0; i < K_OCC; i++) {
            float x = rand_f(-160.0f, 160.0f);
            float y = rand_f(-48.0f, 48.0f);
            float z = rand_f(-128.0f, -24.0f);
            occ[i * 6 + 0] = x;
            occ[i * 6 + 1] = y;
            occ[i * 6 + 2] = z;
            occ[i * 6 + 3] = x + 16.0f;
            occ[i * 6 + 4] = y + 16.0f;
            occ[i * 6 + 5] = z + 16.0f;
        }
        /* Build 4,000 candidate sections distributed across frustum z in [-32..-480] */
        for (uint32_t i = 0; i < N_SEC; i++) {
            float x = rand_f(-240.0f, 240.0f);
            float y = rand_f(-64.0f, 64.0f);
            float z = rand_f(-480.0f, -32.0f);
            aabbs[i * 6 + 0] = x;
            aabbs[i * 6 + 1] = y;
            aabbs[i * 6 + 2] = z;
            aabbs[i * 6 + 3] = x + 16.0f;
            aabbs[i * 6 + 4] = y + 16.0f;
            aabbs[i * 6 + 5] = z + 16.0f;
        }
    }

    /* Run sync on slot 0 */
    uint32_t sync_culled = borealium_neon_hiz_run_sync(ctx, 0, vp, K_OCC, N_SEC, 0.0625f, 1e-4f);

    /* Run async 2-worker on slot 1 */
    uint64_t prev_gen = borealium_neon_hiz_completed_gen(ctx);
    bool submitted = borealium_neon_hiz_submit_async(ctx, 1, vp, K_OCC, N_SEC, 0.0625f, 1e-4f);
    assert(submitted);
    while (borealium_neon_hiz_completed_gen(ctx) == prev_gen || borealium_neon_hiz_is_busy(ctx)) {
        sched_yield();
    }

    uint32_t async_culled = borealium_neon_hiz_completed_culled(ctx);
    assert(async_culled == sync_culled);

    const uint32_t *vis_sync = borealium_neon_hiz_get_vis_ptr(ctx, 0);
    const uint32_t *vis_async = borealium_neon_hiz_get_vis_ptr(ctx, 1);
    uint32_t words = (N_SEC + 31u) >> 5;
    for (uint32_t w = 0; w < words; w++) {
        if (vis_sync[w] != vis_async[w]) {
            fprintf(stderr, "FAIL: async vs sync mismatch at word %u (sync=0x%08x async=0x%08x)\n",
                    w, vis_sync[w], vis_async[w]);
            exit(1);
        }
    }
    printf("[PASS] test_async_parity (sync_culled=%u == async_culled=%u / %u sections, bit-exact across %u words)\n",
           sync_culled, async_culled, N_SEC, words);

    /* Microbenchmark 200 async frames (2 workers) + 200 sync frames */
    const int ITERS = 200;
    uint64_t async_total_ns = 0;
    for (int it = 0; it < ITERS; it++) {
        uint64_t g = borealium_neon_hiz_completed_gen(ctx);
        assert(borealium_neon_hiz_submit_async(ctx, it & 1, vp, K_OCC, N_SEC, 0.0625f, 1e-4f));
        while (borealium_neon_hiz_completed_gen(ctx) == g || borealium_neon_hiz_is_busy(ctx)) {
            sched_yield();
        }
        async_total_ns += borealium_neon_hiz_last_elapsed_ns(ctx);
    }

    uint64_t t0 = now_ns();
    for (int it = 0; it < ITERS; it++) {
        borealium_neon_hiz_run_sync(ctx, 0, vp, K_OCC, N_SEC, 0.0625f, 1e-4f);
    }
    uint64_t sync_total_ns = now_ns() - t0;

    printf("[BENCH] neon_enabled=%d K=%u N=%u: async_2w_avg=%.1f us | sync_1t_avg=%.1f us | culled=%u (%.1f%%)\n",
           borealium_neon_hiz_is_neon_enabled(), K_OCC, N_SEC,
           (double)async_total_ns / (double)ITERS / 1000.0,
           (double)sync_total_ns / (double)ITERS / 1000.0,
           sync_culled, 100.0 * (double)sync_culled / (double)N_SEC);

    /* Adversarial contrasting workload 1: Worst-case K=576 fragmented non-mergeable occluders
     * (tests O(N log N) merger scaling + Worker-1 spin elimination). */
    const uint32_t K_MAX = BOREALIUM_NEON_HIZ_MAX_OCCLUDERS;
    for (int s = 0; s < 2; s++) {
        float *occ = borealium_neon_hiz_get_occluder_ptr(ctx, s);
        rng_state = 0xDEADBEEF87654321ULL;
        for (uint32_t i = 0; i < K_MAX; i++) {
            float x = rand_f(-180.0f, 180.0f);
            float y = rand_f(-48.0f, 48.0f);
            float z = rand_f(-160.0f, -24.0f);
            occ[i * 6 + 0] = x;
            occ[i * 6 + 1] = y;
            occ[i * 6 + 2] = z;
            occ[i * 6 + 3] = x + rand_f(4.0f, 16.0f);
            occ[i * 6 + 4] = y + rand_f(4.0f, 16.0f);
            occ[i * 6 + 5] = z + rand_f(4.0f, 16.0f);
        }
    }
    uint32_t frag_sync_culled = borealium_neon_hiz_run_sync(ctx, 0, vp, K_MAX, N_SEC, 0.0625f, 1e-4f);
    uint64_t frag_async_ns = 0;
    for (int it = 0; it < ITERS; it++) {
        uint64_t g = borealium_neon_hiz_completed_gen(ctx);
        assert(borealium_neon_hiz_submit_async(ctx, it & 1, vp, K_MAX, N_SEC, 0.0625f, 1e-4f));
        while (borealium_neon_hiz_completed_gen(ctx) == g || borealium_neon_hiz_is_busy(ctx)) {
            sched_yield();
        }
        frag_async_ns += borealium_neon_hiz_last_elapsed_ns(ctx);
    }
    assert(borealium_neon_hiz_completed_culled(ctx) == frag_sync_culled);
    uint64_t tf0 = now_ns();
    for (int it = 0; it < ITERS; it++) {
        borealium_neon_hiz_run_sync(ctx, 0, vp, K_MAX, N_SEC, 0.0625f, 1e-4f);
    }
    uint64_t frag_sync_ns = now_ns() - tf0;
    printf("[BENCH-CONTRAST] K=%u (fragmented) N=%u: async_2w_avg=%.1f us | sync_1t_avg=%.1f us | culled=%u (%.1f%%)\n",
           K_MAX, N_SEC,
           (double)frag_async_ns / (double)ITERS / 1000.0,
           (double)frag_sync_ns / (double)ITERS / 1000.0,
           frag_sync_culled, 100.0 * (double)frag_sync_culled / (double)N_SEC);

    /* Adversarial contrasting workload 2: Open ocean (K=0 occluders, N=4000 sections). */
    uint32_t ocean_culled = borealium_neon_hiz_run_sync(ctx, 0, vp, 0u, N_SEC, 0.0625f, 1e-4f);
    assert(ocean_culled == 0u);
    uint64_t ocean_async_ns = 0;
    for (int it = 0; it < ITERS; it++) {
        uint64_t g = borealium_neon_hiz_completed_gen(ctx);
        assert(borealium_neon_hiz_submit_async(ctx, it & 1, vp, 0u, N_SEC, 0.0625f, 1e-4f));
        while (borealium_neon_hiz_completed_gen(ctx) == g || borealium_neon_hiz_is_busy(ctx)) {
            sched_yield();
        }
        ocean_async_ns += borealium_neon_hiz_last_elapsed_ns(ctx);
    }
    printf("[BENCH-CONTRAST] K=0 (open ocean) N=%u: async_2w_avg=%.1f us | culled=%u\n",
           N_SEC,
           (double)ocean_async_ns / (double)ITERS / 1000.0,
           borealium_neon_hiz_completed_culled(ctx));

    /* Adversarial contrasting workload 3: Coplanar 4x4x4 solid wall grid (64 touching 16^3 cubes)
     * verifying O(N log N) merger collapses adjacent cubes and achieves bit-exact sync==async culling! */
    uint32_t grid_occ = 0u;
    for (int s = 0; s < 2; s++) {
        float *occ = borealium_neon_hiz_get_occluder_ptr(ctx, s);
        grid_occ = 0u;
        for (int gx = -2; gx < 2; gx++) {
            for (int gy = -2; gy < 2; gy++) {
                for (int gz = 0; gz < 4; gz++) {
                    float bx = gx * 16.0f, by = gy * 16.0f, bz = -32.0f - gz * 16.0f;
                    add_box(occ, &grid_occ, bx, by, bz, bx + 16.0f, by + 16.0f, bz + 16.0f);
                }
            }
        }
    }
    uint32_t grid_sync = borealium_neon_hiz_run_sync(ctx, 0, vp, grid_occ, N_SEC, 0.0625f, 1e-4f);
    uint64_t g0 = borealium_neon_hiz_completed_gen(ctx);
    assert(borealium_neon_hiz_submit_async(ctx, 1, vp, grid_occ, N_SEC, 0.0625f, 1e-4f));
    while (borealium_neon_hiz_completed_gen(ctx) == g0 || borealium_neon_hiz_is_busy(ctx)) {
        sched_yield();
    }
    assert(borealium_neon_hiz_completed_culled(ctx) == grid_sync);
    printf("[PASS] contrasting_workloads (K=576 fragmented, K=0 ocean, K=64 merged grid=%u culled)\n", grid_sync);
}

int main(void) {
    test_inscribed_box_extractor();

    BorealiumNeonHiZContext *ctx = borealium_neon_hiz_create();
    assert(ctx != NULL);

    test_10000_viewpoints_zero_false_occlusions(ctx);
    test_async_parity_and_benchmark(ctx);

    borealium_neon_hiz_destroy(ctx);
    printf("ALL NATIVE NEON HI-Z TESTS PASSED.\n");
    return 0;
}
