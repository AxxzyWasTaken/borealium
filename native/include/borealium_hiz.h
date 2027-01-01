#ifndef BOREALIUM_HIZ_H
#define BOREALIUM_HIZ_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

#define BOREALIUM_HIZ_MAX_SECTIONS 65536u
#define BOREALIUM_HIZ_RING_SIZE    3u
#define BOREALIUM_HIZ_MAX_MIPS     16u
#define BOREALIUM_HIZ_VIS_WORDS    (BOREALIUM_HIZ_MAX_SECTIONS / 32u)

/* Matches std430 SectionAABB in hiz_cull.comp (32 bytes). */
typedef struct {
    float min_x, min_y, min_z, pad0;
    float max_x, max_y, max_z, pad1;
} BorealiumHiZAABB;

typedef struct BorealiumHiZContext BorealiumHiZContext;

/*
 * Initializes the native Vulkan Hi-Z compute engine using dynamically loaded entrypoints
 * (no link-time -lvulkan dependency). Returns NULL if required capabilities are missing.
 */
BorealiumHiZContext *borealium_hiz_create(
    uint64_t vk_instance_handle,
    uint64_t vk_physical_device_handle,
    uint64_t vk_device_handle,
    uint64_t pfn_vk_get_instance_proc_addr,
    uint64_t pfn_vk_get_device_proc_addr);

/* Gracefully destroys all Vulkan objects owned by ctx (waits only on own ring fences at shutdown). */
void borealium_hiz_destroy(BorealiumHiZContext *ctx);

/*
 * Non-blocking poll of ring slots via vkGetFenceStatus (never stalls).
 * Sets *out_ready_slot to the newest completed slot index (0..RING_SIZE-1), or -1 if none newly ready.
 * Sets *out_section_count to the section count evaluated in that slot.
 */
void borealium_hiz_poll_ready(BorealiumHiZContext *ctx, int32_t *out_ready_slot, uint32_t *out_section_count);

/*
 * Acquires a non-in-flight ring slot index (0..RING_SIZE-1) without blocking,
 * or returns -1 if all ring slots are still executing on the GPU.
 */
int32_t borealium_hiz_acquire_write_slot(BorealiumHiZContext *ctx);

/* Returns persistently mapped UMA pointer for section AABB uploads in slot, or NULL. */
BorealiumHiZAABB *borealium_hiz_get_aabb_ptr(BorealiumHiZContext *ctx, int32_t slot);

/* Returns persistently mapped UMA pointer for 32-bit visibility bitset readback in slot, or NULL. */
const uint32_t *borealium_hiz_get_vis_ptr(const BorealiumHiZContext *ctx, int32_t slot);

/*
 * Records conservative Hi-Z downsample (mip 0..N-1) and Hi-Z AABB culling into vk_cmd_buf.
 * Returns true if recorded cleanly; false on invalid handles/parameters.
 */
bool borealium_hiz_record(
    BorealiumHiZContext *ctx,
    uint64_t vk_cmd_buf_handle,
    uint64_t vk_depth_image_handle,
    int32_t depth_vk_format,
    uint32_t width,
    uint32_t height,
    uint32_t reverse_z,
    int32_t slot,
    const float view_proj_16[16],
    float cam_x,
    float cam_y,
    float cam_z,
    float expand_margin,
    float depth_bias,
    uint32_t section_count);

/*
 * Submits a zero-command fence signal on vk_queue for the given slot right after
 * RenderPearl's queue submission. Marks the slot in-flight.
 */
bool borealium_hiz_signal_slot_fence(BorealiumHiZContext *ctx, uint64_t vk_queue_handle, int32_t slot);

/*
 * Deterministic CPU reference downsample matching hiz_downsample.comp bit-for-bit.
 */
void borealium_hiz_downsample_cpu(
    const float *src,
    uint32_t src_w,
    uint32_t src_h,
    float *dst,
    uint32_t dst_w,
    uint32_t dst_h,
    uint32_t reverse_z);

/*
 * Deterministic CPU reference evaluator matching hiz_cull.comp math bit-for-bit.
 * view_proj_16 is column-major (JOML / GLSL mat4 layout).
 */
void borealium_hiz_eval_cpu(
    const float *const *mips,
    const uint32_t *mip_w,
    const uint32_t *mip_h,
    uint32_t mip_count,
    const float view_proj_16[16],
    const float cam_pos_3[3],
    float expand_margin,
    float depth_bias,
    uint32_t reverse_z,
    const BorealiumHiZAABB *aabbs,
    uint32_t section_count,
    uint32_t *out_vis_bitset);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_HIZ_H */
