#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#include "borealium_uma.h"

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) && defined(__AVX2__)
#include <immintrin.h>
#endif

#define BOREALIUM_UMA_NT_THRESHOLD (512u * 1024u)

static inline bool ranges_overlap(const uint8_t *dst, const uint8_t *src, size_t len) {
    uintptr_t d = (uintptr_t)dst;
    uintptr_t s = (uintptr_t)src;
    if (d == s || len == 0) {
        return d == s && len > 0;
    }
    if (d > s) {
        return (d - s) < len;
    }
    return (s - d) < len;
}

#if defined(__aarch64__)

/*
 * Apple M4 128-byte cache-line-aligned cached NEON copy:
 * aligns dst to 128 bytes and streams 128 bytes/iter via 4x ldp q + 4x stp q
 * with streaming source prefetch (prfm pldl1strm) 4 cache lines ahead.
 */
static void uma_copy_neon_cached(uint8_t *dst, const uint8_t *src, size_t len) {
    size_t align_head = (128u - ((uintptr_t)dst & 127u)) & 127u;
    if (align_head > len) {
        align_head = len;
    }
    if (align_head > 0) {
        memcpy(dst, src, align_head);
        dst += align_head;
        src += align_head;
        len -= align_head;
    }

    while (len >= 128u) {
        if (len >= 640u) {
            __builtin_prefetch(src + 512, 0, 0);
        }
        __asm__ volatile(
            "ldp q0, q1, [%[s]]\n\t"
            "ldp q2, q3, [%[s], #32]\n\t"
            "ldp q4, q5, [%[s], #64]\n\t"
            "ldp q6, q7, [%[s], #96]\n\t"
            "stp q0, q1, [%[d]]\n\t"
            "stp q2, q3, [%[d], #32]\n\t"
            "stp q4, q5, [%[d], #64]\n\t"
            "stp q6, q7, [%[d], #96]"
            :
            : [s] "r"(src), [d] "r"(dst)
            : "v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7", "memory"
        );
        src += 128;
        dst += 128;
        len -= 128;
    }

    if (len >= 64u) {
        uint8x16_t v0 = vld1q_u8(src);
        uint8x16_t v1 = vld1q_u8(src + 16);
        uint8x16_t v2 = vld1q_u8(src + 32);
        uint8x16_t v3 = vld1q_u8(src + 48);
        vst1q_u8(dst, v0);
        vst1q_u8(dst + 16, v1);
        vst1q_u8(dst + 32, v2);
        vst1q_u8(dst + 48, v3);
        src += 64;
        dst += 64;
        len -= 64;
    }

    if (len > 0) {
        memcpy(dst, src, len);
    }
}

/*
 * Apple M4 128-byte cache-line-aligned non-temporal stream copy:
 * aligns dst to 128 bytes and streams 128 bytes/iter via 4x ldp q + 4x stnp q
 * with streaming source prefetch (prfm pldl1strm), eliminating 50% partial-line
 * RFO traffic and avoiding L1/L2 pollution on Apple Silicon 128-byte cache lines.
 */
static void uma_copy_neon_nontemporal_128(uint8_t *dst, const uint8_t *src, size_t len) {
    size_t align_head = (128u - ((uintptr_t)dst & 127u)) & 127u;
    if (align_head > len) {
        align_head = len;
    }
    if (align_head > 0) {
        memcpy(dst, src, align_head);
        dst += align_head;
        src += align_head;
        len -= align_head;
    }

    while (len >= 128u) {
        if (len >= 640u) {
            __builtin_prefetch(src + 512, 0, 0);
        }
        __asm__ volatile(
            "ldp q0, q1, [%[s]]\n\t"
            "ldp q2, q3, [%[s], #32]\n\t"
            "ldp q4, q5, [%[s], #64]\n\t"
            "ldp q6, q7, [%[s], #96]\n\t"
            "stnp q0, q1, [%[d]]\n\t"
            "stnp q2, q3, [%[d], #32]\n\t"
            "stnp q4, q5, [%[d], #64]\n\t"
            "stnp q6, q7, [%[d], #96]"
            :
            : [s] "r"(src), [d] "r"(dst)
            : "v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7", "memory"
        );
        src += 128;
        dst += 128;
        len -= 128;
    }

    /* Order all non-temporal stores before returning to GPU submission or coherent readers. */
    __asm__ volatile("dmb ishst" ::: "memory");

    if (len > 0) {
        memcpy(dst, src, len);
    }
}

