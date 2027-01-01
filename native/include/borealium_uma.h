#ifndef BOREALIUM_UMA_H
#define BOREALIUM_UMA_H

#include <stddef.h>
#include <stdint.h>
#include <stdbool.h>
#include "borealium_common.h"

#ifdef __cplusplus
extern "C" {
#endif

#define BOREALIUM_UMA_HOST_ARM64         (1u << 0)
#define BOREALIUM_UMA_HOST_APPLE_SILICON (1u << 1)
#define BOREALIUM_UMA_HOST_NEON          (1u << 2)
#define BOREALIUM_UMA_HOST_UNIFIED_MEM   (1u << 3)

/*
 * Fast UMA streaming memory copy optimized for Apple Silicon LPDDR5X (ARM64 NEON
 * 128-byte cache-line aligned loads/stores with streaming read prefetch and
 * non-temporal STNP stores on large uploads) and x86-64 AVX2 streaming fallback.
 * Safely handles arbitrary alignments and sizes, and falls back to memmove on overlap.
 */
__attribute__((visibility("default")))
void borealium_uma_stream_copy(void *dst, const void *src, size_t len);

/*
 * Non-temporal 128-byte cache-line streaming copy entry point for Panama FFM critical(false).
 */
__attribute__((visibility("default")))
void borealium_uma_stream_copy_nt128(void *dst, const void *src, size_t len);

/*
 * Fast 128-byte aligned NEON / AVX2 buffer zeroing for staging/arena padding.
 */
__attribute__((visibility("default")))
void borealium_uma_zero(void *dst, size_t len);

/*
 * Probes host CPU/DT/OS flags for ARM64 / Apple Silicon / NEON / UMA.
 * Returns a bitmask of BOREALIUM_UMA_HOST_* flags.
 */
__attribute__((visibility("default")))
uint32_t borealium_uma_detect_host(void);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_UMA_H */
