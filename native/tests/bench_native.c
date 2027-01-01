#define _POSIX_C_SOURCE 200809L

#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "borealium_common.h"

_Static_assert(sizeof(BorealiumSodiumVertex) == 20, "BorealiumSodiumVertex must be 20 bytes");
_Static_assert(sizeof(BorealiumSodiumVertex) * 4 == 80, "Borealium quad must be 80 bytes");
_Static_assert(BOREALIUM_ABI_VERSION == 1u, "BOREALIUM_ABI_VERSION must be 1");

static uint64_t monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static inline void pack_sodium_vertex(
    BorealiumSodiumVertex *dst,
    uint32_t qx,
    uint32_t qy,
    uint32_t qz,
    uint32_t rgba,
    uint16_t u16,
    uint16_t v16,
    uint8_t block_light,
    uint8_t sky_light,
    uint8_t material,
    uint8_t section_idx
) {
    uint32_t x_hi = (qx >> 10) & 0x3FFu;
    uint32_t y_hi = (qy >> 10) & 0x3FFu;
    uint32_t z_hi = (qz >> 10) & 0x3FFu;
    uint32_t x_lo = qx & 0x3FFu;
    uint32_t y_lo = qy & 0x3FFu;
    uint32_t z_lo = qz & 0x3FFu;

    dst->pos_hi = (x_hi << 20) | (y_hi << 10) | z_hi;
    dst->pos_lo = (x_lo << 20) | (y_lo << 10) | z_lo;
    dst->color = rgba;
    dst->tex = ((uint32_t)v16 << 16) | (uint32_t)u16;
    dst->light_and_data = ((uint32_t)section_idx << 24)
                        | ((uint32_t)material << 16)
                        | ((uint32_t)sky_light << 8)
                        | (uint32_t)block_light;
}

static int verify_abi_contracts(void) {
    int failures = 0;

    if (BOREALIUM_ABI_VERSION != 1u) {
        fprintf(stderr, "FAIL: BOREALIUM_ABI_VERSION=%u != 1\n", BOREALIUM_ABI_VERSION);
        failures++;
    }

    if (sizeof(BorealiumSodiumVertex) != 20u) {
        fprintf(stderr, "FAIL: sizeof(BorealiumSodiumVertex)=%zu != 20\n",
                sizeof(BorealiumSodiumVertex));
        failures++;
    }

    if (offsetof(BorealiumSodiumVertex, pos_hi) != 0u ||
        offsetof(BorealiumSodiumVertex, pos_lo) != 4u ||
        offsetof(BorealiumSodiumVertex, color) != 8u ||
        offsetof(BorealiumSodiumVertex, tex) != 12u ||
        offsetof(BorealiumSodiumVertex, light_and_data) != 16u) {
        fprintf(stderr, "FAIL: unexpected BorealiumSodiumVertex field offsets\n");
        failures++;
    }

    if (sizeof(BorealiumSectionBounds) < 40u) {
        fprintf(stderr, "FAIL: sizeof(BorealiumSectionBounds)=%zu too small\n",
                sizeof(BorealiumSectionBounds));
        failures++;
    }

    if (sizeof(BorealiumHwInfo) < 96u) {
        fprintf(stderr, "FAIL: sizeof(BorealiumHwInfo)=%zu too small\n",
                sizeof(BorealiumHwInfo));
        failures++;
    }

    printf("ABI checks: %s (abi_version=%u, vertex_bytes=%zu, quad_bytes=%zu, section_bounds=%zu, hw_info=%zu)\n",
           failures == 0 ? "PASS" : "FAIL",
           BOREALIUM_ABI_VERSION,
           sizeof(BorealiumSodiumVertex),
           sizeof(BorealiumSodiumVertex) * 4u,
           sizeof(BorealiumSectionBounds),
           sizeof(BorealiumHwInfo));

    return failures;
}

static int run_vertex_packing_bench(size_t quad_count) {
    size_t vertex_count = quad_count * 4u;
    size_t bytes = vertex_count * sizeof(BorealiumSodiumVertex);
    BorealiumSodiumVertex *buf = (BorealiumSodiumVertex *)malloc(bytes);
    if (!buf) {
        fprintf(stderr, "FAIL: unable to allocate %zu bytes\n", bytes);
        return 1;
    }

    /* Warm up memory pages once */
    memset(buf, 0, bytes);

    uint64_t t0 = monotonic_ns();
    for (size_t q = 0; q < quad_count; q++) {
        uint32_t base = (uint32_t)(q & 0xFFFFFu);
        BorealiumSodiumVertex *v = &buf[q * 4u];
        pack_sodium_vertex(&v[0], base,       base,       base,       0xFFFFFFFFu, 0x1000u, 0x2000u, 15u, 15u, 1u, (uint8_t)q);
        pack_sodium_vertex(&v[1], base + 16u, base,       base,       0xFFFFFFFFu, 0x3000u, 0x2000u, 15u, 15u, 1u, (uint8_t)q);
        pack_sodium_vertex(&v[2], base + 16u, base + 16u, base,       0xFFFFFFFFu, 0x3000u, 0x4000u, 15u, 15u, 1u, (uint8_t)q);
        pack_sodium_vertex(&v[3], base,       base + 16u, base,       0xFFFFFFFFu, 0x1000u, 0x4000u, 15u, 15u, 1u, (uint8_t)q);
    }
    uint64_t t1 = monotonic_ns();

    uint64_t checksum = 0;
    for (size_t i = 0; i < vertex_count; i += 64u) {
        checksum ^= (uint64_t)buf[i].pos_hi ^ ((uint64_t)buf[i].light_and_data << 32);
    }

    uint64_t elapsed_ns = (t1 > t0) ? (t1 - t0) : 1ull;
    double elapsed_ms = (double)elapsed_ns / 1e6;
    double mquads_per_sec = ((double)quad_count / (double)elapsed_ns) * 1e3;
    double gbps = ((double)bytes / (double)elapsed_ns);

    printf("Vertex packing bench: %zu quads (%zu vertices, %.1f MB) in %.2f ms | %.2f Mquads/s | %.2f GB/s | checksum=0x%" PRIx64 "\n",
           quad_count,
           vertex_count,
           (double)bytes / (1024.0 * 1024.0),
           elapsed_ms,
           mquads_per_sec,
           gbps,
           checksum);

    free(buf);
    return 0;
}

int main(int argc, char **argv) {
    size_t quad_count = 1000000u;
    if (argc > 1) {
        long parsed = strtol(argv[1], NULL, 10);
        if (parsed > 0) {
            quad_count = (size_t)parsed;
        }
    }

    int failures = verify_abi_contracts();
    if (failures != 0) {
        return 1;
    }
    if (run_vertex_packing_bench(quad_count) != 0) {
        return 2;
    }
    return 0;
}