static void uma_zero_neon_128(uint8_t *dst, size_t len, bool nontemporal) {
    size_t align_head = (128u - ((uintptr_t)dst & 127u)) & 127u;
    if (align_head > len) {
        align_head = len;
    }
    if (align_head > 0) {
        memset(dst, 0, align_head);
        dst += align_head;
        len -= align_head;
    }

    size_t blocks = len >> 7;
    if (blocks > 0u) {
        if (nontemporal) {
            __asm__ volatile(
                "movi v0.16b, #0\n\t"
                "1:\n\t"
                "stnp q0, q0, [%[d]]\n\t"
                "stnp q0, q0, [%[d], #32]\n\t"
                "stnp q0, q0, [%[d], #64]\n\t"
                "stnp q0, q0, [%[d], #96]\n\t"
                "add %[d], %[d], #128\n\t"
                "subs %[n], %[n], #1\n\t"
                "b.ne 1b\n\t"
                "dmb ishst"
                : [d] "+r"(dst), [n] "+r"(blocks)
                :
                : "v0", "cc", "memory"
            );
        } else {
            __asm__ volatile(
                "movi v0.16b, #0\n\t"
                "1:\n\t"
                "stp q0, q0, [%[d]]\n\t"
                "stp q0, q0, [%[d], #32]\n\t"
                "stp q0, q0, [%[d], #64]\n\t"
                "stp q0, q0, [%[d], #96]\n\t"
                "add %[d], %[d], #128\n\t"
                "subs %[n], %[n], #1\n\t"
                "b.ne 1b"
                : [d] "+r"(dst), [n] "+r"(blocks)
                :
                : "v0", "cc", "memory"
            );
        }
        len &= 127u;
    }

    if (len > 0) {
        memset(dst, 0, len);
    }
}

#elif defined(__x86_64__) && defined(__AVX2__)

static void uma_copy_avx2_nontemporal(uint8_t *dst, const uint8_t *src, size_t len) {
    size_t align_head = (32u - ((uintptr_t)dst & 31u)) & 31u;
    if (align_head > len) {
        align_head = len;
    }
    if (align_head > 0) {
        memcpy(dst, src, align_head);
        dst += align_head;
        src += align_head;
        len -= align_head;
    }

    while (len >= 128u) {
        if (len >= 640u) {
            __builtin_prefetch(src + 512, 0, 0);
        }
        __m256i y0 = _mm256_loadu_si256((const __m256i *)(const void *)src);
        __m256i y1 = _mm256_loadu_si256((const __m256i *)(const void *)(src + 32));
        __m256i y2 = _mm256_loadu_si256((const __m256i *)(const void *)(src + 64));
        __m256i y3 = _mm256_loadu_si256((const __m256i *)(const void *)(src + 96));
        _mm256_stream_si256((__m256i *)(void *)dst, y0);
        _mm256_stream_si256((__m256i *)(void *)(dst + 32), y1);
        _mm256_stream_si256((__m256i *)(void *)(dst + 64), y2);
        _mm256_stream_si256((__m256i *)(void *)(dst + 96), y3);
        src += 128;
        dst += 128;
        len -= 128;
    }

    _mm_sfence();

    if (len > 0) {
        memcpy(dst, src, len);
    }
}

static void uma_zero_avx2_nontemporal(uint8_t *dst, size_t len) {
    size_t align_head = (32u - ((uintptr_t)dst & 31u)) & 31u;
    if (align_head > len) {
        align_head = len;
    }
    if (align_head > 0) {
        memset(dst, 0, align_head);
        dst += align_head;
        len -= align_head;
    }

    const __m256i z = _mm256_setzero_si256();
    while (len >= 128u) {
        _mm256_stream_si256((__m256i *)(void *)dst, z);
        _mm256_stream_si256((__m256i *)(void *)(dst + 32), z);
        _mm256_stream_si256((__m256i *)(void *)(dst + 64), z);
        _mm256_stream_si256((__m256i *)(void *)(dst + 96), z);
        dst += 128;
        len -= 128;
    }

    _mm_sfence();

    if (len > 0) {
        memset(dst, 0, len);
    }
}

#endif

