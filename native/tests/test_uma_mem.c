#include "borealium_uma.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void test_copy_and_zero_matrix(void) {
    const size_t sizes[] = {
        0u, 1u, 7u, 15u, 16u, 63u, 64u, 127u, 128u, 129u,
        255u, 256u, 511u, 512u, 1024u, 4096u, 65536u,
        512u * 1024u, 512u * 1024u + 137u, 1024u * 1024u + 31u
    };
    const size_t offsets[] = { 0u, 1u, 15u, 31u, 63u, 127u };
    const size_t max_buf = 1024u * 1024u + 1024u;

    uint8_t *src = (uint8_t *) aligned_alloc(128u, max_buf);
    uint8_t *dst = (uint8_t *) aligned_alloc(128u, max_buf);
    assert(src != NULL && dst != NULL);

    for (size_t i = 0; i < max_buf; i++) {
        src[i] = (uint8_t) ((i * 131u + 17u) & 0xFFu);
    }

    const size_t num_sizes = sizeof(sizes) / sizeof(sizes[0]);
    const size_t num_offs = sizeof(offsets) / sizeof(offsets[0]);

    for (size_t si = 0; si < num_sizes; si++) {
        size_t len = sizes[si];
        for (size_t oi = 0; oi < num_offs; oi++) {
            size_t s_off = offsets[oi];
            size_t d_off = offsets[(oi + 2u) % num_offs];
            size_t guard_start = (d_off > 0u) ? (d_off - 1u) : 0u;

            /* 1. borealium_uma_stream_copy */
            memset(dst, 0xA5, d_off + len + 16u);
            borealium_uma_stream_copy(dst + d_off, src + s_off, len);
            if (d_off > 0u) {
                assert(dst[guard_start] == 0xA5u);
            }
            assert(dst[d_off + len] == 0xA5u);
            assert(memcmp(dst + d_off, src + s_off, len) == 0);

            /* 2. borealium_uma_stream_copy_nt128 */
            memset(dst, 0x5Au, d_off + len + 16u);
            borealium_uma_stream_copy_nt128(dst + d_off, src + s_off, len);
            if (d_off > 0u) {
                assert(dst[guard_start] == 0x5Au);
            }
            assert(dst[d_off + len] == 0x5Au);
            assert(memcmp(dst + d_off, src + s_off, len) == 0);

            /* 3. borealium_uma_zero */
            memset(dst, 0xCCu, d_off + len + 16u);
            borealium_uma_zero(dst + d_off, len);
            if (d_off > 0u) {
                assert(dst[guard_start] == 0xCCu);
            }
            assert(dst[d_off + len] == 0xCCu);
            for (size_t k = 0; k < len; k++) {
                assert(dst[d_off + k] == 0u);
            }
        }
    }

    free(src);
    free(dst);
}

static void test_overlap_and_contrasting_alternating_stress(void) {
    const size_t cap = 768u * 1024u;
    uint8_t *buf = (uint8_t *) aligned_alloc(128u, cap);
    uint8_t *ref = (uint8_t *) aligned_alloc(128u, cap);
    assert(buf != NULL && ref != NULL);

    /* Forward & backward overlap across NT threshold */
    const size_t len = 512u * 1024u + 19u;
    const size_t shift = 137u;
    for (size_t i = 0; i < len; i++) {
        buf[i] = (uint8_t) ((i * 29u + 3u) & 0xFFu);
    }
    memcpy(ref, buf, len);
    borealium_uma_stream_copy(buf + shift, buf, len);
    assert(memcmp(buf + shift, ref, len) == 0);

    borealium_uma_stream_copy_nt128(buf, buf + shift, len);
    assert(memcmp(buf, ref, len) == 0);

    /* Contrasting alternating small/large misaligned stress (0 -> large -> small -> zero) */
    for (size_t iter = 0; iter < 64u; iter++) {
        size_t sz = (iter & 1u) == 0u ? (13u + (iter * 7u) % 250u) : (512u * 1024u + (iter * 17u) % 511u);
        size_t d_off = (iter * 37u) & 127u;
        size_t s_off = (iter * 53u) & 127u;
        for (size_t k = 0; k < sz; k++) {
            ref[s_off + k] = (uint8_t) ((k + iter) & 0xFFu);
        }
        borealium_uma_zero(buf + d_off, sz);
        borealium_uma_stream_copy(buf + d_off, ref + s_off, sz);
        assert(memcmp(buf + d_off, ref + s_off, sz) == 0);
    }

    /* Null safety */
    borealium_uma_stream_copy(NULL, ref, 128u);
    borealium_uma_stream_copy(buf, NULL, 128u);
    borealium_uma_stream_copy_nt128(NULL, ref, 128u);
    borealium_uma_zero(NULL, 128u);

    free(buf);
    free(ref);
}

int main(void) {
    test_copy_and_zero_matrix();
    test_overlap_and_contrasting_alternating_stress();
    printf("test_uma_mem: ALL PASSED\n");
    return 0;
}
