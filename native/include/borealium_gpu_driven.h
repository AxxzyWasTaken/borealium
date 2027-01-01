#ifndef BOREALIUM_GPU_DRIVEN_H
#define BOREALIUM_GPU_DRIVEN_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define BOREALIUM_GD_MAX_SECTIONS      65536u
#define BOREALIUM_GD_MAX_REGION_SLOTS  1024u
#define BOREALIUM_GD_PASSES_PER_REGION 2u
#define BOREALIUM_GD_MAX_BUCKETS       (BOREALIUM_GD_MAX_REGION_SLOTS * BOREALIUM_GD_PASSES_PER_REGION)
#define BOREALIUM_GD_MAX_DRAWS_BUCKET  1024u
#define BOREALIUM_GD_MAX_TOTAL_DRAWS   262144u
#define BOREALIUM_GD_RING_SIZE         4u
#define BOREALIUM_GD_MAX_MIPS          16u
#define BOREALIUM_GD_MAX_HIZ_DIM       512u
#define BOREALIUM_GD_SECTION_META_BYTES 80u
#define BOREALIUM_GD_CAMERA_UBO_WORDS  80u
#define BOREALIUM_GD_CAMERA_UBO_BYTES  320u
#define BOREALIUM_GD_REGION_VIS_WORDS      (BOREALIUM_GD_MAX_REGION_SLOTS * 8u)
#define BOREALIUM_GD_FRAME_VIS_WORDS       (BOREALIUM_GD_REGION_VIS_WORDS + BOREALIUM_GD_MAX_BUCKETS * 2u)
#define BOREALIUM_GD_FRAME_VIS_BYTES       (BOREALIUM_GD_FRAME_VIS_WORDS * 4u)
#define BOREALIUM_GD_FRAME_VIS_TOTAL_BYTES (BOREALIUM_GD_FRAME_VIS_BYTES + BOREALIUM_GD_MAX_SECTIONS * 4u)
#define BOREALIUM_GD_PACKED_REGION_WORDS   12u
#define BOREALIUM_GD_INDIRECT_STRIDE       20u

/* Exact std140 mirror of CameraCullParams in native/shaders/gpu_driven_cull.comp (320 bytes). */
typedef struct BorealiumGpuDrivenCameraUbo {
    float    frustum_planes[6][4];   /* [0..23]  */
    float    prev_view_proj[16];     /* [24..39] */
    float    curr_view_proj[16];     /* [40..55] */
    int32_t  cam_block_int[4];       /* [56..59] xyz = camInt, w = useBlockFaceCulling */
    float    cam_block_frac[4];      /* [60..63] xyz = camFrac, w = frustumAabbMargin */
    int32_t  prev_cam_block_int[4];  /* [64..67] xyz = prevCamInt, w = hizValid */
    float    prev_cam_block_frac[4]; /* [68..71] xyz = prevCamFrac, w = hizExpandMargin */
    uint32_t hiz_params[4];          /* [72..75] width, height, mipCount, reverseZ */
    uint32_t cull_params[4];         /* [76..79] sectionHighWater, maxTotalDraws, depthBiasBits, nearPlaneBits */
} BorealiumGpuDrivenCameraUbo;

/* Exact std430 mirror of SectionMetadata in native/shaders/gpu_driven_cull.comp (80 bytes). */
typedef struct BorealiumGpuDrivenSectionMeta {
    int32_t  section_x;
    int32_t  section_y;
    int32_t  section_z;
    uint32_t meta_word;
    int32_t  base_vertex;
    uint32_t first_index;
    uint32_t facing_list_lo;
    uint32_t facing_list_hi;
    uint32_t q_min_xy;
    uint32_t q_min_z_max_x;
    uint32_t q_max_yz;
    uint32_t slice_verts[7];
    uint32_t pad0;
    uint32_t pad1;
} BorealiumGpuDrivenSectionMeta;

typedef struct BorealiumGpuDrivenContext BorealiumGpuDrivenContext;

BorealiumGpuDrivenContext *borealium_gpu_driven_create(
    uint64_t vk_instance_handle,
    uint64_t vk_physical_device_handle,
    uint64_t vk_device_handle,
    uint64_t pfn_get_instance_proc_addr,
    uint64_t pfn_get_device_proc_addr);

void borealium_gpu_driven_destroy(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_submit_semaphore,
    uint64_t last_submitted_index);

int32_t borealium_gpu_driven_acquire_slot(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_submit_semaphore,
    uint64_t fallback_completed_index);

void borealium_gpu_driven_touch_slot_submit_index(
    BorealiumGpuDrivenContext *ctx,
    int32_t slot,
    uint64_t current_submit_index);

void borealium_gpu_driven_on_ext_depth_closed(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_depth_image_handle,
    uint64_t texture_gen,
    uint64_t vk_submit_semaphore,
    bool destroying);

void borealium_gpu_driven_invalidate_ext_depth(
    BorealiumGpuDrivenContext *ctx);

uint64_t borealium_gpu_driven_get_phase1_indirect_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot);
uint64_t borealium_gpu_driven_get_phase1_count_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot);
uint64_t borealium_gpu_driven_get_phase2_indirect_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot);
uint64_t borealium_gpu_driven_get_phase2_count_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot);

uint32_t borealium_gpu_driven_get_hiz_width(const BorealiumGpuDrivenContext *ctx);
uint32_t borealium_gpu_driven_get_hiz_height(const BorealiumGpuDrivenContext *ctx);
uint32_t borealium_gpu_driven_get_hiz_mip_count(const BorealiumGpuDrivenContext *ctx);
bool borealium_gpu_driven_is_hiz_ready(const BorealiumGpuDrivenContext *ctx);

bool borealium_gpu_driven_record_phase1_cull(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_cmd_buf_handle,
    int32_t slot,
    uint64_t current_submit_index,
    const BorealiumGpuDrivenCameraUbo *camera_ubo,
    const int32_t *visible_region_slots,
    uint32_t visible_region_count,
    const uint32_t *packed_region_data,
    const uint32_t *active_slot_ids,
    uint32_t active_slot_count,
    uint32_t max_active_bucket_count,
    bool allow_mid_frame_hiz,
    const int32_t *patch_slot_ids,
    const uint32_t *patch_words_20,
    uint32_t patch_count,
    uint32_t section_high_water);

bool borealium_gpu_driven_record_mid_frame_hiz_and_phase2(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_cmd_buf_handle,
    int32_t slot,
    uint64_t current_submit_index,
    uint64_t vk_depth_image_handle,
    uint64_t depth_texture_gen,
    int32_t depth_vk_format,
    uint32_t width,
    uint32_t height,
    uint32_t reverse_z,
    bool run_phase2_cull,
    const BorealiumGpuDrivenCameraUbo *phase2_camera_ubo);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_GPU_DRIVEN_H */