/* Panama FFM Linker.Option.critical(false) non-temporal 128-byte stream copy (chunked <= 512 KiB by caller). */
void borealium_uma_stream_copy_nt128(void *dst, const void *src, size_t len) {
    if (len == 0 || dst == NULL || src == NULL || dst == src) {
        return;
    }
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    if (ranges_overlap(d, s, len)) {
        memmove(d, s, len);
        return;
    }
#if defined(__aarch64__)
    uma_copy_neon_nontemporal_128(d, s, len);
#elif defined(__x86_64__) && defined(__AVX2__)
    uma_copy_avx2_nontemporal(d, s, len);
#else
    memcpy(d, s, len);
#endif
}

void borealium_uma_stream_copy(void *dst, const void *src, size_t len) {
    if (len == 0 || dst == NULL || src == NULL || dst == src) {
        return;
    }

    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;

    if (ranges_overlap(d, s, len)) {
        memmove(d, s, len);
        return;
    }

    if (len < 256u) {
        memcpy(d, s, len);
        return;
    }

#if defined(__aarch64__)
    if (len >= BOREALIUM_UMA_NT_THRESHOLD) {
        uma_copy_neon_nontemporal_128(d, s, len);
    } else {
        uma_copy_neon_cached(d, s, len);
    }
#elif defined(__x86_64__) && defined(__AVX2__)
    if (len >= BOREALIUM_UMA_NT_THRESHOLD) {
        uma_copy_avx2_nontemporal(d, s, len);
    } else {
        memcpy(d, s, len);
    }
#else
    memcpy(d, s, len);
#endif
}

void borealium_uma_zero(void *dst, size_t len) {
    if (dst == NULL || len == 0) {
        return;
    }
    if (len < 256u) {
        memset(dst, 0, len);
        return;
    }
#if defined(__aarch64__)
    uma_zero_neon_128((uint8_t *)dst, len, len >= BOREALIUM_UMA_NT_THRESHOLD);
#elif defined(__x86_64__) && defined(__AVX2__)
    if (len >= BOREALIUM_UMA_NT_THRESHOLD) {
        uma_zero_avx2_nontemporal((uint8_t *)dst, len);
    } else {
        memset(dst, 0, len);
    }
#else
    memset(dst, 0, len);
#endif
}

static bool file_contains_ci(const char *path, const char *needle) {
    FILE *f = fopen(path, "rb");
    if (!f) {
        return false;
    }
    char buf[512];
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    if (n == 0) {
        return false;
    }
    buf[n] = '\0';
    size_t needle_len = strlen(needle);
    if (needle_len == 0 || n < needle_len) {
        return false;
    }
    for (size_t i = 0; i <= n - needle_len; ++i) {
        bool match = true;
        for (size_t j = 0; j < needle_len; ++j) {
            char a = buf[i + j];
            char b = needle[j];
            if (a >= 'A' && a <= 'Z') a = (char)(a - 'A' + 'a');
            if (b >= 'A' && b <= 'Z') b = (char)(b - 'A' + 'a');
            if (a != b) {
                match = false;
                break;
            }
        }
        if (match) {
            return true;
        }
    }
    return false;
}

uint32_t borealium_uma_detect_host(void) {
    uint32_t flags = 0u;
#if defined(__aarch64__)
    flags |= BOREALIUM_UMA_HOST_ARM64 | BOREALIUM_UMA_HOST_NEON;
    if (file_contains_ci("/proc/device-tree/compatible", "apple,") ||
        file_contains_ci("/sys/firmware/devicetree/base/compatible", "apple,") ||
        file_contains_ci("/proc/device-tree/model", "apple") ||
        file_contains_ci("/sys/firmware/devicetree/base/model", "apple") ||
        file_contains_ci("/proc/cpuinfo", "apple")) {
        flags |= BOREALIUM_UMA_HOST_APPLE_SILICON | BOREALIUM_UMA_HOST_UNIFIED_MEM;
    }
#endif
    return flags;
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_uma_UmaNative_nativeStreamCopy(
        JNIEnv *env, jclass cls, jlong srcAddr, jlong dstAddr, jlong bytes) {
    (void)env;
    (void)cls;
    if (srcAddr == 0 || dstAddr == 0 || bytes <= 0) {
        return;
    }
    borealium_uma_stream_copy((void *)(uintptr_t)dstAddr,
                              (const void *)(uintptr_t)srcAddr,
                              (size_t)bytes);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_uma_UmaNative_nativeDetectUmaHost(
        JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)borealium_uma_detect_host();
}
