#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <dlfcn.h>

#include "borealium_gpu_driven.h"
#include "borealium_gpu_driven_spv.h"
#include "borealium_hiz_spv.h"

#define BOREALIUM_GD_INIT_RETIRED_CAP  128u
#define BOREALIUM_GD_INITIAL_PATCH_CAP 4096u
#define BOREALIUM_GD_MAX_COPY_REGIONS  4096u
#define BOREALIUM_GD_PHASE2_QUEUE_BYTES (16u + (BOREALIUM_GD_MAX_SECTIONS * 4u))

_Static_assert(sizeof(BorealiumGpuDrivenCameraUbo) == BOREALIUM_GD_CAMERA_UBO_BYTES,
               "CameraCullParams UBO must be exactly 320 bytes");
_Static_assert(sizeof(BorealiumGpuDrivenSectionMeta) == BOREALIUM_GD_SECTION_META_BYTES,
               "SectionMetadata SSBO struct must be exactly 80 bytes");

typedef struct {
    uint32_t src_width;
    uint32_t src_height;
    uint32_t dst_width;
    uint32_t dst_height;
    uint32_t reverse_z;
    uint32_t copy_only;
} GdHiZDownsamplePush;

typedef enum {
    GD_RETIRED_IMAGE = 1,
    GD_RETIRED_MEMORY = 2,
    GD_RETIRED_VIEW = 3,
    GD_RETIRED_BUFFER = 4
} GdRetiredKind;

typedef struct {
    GdRetiredKind kind;
    uint64_t handle;
    uint64_t owner_image;
    uint64_t retire_submit_index;
} GdRetiredObject;

typedef struct {
    /* Phase 1 compacted indirect commands + per-bucket draw counts (UMA-mapped when available) */
    VkBuffer phase1_indirect_buf;
    VkDeviceMemory phase1_indirect_mem;
    VkBuffer phase1_count_buf;
    VkDeviceMemory phase1_count_mem;
    void *phase1_count_mapped;

    /* Phase 2 compacted indirect commands + per-bucket draw counts (UMA-mapped when available) */
    VkBuffer phase2_indirect_buf;
    VkDeviceMemory phase2_indirect_mem;
    VkBuffer phase2_count_buf;
    VkDeviceMemory phase2_count_mem;
    void *phase2_count_mapped;

    /* Phase 1 -> Phase 2 GPU queue & indirect dispatch header (UMA-mapped when available) */
    VkBuffer phase2_queue_buf;
    VkDeviceMemory phase2_queue_mem;
    void *phase2_queue_mapped;

    /* Separate UMA UBOs for Phase 1 and Phase 2 (zero CPU/GPU race) */
    VkBuffer camera_ubo_buf_p1;
    VkDeviceMemory camera_ubo_mem_p1;
    void *camera_ubo_mapped_p1;

    VkBuffer camera_ubo_buf_p2;
    VkDeviceMemory camera_ubo_mem_p2;
    void *camera_ubo_mapped_p2;

    /* Per-frame UMA visibility bitmask + tight per-bucket layout + compact activeSlots[] */
    VkBuffer frame_vis_buf;
    VkDeviceMemory frame_vis_mem;
    void *frame_vis_mapped;

    /* Incremental dirty section metadata staging buffer */
    VkBuffer patch_staging_buf;
    VkDeviceMemory patch_staging_mem;
    void *patch_staging_mapped;
    uint32_t patch_staging_cap;

    /* Descriptor sets: separate P1 and P2 cull sets so mid-frame updates never alias P1 */
    VkDescriptorPool desc_pool;
    VkDescriptorSet cull_set_p1;
    VkDescriptorSet cull_set_p2;
    VkDescriptorSet ds_sets[BOREALIUM_GD_MAX_MIPS];

    uint32_t cull_p1_bound_hiz_gen;
    bool cull_p1_set_initialized;
    uint32_t cull_p2_bound_hiz_gen;
    bool cull_p2_set_initialized;

    uint32_t ds_bound_hiz_gen;
    uint64_t ds_bound_depth_view_gen;

    uint32_t active_bucket_bytes;
    bool phase2_counts_prezeroed;

    uint64_t recorded_submit_index;
    bool phase2_recorded;
    bool in_flight;
} GdRingSlot;

struct BorealiumGpuDrivenContext {
    VkInstance instance;
    VkPhysicalDevice physical_device;
    VkDevice device;
    void *vulkan_dl_handle;

    PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr vkGetDeviceProcAddr;

    /* Instance functions */
    PFN_vkGetPhysicalDeviceMemoryProperties vkGetPhysicalDeviceMemoryProperties;
    PFN_vkGetPhysicalDeviceProperties2 vkGetPhysicalDeviceProperties2;
    PFN_vkGetPhysicalDeviceFeatures2 vkGetPhysicalDeviceFeatures2;

    /* Device functions */
    PFN_vkCreateShaderModule vkCreateShaderModule;
    PFN_vkDestroyShaderModule vkDestroyShaderModule;
    PFN_vkCreateDescriptorSetLayout vkCreateDescriptorSetLayout;
    PFN_vkDestroyDescriptorSetLayout vkDestroyDescriptorSetLayout;
    PFN_vkCreatePipelineLayout vkCreatePipelineLayout;
    PFN_vkDestroyPipelineLayout vkDestroyPipelineLayout;
    PFN_vkCreateComputePipelines vkCreateComputePipelines;
    PFN_vkDestroyPipeline vkDestroyPipeline;
    PFN_vkCreateDescriptorPool vkCreateDescriptorPool;
    PFN_vkDestroyDescriptorPool vkDestroyDescriptorPool;
    PFN_vkAllocateDescriptorSets vkAllocateDescriptorSets;
    PFN_vkUpdateDescriptorSets vkUpdateDescriptorSets;
    PFN_vkCreateBuffer vkCreateBuffer;
    PFN_vkDestroyBuffer vkDestroyBuffer;
    PFN_vkGetBufferMemoryRequirements vkGetBufferMemoryRequirements;
    PFN_vkAllocateMemory vkAllocateMemory;
    PFN_vkFreeMemory vkFreeMemory;
    PFN_vkBindBufferMemory vkBindBufferMemory;
    PFN_vkMapMemory vkMapMemory;
    PFN_vkUnmapMemory vkUnmapMemory;
    PFN_vkCreateImage vkCreateImage;
    PFN_vkDestroyImage vkDestroyImage;
    PFN_vkGetImageMemoryRequirements vkGetImageMemoryRequirements;
    PFN_vkBindImageMemory vkBindImageMemory;
    PFN_vkCreateImageView vkCreateImageView;
    PFN_vkDestroyImageView vkDestroyImageView;
    PFN_vkCreateSampler vkCreateSampler;
    PFN_vkDestroySampler vkDestroySampler;
    PFN_vkCmdBindPipeline vkCmdBindPipeline;
    PFN_vkCmdBindDescriptorSets vkCmdBindDescriptorSets;
    PFN_vkCmdPushConstants vkCmdPushConstants;
    PFN_vkCmdPipelineBarrier vkCmdPipelineBarrier;
    PFN_vkCmdPipelineBarrier2 vkCmdPipelineBarrier2;
    PFN_vkCmdDispatch vkCmdDispatch;
    PFN_vkCmdDispatchIndirect vkCmdDispatchIndirect;
    PFN_vkCmdFillBuffer vkCmdFillBuffer;
    PFN_vkCmdUpdateBuffer vkCmdUpdateBuffer;
    PFN_vkCmdCopyBuffer vkCmdCopyBuffer;
    PFN_vkCmdClearColorImage vkCmdClearColorImage;
    PFN_vkGetSemaphoreCounterValue vkGetSemaphoreCounterValue;
    PFN_vkWaitSemaphores vkWaitSemaphores;
    PFN_vkDeviceWaitIdle vkDeviceWaitIdle;

    VkPhysicalDeviceMemoryProperties mem_props;

    /* Shaders, layouts, pipelines, sampler */
    VkShaderModule ds_shader;
    VkShaderModule cull_shader;
    VkDescriptorSetLayout ds_dsl;
    VkDescriptorSetLayout cull_dsl;
    VkPipelineLayout ds_pl;
    VkPipelineLayout cull_pl;
    VkPipeline ds_pipe;
    VkPipeline cull_pipe;
    VkSampler sampler;

    /* Persistent GPU-resident section metadata SSBO (updated incrementally only) */
    VkBuffer section_meta_buf;
    VkDeviceMemory section_meta_mem;
    bool section_meta_initialized;

    /* 1x1 dummy Hi-Z image bound when no Hi-Z exists yet */
    VkImage dummy_hiz_img;
    VkDeviceMemory dummy_hiz_mem;
    VkImageView dummy_hiz_view;
    bool dummy_hiz_initialized;

    /* Dynamic opaque-only Hi-Z pyramid (resized lazily on viewport change) */
    VkImage hiz_image;
    VkDeviceMemory hiz_mem;
    VkImageView hiz_full_view;
    VkImageView hiz_mip_views[BOREALIUM_GD_MAX_MIPS];
    uint32_t hiz_width;
    uint32_t hiz_height;
    uint32_t mip_count;
    uint32_t hiz_gen;
    bool hiz_layout_initialized;

    /* External depth image view cache keyed by (image, texture_gen, format, width, height) */
    uint64_t ext_depth_image;
    uint64_t ext_depth_gen;
    int32_t ext_depth_format;
    uint32_t ext_depth_width;
    uint32_t ext_depth_height;
    uint64_t ext_depth_last_used_submit;
    uint64_t next_ext_depth_view_gen;
    uint64_t ext_depth_view_gen;
    VkImageView ext_depth_view;

    /* Multi-frame ring slots */
    GdRingSlot ring[BOREALIUM_GD_RING_SIZE];
    uint32_t next_slot_hint;
    uint64_t max_recorded_submit_index;
    uint64_t last_completed_submit_index;

    /* Dynamically growing deferred destruction queue */
    GdRetiredObject *retired;
    uint32_t retired_count;
    uint32_t retired_cap;

    /* Protects ext_depth_*, hiz_*, last_completed_submit_index, and retired[] across
     * render-thread calls and off-thread VulkanGpuTexture.destroy() (e.g. BackgroundDestroyer). */
    pthread_mutex_t ext_depth_mutex;
    bool ext_depth_mutex_init;

    /* Reusable sparse JNI staging scratch (zero per-frame malloc/free) */
    int32_t  region_slot_scratch[BOREALIUM_GD_MAX_REGION_SLOTS];
    uint32_t region_data_scratch[BOREALIUM_GD_MAX_REGION_SLOTS * BOREALIUM_GD_PACKED_REGION_WORDS];
};

static uint32_t gd_mip_dim(uint32_t base, uint32_t mip) {
    uint32_t v = base >> mip;
    return v > 0u ? v : 1u;
}

static void gd_calc_hiz_dims(uint32_t src_w, uint32_t src_h, uint32_t *out_w, uint32_t *out_h) {
    uint32_t w = src_w;
    uint32_t h = src_h;
    while ((w > BOREALIUM_GD_MAX_HIZ_DIM || h > BOREALIUM_GD_MAX_HIZ_DIM) && (w > 1u || h > 1u)) {
        w = (w > 1u) ? (w >> 1u) : 1u;
        h = (h > 1u) ? (h >> 1u) : 1u;
    }
    *out_w = w;
    *out_h = h;
}

static uint32_t gd_calc_mip_count(uint32_t w, uint32_t h) {
    uint32_t m = w > h ? w : h;
    uint32_t count = 1u;
    while (m > 1u && count < BOREALIUM_GD_MAX_MIPS) {
        m >>= 1u;
        count++;
    }
    return count;
}

static bool gd_depth_format_has_stencil(int32_t vk_format) {
    return vk_format == VK_FORMAT_D16_UNORM_S8_UINT ||
           vk_format == VK_FORMAT_D24_UNORM_S8_UINT ||
           vk_format == VK_FORMAT_D32_SFLOAT_S8_UINT;
}

static int32_t gd_find_memory_type(const VkPhysicalDeviceMemoryProperties *props,
                                   uint32_t type_bits,
                                   VkMemoryPropertyFlags preferred,
                                   VkMemoryPropertyFlags required) {
    for (uint32_t i = 0; i < props->memoryTypeCount; ++i) {
        if ((type_bits & (1u << i)) != 0u) {
            VkMemoryPropertyFlags flags = props->memoryTypes[i].propertyFlags;
            if ((flags & preferred) == preferred) {
                return (int32_t)i;
            }
        }
    }
    for (uint32_t i = 0; i < props->memoryTypeCount; ++i) {
        if ((type_bits & (1u << i)) != 0u) {
            VkMemoryPropertyFlags flags = props->memoryTypes[i].propertyFlags;
            if ((flags & required) == required) {
                return (int32_t)i;
            }
        }
    }
    return -1;
}

static void gd_poll_completed_semaphore(BorealiumGpuDrivenContext *ctx,
                                        uint64_t vk_submit_semaphore,
                                        uint64_t fallback_completed_index) {
    uint64_t completed = fallback_completed_index;
    if (vk_submit_semaphore != 0ULL && ctx->vkGetSemaphoreCounterValue) {
        uint64_t sem_val = 0ULL;
        if (ctx->vkGetSemaphoreCounterValue(ctx->device,
                                            (VkSemaphore)(uintptr_t)vk_submit_semaphore,
                                            &sem_val) == VK_SUCCESS) {
            if (sem_val > completed) {
                completed = sem_val;
            }
        }
    }
    if (completed > ctx->last_completed_submit_index) {
        ctx->last_completed_submit_index = completed;
    }
}

static void gd_destroy_retired_object(BorealiumGpuDrivenContext *ctx, const GdRetiredObject *obj) {
    switch (obj->kind) {
        case GD_RETIRED_VIEW:
            if (ctx->vkDestroyImageView) {
                ctx->vkDestroyImageView(ctx->device, (VkImageView)(uintptr_t)obj->handle, NULL);
            }
            break;
        case GD_RETIRED_IMAGE:
            if (ctx->vkDestroyImage) {
                ctx->vkDestroyImage(ctx->device, (VkImage)(uintptr_t)obj->handle, NULL);
            }
            break;
        case GD_RETIRED_BUFFER:
            if (ctx->vkDestroyBuffer) {
                ctx->vkDestroyBuffer(ctx->device, (VkBuffer)(uintptr_t)obj->handle, NULL);
            }
            break;
        case GD_RETIRED_MEMORY:
            if (ctx->vkFreeMemory) {
                ctx->vkFreeMemory(ctx->device, (VkDeviceMemory)(uintptr_t)obj->handle, NULL);
            }
            break;
    }
}

static void gd_reap_retired(BorealiumGpuDrivenContext *ctx, bool force_all) {
    uint32_t write_idx = 0u;
    for (uint32_t i = 0u; i < ctx->retired_count; ++i) {
        if (force_all || ctx->last_completed_submit_index >= ctx->retired[i].retire_submit_index) {
            gd_destroy_retired_object(ctx, &ctx->retired[i]);
        } else {
            ctx->retired[write_idx++] = ctx->retired[i];
        }
    }
    ctx->retired_count = write_idx;
}

static void gd_reap_retired_for_image(BorealiumGpuDrivenContext *ctx, uint64_t owner_image) {
    if (owner_image == 0ULL) return;
    uint32_t write_idx = 0u;
    for (uint32_t i = 0u; i < ctx->retired_count; ++i) {
        if (ctx->retired[i].kind == GD_RETIRED_VIEW && ctx->retired[i].owner_image == owner_image) {
            gd_destroy_retired_object(ctx, &ctx->retired[i]);
        } else {
            ctx->retired[write_idx++] = ctx->retired[i];
        }
    }
    ctx->retired_count = write_idx;
}

static void gd_retire_object_owned(BorealiumGpuDrivenContext *ctx,
                                   GdRetiredKind kind,
                                   uint64_t handle,
                                   uint64_t owner_image,
                                   uint64_t retire_seq) {
    if (handle == 0ULL) return;
    if (ctx->last_completed_submit_index >= retire_seq) {
        GdRetiredObject obj;
        obj.kind = kind;
        obj.handle = handle;
        obj.owner_image = owner_image;
        obj.retire_submit_index = retire_seq;
        gd_destroy_retired_object(ctx, &obj);
        return;
    }
    if (ctx->retired_count >= ctx->retired_cap) {
        gd_reap_retired(ctx, false);
    }
    if (ctx->retired_count >= ctx->retired_cap) {
        uint32_t new_cap = ctx->retired_cap ? (ctx->retired_cap * 2u) : BOREALIUM_GD_INIT_RETIRED_CAP;
        GdRetiredObject *grown = (GdRetiredObject *)realloc(
            ctx->retired, (size_t)new_cap * sizeof(GdRetiredObject));
        if (!grown) {
            /* Last-resort safety: wait idle and destroy immediately rather than leaking. */
            if (ctx->vkDeviceWaitIdle) {
                ctx->vkDeviceWaitIdle(ctx->device);
            }
            gd_reap_retired(ctx, true);
            GdRetiredObject obj;
            obj.kind = kind;
            obj.handle = handle;
            obj.owner_image = owner_image;
            obj.retire_submit_index = retire_seq;
            gd_destroy_retired_object(ctx, &obj);
            return;
        }
        ctx->retired = grown;
        ctx->retired_cap = new_cap;
    }
    ctx->retired[ctx->retired_count].kind = kind;
    ctx->retired[ctx->retired_count].handle = handle;
    ctx->retired[ctx->retired_count].owner_image = owner_image;
    ctx->retired[ctx->retired_count].retire_submit_index = retire_seq;
    ctx->retired_count++;
}

static void gd_retire_object(BorealiumGpuDrivenContext *ctx,
                             GdRetiredKind kind,
                             uint64_t handle,
                             uint64_t retire_seq) {
    gd_retire_object_owned(ctx, kind, handle, 0ULL, retire_seq);
}

static bool gd_create_device_buffer(BorealiumGpuDrivenContext *ctx,
                                    VkDeviceSize size,
                                    VkBufferUsageFlags usage,
                                    VkBuffer *out_buf,
                                    VkDeviceMemory *out_mem) {
    VkBufferCreateInfo bci;
    memset(&bci, 0, sizeof(bci));
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = size;
    bci.usage = usage;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    if (ctx->vkCreateBuffer(ctx->device, &bci, NULL, out_buf) != VK_SUCCESS) {
        *out_buf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryRequirements req;
    ctx->vkGetBufferMemoryRequirements(ctx->device, *out_buf, &req);
    int32_t mem_idx = gd_find_memory_type(
        &ctx->mem_props,
        req.memoryTypeBits,
        VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
        VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mem_idx < 0) {
        mem_idx = gd_find_memory_type(&ctx->mem_props, req.memoryTypeBits, 0u, 0u);
    }
    if (mem_idx < 0) {
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = (uint32_t)mem_idx;

    if (ctx->vkAllocateMemory(ctx->device, &mai, NULL, out_mem) != VK_SUCCESS) {
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        return false;
    }
    if (ctx->vkBindBufferMemory(ctx->device, *out_buf, *out_mem, 0) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, *out_mem, NULL);
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        return false;
    }
    return true;
}

static bool gd_create_host_or_device_buffer(BorealiumGpuDrivenContext *ctx,
                                            VkDeviceSize size,
                                            VkBufferUsageFlags usage,
                                            VkBuffer *out_buf,
                                            VkDeviceMemory *out_mem,
                                            void **out_mapped) {
    *out_buf = VK_NULL_HANDLE;
    *out_mem = VK_NULL_HANDLE;
    *out_mapped = NULL;

    VkBufferCreateInfo bci;
    memset(&bci, 0, sizeof(bci));
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = size;
    bci.usage = usage;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    if (ctx->vkCreateBuffer(ctx->device, &bci, NULL, out_buf) != VK_SUCCESS) {
        *out_buf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryRequirements req;
    ctx->vkGetBufferMemoryRequirements(ctx->device, *out_buf, &req);

    /* Prefer DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT (Apple Silicon UMA / Honeykrisp)
     * so per-frame draw counters and Phase 2 queue headers clear on CPU with ZERO CDM kicks. */
    const VkMemoryPropertyFlags uma_flags =
        VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT |
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
        VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    int32_t mem_idx = -1;
    bool host_mapped = false;
    for (uint32_t i = 0; i < ctx->mem_props.memoryTypeCount; ++i) {
        if ((req.memoryTypeBits & (1u << i)) != 0u &&
            (ctx->mem_props.memoryTypes[i].propertyFlags & uma_flags) == uma_flags) {
            mem_idx = (int32_t)i;
            host_mapped = true;
            break;
        }
    }
    if (mem_idx < 0) {
        mem_idx = gd_find_memory_type(
            &ctx->mem_props,
            req.memoryTypeBits,
            VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    }
    if (mem_idx < 0) {
        mem_idx = gd_find_memory_type(&ctx->mem_props, req.memoryTypeBits, 0u, 0u);
    }
    if (mem_idx < 0) {
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = (uint32_t)mem_idx;

    if (ctx->vkAllocateMemory(ctx->device, &mai, NULL, out_mem) != VK_SUCCESS) {
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        return false;
    }
    if (ctx->vkBindBufferMemory(ctx->device, *out_buf, *out_mem, 0) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, *out_mem, NULL);
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        return false;
    }
    if (host_mapped) {
        if (ctx->vkMapMemory(ctx->device, *out_mem, 0, size, 0, out_mapped) == VK_SUCCESS && *out_mapped) {
            memset(*out_mapped, 0, (size_t)size);
        } else {
            *out_mapped = NULL;
        }
    }
    return true;
}

static bool gd_create_uma_buffer(BorealiumGpuDrivenContext *ctx,
                                 VkDeviceSize size,
                                 VkBufferUsageFlags usage,
                                 VkBuffer *out_buf,
                                 VkDeviceMemory *out_mem,
                                 void **out_mapped) {
    VkBufferCreateInfo bci;
    memset(&bci, 0, sizeof(bci));
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = size;
    bci.usage = usage;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    if (ctx->vkCreateBuffer(ctx->device, &bci, NULL, out_buf) != VK_SUCCESS) {
        *out_buf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryRequirements req;
    ctx->vkGetBufferMemoryRequirements(ctx->device, *out_buf, &req);
    int32_t mem_idx = gd_find_memory_type(
        &ctx->mem_props,
        req.memoryTypeBits,
        VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (mem_idx < 0) {
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = (uint32_t)mem_idx;

    if (ctx->vkAllocateMemory(ctx->device, &mai, NULL, out_mem) != VK_SUCCESS) {
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        return false;
    }
    if (ctx->vkBindBufferMemory(ctx->device, *out_buf, *out_mem, 0) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, *out_mem, NULL);
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        return false;
    }
    if (ctx->vkMapMemory(ctx->device, *out_mem, 0, size, 0, out_mapped) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, *out_mem, NULL);
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_buf = VK_NULL_HANDLE;
        *out_mem = VK_NULL_HANDLE;
        *out_mapped = NULL;
        return false;
    }
    memset(*out_mapped, 0, (size_t)size);
    return true;
}

static bool gd_ensure_patch_staging_capacity(BorealiumGpuDrivenContext *ctx,
                                             GdRingSlot *slot,
                                             uint32_t required_patches,
                                             uint64_t retire_seq) {
    if (required_patches <= slot->patch_staging_cap) {
        return true;
    }
    uint32_t new_cap = slot->patch_staging_cap ? slot->patch_staging_cap : BOREALIUM_GD_INITIAL_PATCH_CAP;
    while (new_cap < required_patches) {
        new_cap <<= 1u;
    }
    if (new_cap > BOREALIUM_GD_MAX_SECTIONS) {
        new_cap = BOREALIUM_GD_MAX_SECTIONS;
    }
    if (new_cap < required_patches) {
        return false;
    }

    VkBuffer new_buf = VK_NULL_HANDLE;
    VkDeviceMemory new_mem = VK_NULL_HANDLE;
    void *new_mapped = NULL;
    VkDeviceSize new_bytes = (VkDeviceSize)new_cap * (VkDeviceSize)BOREALIUM_GD_SECTION_META_BYTES;
    if (!gd_create_uma_buffer(ctx, new_bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                              &new_buf, &new_mem, &new_mapped)) {
        return false;
    }

    if (slot->patch_staging_mem != VK_NULL_HANDLE) {
        if (slot->patch_staging_mapped) {
            ctx->vkUnmapMemory(ctx->device, slot->patch_staging_mem);
            slot->patch_staging_mapped = NULL;
        }
        gd_retire_object(ctx, GD_RETIRED_BUFFER, (uint64_t)(uintptr_t)slot->patch_staging_buf, retire_seq);
        gd_retire_object(ctx, GD_RETIRED_MEMORY, (uint64_t)(uintptr_t)slot->patch_staging_mem, retire_seq);
    }

    slot->patch_staging_buf = new_buf;
    slot->patch_staging_mem = new_mem;
    slot->patch_staging_mapped = new_mapped;
    slot->patch_staging_cap = new_cap;
    return true;
}

static bool gd_create_dummy_hiz(BorealiumGpuDrivenContext *ctx) {
    VkImageCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = VK_FORMAT_R32_SFLOAT;
    ici.extent.width = 1u;
    ici.extent.height = 1u;
    ici.extent.depth = 1u;
    ici.mipLevels = 1u;
    ici.arrayLayers = 1u;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    if (ctx->vkCreateImage(ctx->device, &ici, NULL, &ctx->dummy_hiz_img) != VK_SUCCESS) {
        return false;
    }

    VkMemoryRequirements req;
    ctx->vkGetImageMemoryRequirements(ctx->device, ctx->dummy_hiz_img, &req);
    int32_t mem_idx = gd_find_memory_type(&ctx->mem_props, req.memoryTypeBits,
                                          VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                                          VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mem_idx < 0) {
        mem_idx = gd_find_memory_type(&ctx->mem_props, req.memoryTypeBits, 0u, 0u);
    }
    if (mem_idx < 0) {
        return false;
    }

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = (uint32_t)mem_idx;
    if (ctx->vkAllocateMemory(ctx->device, &mai, NULL, &ctx->dummy_hiz_mem) != VK_SUCCESS) {
        return false;
    }
    if (ctx->vkBindImageMemory(ctx->device, ctx->dummy_hiz_img, ctx->dummy_hiz_mem, 0) != VK_SUCCESS) {
        return false;
    }

    VkImageViewCreateInfo ivci;
    memset(&ivci, 0, sizeof(ivci));
    ivci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ivci.image = ctx->dummy_hiz_img;
    ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ivci.format = VK_FORMAT_R32_SFLOAT;
    ivci.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    ivci.subresourceRange.baseMipLevel = 0u;
    ivci.subresourceRange.levelCount = 1u;
    ivci.subresourceRange.baseArrayLayer = 0u;
    ivci.subresourceRange.layerCount = 1u;
    if (ctx->vkCreateImageView(ctx->device, &ivci, NULL, &ctx->dummy_hiz_view) != VK_SUCCESS) {
        return false;
    }

    ctx->dummy_hiz_initialized = false;
    return true;
}

static void gd_retire_hiz_pyramid(BorealiumGpuDrivenContext *ctx, uint64_t retire_seq) {
    for (uint32_t m = 0u; m < BOREALIUM_GD_MAX_MIPS; ++m) {
        if (ctx->hiz_mip_views[m] != VK_NULL_HANDLE) {
            gd_retire_object(ctx, GD_RETIRED_VIEW, (uint64_t)(uintptr_t)ctx->hiz_mip_views[m], retire_seq);
            ctx->hiz_mip_views[m] = VK_NULL_HANDLE;
        }
    }
    if (ctx->hiz_full_view != VK_NULL_HANDLE) {
        gd_retire_object(ctx, GD_RETIRED_VIEW, (uint64_t)(uintptr_t)ctx->hiz_full_view, retire_seq);
        ctx->hiz_full_view = VK_NULL_HANDLE;
    }
    if (ctx->hiz_image != VK_NULL_HANDLE) {
        gd_retire_object(ctx, GD_RETIRED_IMAGE, (uint64_t)(uintptr_t)ctx->hiz_image, retire_seq);
        ctx->hiz_image = VK_NULL_HANDLE;
    }
    if (ctx->hiz_mem != VK_NULL_HANDLE) {
        gd_retire_object(ctx, GD_RETIRED_MEMORY, (uint64_t)(uintptr_t)ctx->hiz_mem, retire_seq);
        ctx->hiz_mem = VK_NULL_HANDLE;
    }
    ctx->hiz_width = 0u;
    ctx->hiz_height = 0u;
    ctx->mip_count = 0u;
    ctx->hiz_layout_initialized = false;
}

static bool gd_ensure_hiz_pyramid(BorealiumGpuDrivenContext *ctx,
                                  uint32_t width,
                                  uint32_t height,
                                  uint64_t retire_seq) {
    if (width == 0u || height == 0u) return false;
    if (ctx->hiz_image != VK_NULL_HANDLE && ctx->hiz_width == width && ctx->hiz_height == height) {
        return true;
    }

    gd_retire_hiz_pyramid(ctx, retire_seq);

    uint32_t mips = gd_calc_mip_count(width, height);

    VkImageCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = VK_FORMAT_R32_SFLOAT;
    ici.extent.width = width;
    ici.extent.height = height;
    ici.extent.depth = 1u;
    ici.mipLevels = mips;
    ici.arrayLayers = 1u;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkImage img = VK_NULL_HANDLE;
    if (ctx->vkCreateImage(ctx->device, &ici, NULL, &img) != VK_SUCCESS) {
        return false;
    }

    VkMemoryRequirements req;
    ctx->vkGetImageMemoryRequirements(ctx->device, img, &req);
    int32_t mem_idx = gd_find_memory_type(&ctx->mem_props, req.memoryTypeBits,
                                          VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                                          VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mem_idx < 0) {
        ctx->vkDestroyImage(ctx->device, img, NULL);
        return false;
    }

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = (uint32_t)mem_idx;

    VkDeviceMemory mem = VK_NULL_HANDLE;
    if (ctx->vkAllocateMemory(ctx->device, &mai, NULL, &mem) != VK_SUCCESS) {
        ctx->vkDestroyImage(ctx->device, img, NULL);
        return false;
    }
    if (ctx->vkBindImageMemory(ctx->device, img, mem, 0) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, mem, NULL);
        ctx->vkDestroyImage(ctx->device, img, NULL);
        return false;
    }

    VkImageViewCreateInfo ivci;
    memset(&ivci, 0, sizeof(ivci));
    ivci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ivci.image = img;
    ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ivci.format = VK_FORMAT_R32_SFLOAT;
    ivci.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    ivci.subresourceRange.baseMipLevel = 0u;
    ivci.subresourceRange.levelCount = mips;
    ivci.subresourceRange.baseArrayLayer = 0u;
    ivci.subresourceRange.layerCount = 1u;

    VkImageView full_view = VK_NULL_HANDLE;
    if (ctx->vkCreateImageView(ctx->device, &ivci, NULL, &full_view) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, mem, NULL);
        ctx->vkDestroyImage(ctx->device, img, NULL);
        return false;
    }

    ctx->hiz_image = img;
    ctx->hiz_mem = mem;
    ctx->hiz_full_view = full_view;
    ctx->hiz_width = width;
    ctx->hiz_height = height;
    ctx->mip_count = mips;
    if (++ctx->hiz_gen == 0u) {
        ctx->hiz_gen = 1u;
    }
    ctx->hiz_layout_initialized = false;

    for (uint32_t m = 0u; m < mips; ++m) {
        ivci.subresourceRange.baseMipLevel = m;
        ivci.subresourceRange.levelCount = 1u;
        if (ctx->vkCreateImageView(ctx->device, &ivci, NULL, &ctx->hiz_mip_views[m]) != VK_SUCCESS) {
            gd_retire_hiz_pyramid(ctx, retire_seq);
            return false;
        }
    }
    return true;
}

static void gd_clear_ext_depth_cache(BorealiumGpuDrivenContext *ctx, uint64_t retire_seq) {
    if (ctx->ext_depth_view != VK_NULL_HANDLE) {
        gd_retire_object_owned(ctx, GD_RETIRED_VIEW,
                               (uint64_t)(uintptr_t)ctx->ext_depth_view,
                               ctx->ext_depth_image,
                               retire_seq);
        ctx->ext_depth_view = VK_NULL_HANDLE;
    }
    ctx->ext_depth_image = 0ULL;
    ctx->ext_depth_gen = 0ULL;
    ctx->ext_depth_format = 0;
    ctx->ext_depth_width = 0u;
    ctx->ext_depth_height = 0u;
    ctx->ext_depth_view_gen = 0ULL;
}

static bool gd_ensure_ext_depth_view(BorealiumGpuDrivenContext *ctx,
                                     uint64_t depth_image_handle,
                                     uint64_t depth_texture_gen,
                                     int32_t vk_format,
                                     uint32_t width,
                                     uint32_t height,
                                     uint64_t retire_seq) {
    if (depth_image_handle == 0ULL) return false;
    if (ctx->ext_depth_view != VK_NULL_HANDLE &&
        ctx->ext_depth_image == depth_image_handle &&
        ctx->ext_depth_gen == depth_texture_gen &&
        ctx->ext_depth_format == vk_format &&
        ctx->ext_depth_width == width &&
        ctx->ext_depth_height == height) {
        return true;
    }

    uint64_t view_retire = ctx->ext_depth_last_used_submit > retire_seq
                           ? ctx->ext_depth_last_used_submit
                           : retire_seq;
    gd_clear_ext_depth_cache(ctx, view_retire);

    VkImageViewCreateInfo ivci;
    memset(&ivci, 0, sizeof(ivci));
    ivci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ivci.image = (VkImage)(uintptr_t)depth_image_handle;
    ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ivci.format = (VkFormat)vk_format;
    ivci.subresourceRange.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
    ivci.subresourceRange.baseMipLevel = 0u;
    ivci.subresourceRange.levelCount = 1u;
    ivci.subresourceRange.baseArrayLayer = 0u;
    ivci.subresourceRange.layerCount = 1u;

    VkImageView view = VK_NULL_HANDLE;
    if (ctx->vkCreateImageView(ctx->device, &ivci, NULL, &view) != VK_SUCCESS) {
        return false;
    }
    ctx->ext_depth_image = depth_image_handle;
    ctx->ext_depth_gen = depth_texture_gen;
    ctx->ext_depth_format = vk_format;
    ctx->ext_depth_width = width;
    ctx->ext_depth_height = height;
    if (++ctx->next_ext_depth_view_gen == 0ULL) {
        ctx->next_ext_depth_view_gen = 1ULL;
    }
    ctx->ext_depth_view_gen = ctx->next_ext_depth_view_gen;
    ctx->ext_depth_view = view;
    return true;
}

static void gd_emit_memory_barrier(BorealiumGpuDrivenContext *ctx,
                                   VkCommandBuffer cmd,
                                   VkPipelineStageFlags2 src_stage2,
                                   VkAccessFlags2 src_access2,
                                   VkPipelineStageFlags2 dst_stage2,
                                   VkAccessFlags2 dst_access2,
                                   VkPipelineStageFlags src_stage1,
                                   VkAccessFlags src_access1,
                                   VkPipelineStageFlags dst_stage1,
                                   VkAccessFlags dst_access1) {
    if (ctx->vkCmdPipelineBarrier2) {
        VkMemoryBarrier2 mb2;
        memset(&mb2, 0, sizeof(mb2));
        mb2.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2;
        mb2.srcStageMask = src_stage2;
        mb2.srcAccessMask = src_access2;
        mb2.dstStageMask = dst_stage2;
        mb2.dstAccessMask = dst_access2;

        VkDependencyInfo dep;
        memset(&dep, 0, sizeof(dep));
        dep.sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO;
        dep.memoryBarrierCount = 1u;
        dep.pMemoryBarriers = &mb2;
        ctx->vkCmdPipelineBarrier2(cmd, &dep);
    } else {
        VkMemoryBarrier mb;
        memset(&mb, 0, sizeof(mb));
        mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        mb.srcAccessMask = src_access1;
        mb.dstAccessMask = dst_access1;
        ctx->vkCmdPipelineBarrier(cmd, src_stage1, dst_stage1, 0u, 1u, &mb, 0u, NULL, 0u, NULL);
    }
}

static void gd_emit_image_barrier(BorealiumGpuDrivenContext *ctx,
                                  VkCommandBuffer cmd,
                                  VkImage image,
                                  VkImageAspectFlags aspect,
                                  uint32_t base_mip,
                                  uint32_t mip_count,
                                  VkImageLayout old_layout,
                                  VkImageLayout new_layout,
                                  VkPipelineStageFlags2 src_stage2,
                                  VkAccessFlags2 src_access2,
                                  VkPipelineStageFlags2 dst_stage2,
                                  VkAccessFlags2 dst_access2,
                                  VkPipelineStageFlags src_stage1,
                                  VkAccessFlags src_access1,
                                  VkPipelineStageFlags dst_stage1,
                                  VkAccessFlags dst_access1) {
    if (ctx->vkCmdPipelineBarrier2) {
        VkImageMemoryBarrier2 ib2;
        memset(&ib2, 0, sizeof(ib2));
        ib2.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2;
        ib2.srcStageMask = src_stage2;
        ib2.srcAccessMask = src_access2;
        ib2.dstStageMask = dst_stage2;
        ib2.dstAccessMask = dst_access2;
        ib2.oldLayout = old_layout;
        ib2.newLayout = new_layout;
        ib2.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        ib2.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        ib2.image = image;
        ib2.subresourceRange.aspectMask = aspect;
        ib2.subresourceRange.baseMipLevel = base_mip;
        ib2.subresourceRange.levelCount = mip_count;
        ib2.subresourceRange.baseArrayLayer = 0u;
        ib2.subresourceRange.layerCount = 1u;

        VkDependencyInfo dep;
        memset(&dep, 0, sizeof(dep));
        dep.sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO;
        dep.imageMemoryBarrierCount = 1u;
        dep.pImageMemoryBarriers = &ib2;
        ctx->vkCmdPipelineBarrier2(cmd, &dep);
    } else {
        VkImageMemoryBarrier ib;
        memset(&ib, 0, sizeof(ib));
        ib.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        ib.srcAccessMask = src_access1;
        ib.dstAccessMask = dst_access1;
        ib.oldLayout = old_layout;
        ib.newLayout = new_layout;
        ib.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        ib.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        ib.image = image;
        ib.subresourceRange.aspectMask = aspect;
        ib.subresourceRange.baseMipLevel = base_mip;
        ib.subresourceRange.levelCount = mip_count;
        ib.subresourceRange.baseArrayLayer = 0u;
        ib.subresourceRange.layerCount = 1u;
        ctx->vkCmdPipelineBarrier(cmd, src_stage1, dst_stage1, 0u, 0u, NULL, 0u, NULL, 1u, &ib);
    }
}

static void gd_write_cull_descriptor_set(BorealiumGpuDrivenContext *ctx,
                                         VkDescriptorSet dst_set,
                                         VkBuffer ubo_buf,
                                         VkBuffer indirect_buf,
                                         VkBuffer count_buf,
                                         VkBuffer frame_vis_buf,
                                         VkBuffer phase2_queue_buf,
                                         uint32_t target_hiz_gen) {
    VkDescriptorBufferInfo buf_infos[6];
    VkDescriptorImageInfo img_info;
    VkWriteDescriptorSet writes[7];
    memset(writes, 0, sizeof(writes));

    /* Binding 0: CameraCullParams UBO */
    buf_infos[0].buffer = ubo_buf;
    buf_infos[0].offset = 0;
    buf_infos[0].range = BOREALIUM_GD_CAMERA_UBO_BYTES;
    writes[0].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[0].dstSet = dst_set;
    writes[0].dstBinding = 0u;
    writes[0].descriptorCount = 1u;
    writes[0].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    writes[0].pBufferInfo = &buf_infos[0];

    /* Binding 1: Persistent SectionMetaBuffer SSBO */
    buf_infos[1].buffer = ctx->section_meta_buf;
    buf_infos[1].offset = 0;
    buf_infos[1].range = VK_WHOLE_SIZE;
    writes[1].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[1].dstSet = dst_set;
    writes[1].dstBinding = 1u;
    writes[1].descriptorCount = 1u;
    writes[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[1].pBufferInfo = &buf_infos[1];

    /* Binding 2: Compacted IndirectOutBuffer SSBO */
    buf_infos[2].buffer = indirect_buf;
    buf_infos[2].offset = 0;
    buf_infos[2].range = VK_WHOLE_SIZE;
    writes[2].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[2].dstSet = dst_set;
    writes[2].dstBinding = 2u;
    writes[2].descriptorCount = 1u;
    writes[2].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[2].pBufferInfo = &buf_infos[2];

    /* Binding 3: Per-bucket DrawCountBuffer SSBO */
    buf_infos[3].buffer = count_buf;
    buf_infos[3].offset = 0;
    buf_infos[3].range = VK_WHOLE_SIZE;
    writes[3].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[3].dstSet = dst_set;
    writes[3].dstBinding = 3u;
    writes[3].descriptorCount = 1u;
    writes[3].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[3].pBufferInfo = &buf_infos[3];

    /* Binding 4: Hi-Z pyramid (or 1x1 dummy when Hi-Z not yet built) */
    img_info.sampler = ctx->sampler;
    img_info.imageView = (target_hiz_gen != 0u) ? ctx->hiz_full_view : ctx->dummy_hiz_view;
    img_info.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    writes[4].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[4].dstSet = dst_set;
    writes[4].dstBinding = 4u;
    writes[4].descriptorCount = 1u;
    writes[4].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    writes[4].pImageInfo = &img_info;

    /* Binding 5: Per-frame FrameVisibilityBuffer SSBO (visibility + bucket layout + activeSlots[]) */
    buf_infos[4].buffer = frame_vis_buf;
    buf_infos[4].offset = 0;
    buf_infos[4].range = BOREALIUM_GD_FRAME_VIS_TOTAL_BYTES;
    writes[5].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[5].dstSet = dst_set;
    writes[5].dstBinding = 5u;
    writes[5].descriptorCount = 1u;
    writes[5].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[5].pBufferInfo = &buf_infos[4];

    /* Binding 6: Per-slot Phase2QueueBuffer SSBO */
    buf_infos[5].buffer = phase2_queue_buf;
    buf_infos[5].offset = 0;
    buf_infos[5].range = BOREALIUM_GD_PHASE2_QUEUE_BYTES;
    writes[6].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[6].dstSet = dst_set;
    writes[6].dstBinding = 6u;
    writes[6].descriptorCount = 1u;
    writes[6].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[6].pBufferInfo = &buf_infos[5];

    ctx->vkUpdateDescriptorSets(ctx->device, 7u, writes, 0u, NULL);
}

static void gd_update_cull_descriptor_set_p1(BorealiumGpuDrivenContext *ctx, GdRingSlot *slot) {
    uint32_t target_hiz_gen = (ctx->hiz_full_view != VK_NULL_HANDLE && ctx->hiz_layout_initialized)
                              ? ctx->hiz_gen
                              : 0u;
    if (slot->cull_p1_set_initialized && slot->cull_p1_bound_hiz_gen == target_hiz_gen) {
        return;
    }
    gd_write_cull_descriptor_set(
        ctx,
        slot->cull_set_p1,
        slot->camera_ubo_buf_p1,
        slot->phase1_indirect_buf,
        slot->phase1_count_buf,
        slot->frame_vis_buf,
        slot->phase2_queue_buf,
        target_hiz_gen);
    slot->cull_p1_bound_hiz_gen = target_hiz_gen;
    slot->cull_p1_set_initialized = true;
}

static void gd_update_cull_descriptor_set_p2(BorealiumGpuDrivenContext *ctx, GdRingSlot *slot) {
    uint32_t target_hiz_gen = (ctx->hiz_full_view != VK_NULL_HANDLE && ctx->hiz_layout_initialized)
                              ? ctx->hiz_gen
                              : 0u;
    if (slot->cull_p2_set_initialized && slot->cull_p2_bound_hiz_gen == target_hiz_gen) {
        return;
    }
    gd_write_cull_descriptor_set(
        ctx,
        slot->cull_set_p2,
        slot->camera_ubo_buf_p2,
        slot->phase2_indirect_buf,
        slot->phase2_count_buf,
        slot->frame_vis_buf,
        slot->phase2_queue_buf,
        target_hiz_gen);
    slot->cull_p2_bound_hiz_gen = target_hiz_gen;
    slot->cull_p2_set_initialized = true;
}

static void gd_update_ds_descriptor_sets(BorealiumGpuDrivenContext *ctx, GdRingSlot *slot) {
    if (ctx->hiz_gen != 0u &&
        ctx->ext_depth_view_gen != 0ULL &&
        slot->ds_bound_hiz_gen == ctx->hiz_gen &&
        slot->ds_bound_depth_view_gen == ctx->ext_depth_view_gen) {
        return;
    }

    VkDescriptorImageInfo img_infos[BOREALIUM_GD_MAX_MIPS * 2u];
    VkWriteDescriptorSet writes[BOREALIUM_GD_MAX_MIPS * 2u];
    uint32_t w = 0u;
    uint32_t ii = 0u;

    for (uint32_t m = 0u; m < ctx->mip_count; ++m) {
        img_infos[ii].sampler = ctx->sampler;
        img_infos[ii].imageView = (m == 0u) ? ctx->ext_depth_view : ctx->hiz_mip_views[m - 1u];
        img_infos[ii].imageLayout = (m == 0u) ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

        memset(&writes[w], 0, sizeof(writes[w]));
        writes[w].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[w].dstSet = slot->ds_sets[m];
        writes[w].dstBinding = 0u;
        writes[w].descriptorCount = 1u;
        writes[w].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[w].pImageInfo = &img_infos[ii];
        w++;
        ii++;

        img_infos[ii].sampler = VK_NULL_HANDLE;
        img_infos[ii].imageView = ctx->hiz_mip_views[m];
        img_infos[ii].imageLayout = VK_IMAGE_LAYOUT_GENERAL;

        memset(&writes[w], 0, sizeof(writes[w]));
        writes[w].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[w].dstSet = slot->ds_sets[m];
        writes[w].dstBinding = 1u;
        writes[w].descriptorCount = 1u;
        writes[w].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        writes[w].pImageInfo = &img_infos[ii];
        w++;
        ii++;
    }

    ctx->vkUpdateDescriptorSets(ctx->device, w, writes, 0u, NULL);
    slot->ds_bound_hiz_gen = ctx->hiz_gen;
    slot->ds_bound_depth_view_gen = ctx->ext_depth_view_gen;
}

static bool gd_load_vk_functions(BorealiumGpuDrivenContext *ctx) {
#define LOAD_INST(fn) do { \
    ctx->fn = (PFN_##fn)ctx->vkGetInstanceProcAddr(ctx->instance, #fn); \
    if (!ctx->fn) return false; \
} while (0)

#define LOAD_DEV(fn) do { \
    ctx->fn = (PFN_##fn)ctx->vkGetDeviceProcAddr(ctx->device, #fn); \
    if (!ctx->fn) return false; \
} while (0)

    LOAD_INST(vkGetPhysicalDeviceMemoryProperties);
    ctx->vkGetPhysicalDeviceProperties2 =
        (PFN_vkGetPhysicalDeviceProperties2)ctx->vkGetInstanceProcAddr(ctx->instance, "vkGetPhysicalDeviceProperties2");
    ctx->vkGetPhysicalDeviceFeatures2 =
        (PFN_vkGetPhysicalDeviceFeatures2)ctx->vkGetInstanceProcAddr(ctx->instance, "vkGetPhysicalDeviceFeatures2");

    /* Verify drawIndirectCount entrypoint exists on device (core VK12 first, KHR fallback). */
    void *pfn_draw_indirect_count = (void *)ctx->vkGetDeviceProcAddr(ctx->device, "vkCmdDrawIndexedIndirectCount");
    if (!pfn_draw_indirect_count) {
        pfn_draw_indirect_count = (void *)ctx->vkGetDeviceProcAddr(ctx->device, "vkCmdDrawIndexedIndirectCountKHR");
    }
    if (!pfn_draw_indirect_count) {
        return false;
    }

    LOAD_DEV(vkCreateShaderModule);
    LOAD_DEV(vkDestroyShaderModule);
    LOAD_DEV(vkCreateDescriptorSetLayout);
    LOAD_DEV(vkDestroyDescriptorSetLayout);
    LOAD_DEV(vkCreatePipelineLayout);
    LOAD_DEV(vkDestroyPipelineLayout);
    LOAD_DEV(vkCreateComputePipelines);
    LOAD_DEV(vkDestroyPipeline);
    LOAD_DEV(vkCreateDescriptorPool);
    LOAD_DEV(vkDestroyDescriptorPool);
    LOAD_DEV(vkAllocateDescriptorSets);
    LOAD_DEV(vkUpdateDescriptorSets);
    LOAD_DEV(vkCreateBuffer);
    LOAD_DEV(vkDestroyBuffer);
    LOAD_DEV(vkGetBufferMemoryRequirements);
    LOAD_DEV(vkAllocateMemory);
    LOAD_DEV(vkFreeMemory);
    LOAD_DEV(vkBindBufferMemory);
    LOAD_DEV(vkMapMemory);
    LOAD_DEV(vkUnmapMemory);
    LOAD_DEV(vkCreateImage);
    LOAD_DEV(vkDestroyImage);
    LOAD_DEV(vkGetImageMemoryRequirements);
    LOAD_DEV(vkBindImageMemory);
    LOAD_DEV(vkCreateImageView);
    LOAD_DEV(vkDestroyImageView);
    LOAD_DEV(vkCreateSampler);
    LOAD_DEV(vkDestroySampler);
    LOAD_DEV(vkCmdBindPipeline);
    LOAD_DEV(vkCmdBindDescriptorSets);
    LOAD_DEV(vkCmdPushConstants);
    LOAD_DEV(vkCmdPipelineBarrier);
    LOAD_DEV(vkCmdDispatch);
    LOAD_DEV(vkCmdDispatchIndirect);
    LOAD_DEV(vkCmdFillBuffer);
    LOAD_DEV(vkCmdUpdateBuffer);
    LOAD_DEV(vkCmdCopyBuffer);
    LOAD_DEV(vkCmdClearColorImage);
    LOAD_DEV(vkDeviceWaitIdle);

    /* Core-first Sync2 + Timeline Semaphore loading */
    ctx->vkCmdPipelineBarrier2 =
        (PFN_vkCmdPipelineBarrier2)ctx->vkGetDeviceProcAddr(ctx->device, "vkCmdPipelineBarrier2");
    if (!ctx->vkCmdPipelineBarrier2) {
        ctx->vkCmdPipelineBarrier2 =
            (PFN_vkCmdPipelineBarrier2)ctx->vkGetDeviceProcAddr(ctx->device, "vkCmdPipelineBarrier2KHR");
    }

    ctx->vkGetSemaphoreCounterValue =
        (PFN_vkGetSemaphoreCounterValue)ctx->vkGetDeviceProcAddr(ctx->device, "vkGetSemaphoreCounterValue");
    if (!ctx->vkGetSemaphoreCounterValue) {
        ctx->vkGetSemaphoreCounterValue =
            (PFN_vkGetSemaphoreCounterValue)ctx->vkGetDeviceProcAddr(ctx->device, "vkGetSemaphoreCounterValueKHR");
    }

    ctx->vkWaitSemaphores =
        (PFN_vkWaitSemaphores)ctx->vkGetDeviceProcAddr(ctx->device, "vkWaitSemaphores");
    if (!ctx->vkWaitSemaphores) {
        ctx->vkWaitSemaphores =
            (PFN_vkWaitSemaphores)ctx->vkGetDeviceProcAddr(ctx->device, "vkWaitSemaphoresKHR");
    }

#undef LOAD_INST
#undef LOAD_DEV
    return true;
}

BorealiumGpuDrivenContext *borealium_gpu_driven_create(
    uint64_t vk_instance_handle,
    uint64_t vk_physical_device_handle,
    uint64_t vk_device_handle,
    uint64_t pfn_vk_get_instance_proc_addr,
    uint64_t pfn_vk_get_device_proc_addr)
{
    if (vk_instance_handle == 0ULL || vk_physical_device_handle == 0ULL || vk_device_handle == 0ULL) {
        return NULL;
    }

    BorealiumGpuDrivenContext *ctx = (BorealiumGpuDrivenContext *)calloc(1, sizeof(BorealiumGpuDrivenContext));
    if (!ctx) return NULL;
    if (pthread_mutex_init(&ctx->ext_depth_mutex, NULL) == 0) {
        ctx->ext_depth_mutex_init = true;
    }

    ctx->instance = (VkInstance)(uintptr_t)vk_instance_handle;
    ctx->physical_device = (VkPhysicalDevice)(uintptr_t)vk_physical_device_handle;
    ctx->device = (VkDevice)(uintptr_t)vk_device_handle;
    ctx->vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)(uintptr_t)pfn_vk_get_instance_proc_addr;
    ctx->vkGetDeviceProcAddr = (PFN_vkGetDeviceProcAddr)(uintptr_t)pfn_vk_get_device_proc_addr;

    if (!ctx->vkGetInstanceProcAddr) {
        ctx->vulkan_dl_handle = dlopen("libvulkan.so.1", RTLD_LAZY | RTLD_LOCAL);
        if (!ctx->vulkan_dl_handle) ctx->vulkan_dl_handle = dlopen("libvulkan.so", RTLD_LAZY | RTLD_LOCAL);
        if (ctx->vulkan_dl_handle) {
            ctx->vkGetInstanceProcAddr =
                (PFN_vkGetInstanceProcAddr)dlsym(ctx->vulkan_dl_handle, "vkGetInstanceProcAddr");
        }
    }
    if (!ctx->vkGetInstanceProcAddr) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }
    if (!ctx->vkGetDeviceProcAddr) {
        ctx->vkGetDeviceProcAddr =
            (PFN_vkGetDeviceProcAddr)ctx->vkGetInstanceProcAddr(ctx->instance, "vkGetDeviceProcAddr");
    }
    if (!ctx->vkGetDeviceProcAddr || !gd_load_vk_functions(ctx)) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* Check compute subgroup basic + ballot + arithmetic + vote support. */
    if (ctx->vkGetPhysicalDeviceProperties2) {
        VkPhysicalDeviceSubgroupProperties sg;
        memset(&sg, 0, sizeof(sg));
        sg.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES;

        VkPhysicalDeviceProperties2 p2;
        memset(&p2, 0, sizeof(p2));
        p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
        p2.pNext = &sg;
        ctx->vkGetPhysicalDeviceProperties2(ctx->physical_device, &p2);

        const VkSubgroupFeatureFlags req_ops =
            VK_SUBGROUP_FEATURE_BASIC_BIT |
            VK_SUBGROUP_FEATURE_BALLOT_BIT |
            VK_SUBGROUP_FEATURE_ARITHMETIC_BIT |
            VK_SUBGROUP_FEATURE_VOTE_BIT;
        if ((sg.supportedStages & VK_SHADER_STAGE_COMPUTE_BIT) == 0u ||
            (sg.supportedOperations & req_ops) != req_ops) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
    }

    /* Check physical device Vulkan 1.2 drawIndirectCount + multiDrawIndirect support. */
    if (ctx->vkGetPhysicalDeviceFeatures2) {
        VkPhysicalDeviceVulkan12Features f12;
        memset(&f12, 0, sizeof(f12));
        f12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;

        VkPhysicalDeviceFeatures2 f2;
        memset(&f2, 0, sizeof(f2));
        f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        f2.pNext = &f12;
        ctx->vkGetPhysicalDeviceFeatures2(ctx->physical_device, &f2);

        if (f12.drawIndirectCount != VK_TRUE || f2.features.multiDrawIndirect != VK_TRUE) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
    }

    ctx->vkGetPhysicalDeviceMemoryProperties(ctx->physical_device, &ctx->mem_props);

    /* Create shader modules from validated embedded SPIR-V. */
    VkShaderModuleCreateInfo smci;
    memset(&smci, 0, sizeof(smci));
    smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    smci.codeSize = sizeof(k_borealium_hiz_downsample_spv);
    smci.pCode = k_borealium_hiz_downsample_spv;
    if (ctx->vkCreateShaderModule(ctx->device, &smci, NULL, &ctx->ds_shader) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    smci.codeSize = sizeof(k_borealium_gpu_driven_cull_spv);
    smci.pCode = k_borealium_gpu_driven_cull_spv;
    if (ctx->vkCreateShaderModule(ctx->device, &smci, NULL, &ctx->cull_shader) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* Downsample DSL: binding 0 = combined image sampler, binding 1 = storage image. */
    VkDescriptorSetLayoutBinding ds_bindings[2];
    memset(ds_bindings, 0, sizeof(ds_bindings));
    ds_bindings[0].binding = 0u;
    ds_bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    ds_bindings[0].descriptorCount = 1u;
    ds_bindings[0].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    ds_bindings[1].binding = 1u;
    ds_bindings[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    ds_bindings[1].descriptorCount = 1u;
    ds_bindings[1].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    VkDescriptorSetLayoutCreateInfo dslci;
    memset(&dslci, 0, sizeof(dslci));
    dslci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    dslci.bindingCount = 2u;
    dslci.pBindings = ds_bindings;
    if (ctx->vkCreateDescriptorSetLayout(ctx->device, &dslci, NULL, &ctx->ds_dsl) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /*
     * Cull DSL:
     *   0 = CameraCullParams UBO
     *   1 = SectionMetaBuffer SSBO
     *   2 = IndirectOutBuffer SSBO
     *   3 = DrawCountBuffer SSBO
     *   4 = u_HiZ combined image sampler
     *   5 = FrameVisibilityBuffer SSBO
     *   6 = Phase2QueueBuffer SSBO
     */
    VkDescriptorSetLayoutBinding cull_bindings[7];
    memset(cull_bindings, 0, sizeof(cull_bindings));
    cull_bindings[0].binding = 0u;
    cull_bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    cull_bindings[0].descriptorCount = 1u;
    cull_bindings[0].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    cull_bindings[1].binding = 1u;
    cull_bindings[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    cull_bindings[1].descriptorCount = 1u;
    cull_bindings[1].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    cull_bindings[2].binding = 2u;
    cull_bindings[2].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    cull_bindings[2].descriptorCount = 1u;
    cull_bindings[2].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    cull_bindings[3].binding = 3u;
    cull_bindings[3].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    cull_bindings[3].descriptorCount = 1u;
    cull_bindings[3].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    cull_bindings[4].binding = 4u;
    cull_bindings[4].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    cull_bindings[4].descriptorCount = 1u;
    cull_bindings[4].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    cull_bindings[5].binding = 5u;
    cull_bindings[5].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    cull_bindings[5].descriptorCount = 1u;
    cull_bindings[5].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    cull_bindings[6].binding = 6u;
    cull_bindings[6].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    cull_bindings[6].descriptorCount = 1u;
    cull_bindings[6].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    dslci.bindingCount = 7u;
    dslci.pBindings = cull_bindings;
    if (ctx->vkCreateDescriptorSetLayout(ctx->device, &dslci, NULL, &ctx->cull_dsl) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* Pipeline layouts. */
    VkPushConstantRange ds_pcr;
    ds_pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    ds_pcr.offset = 0u;
    ds_pcr.size = (uint32_t)sizeof(GdHiZDownsamplePush);

    VkPipelineLayoutCreateInfo plci;
    memset(&plci, 0, sizeof(plci));
    plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plci.setLayoutCount = 1u;
    plci.pSetLayouts = &ctx->ds_dsl;
    plci.pushConstantRangeCount = 1u;
    plci.pPushConstantRanges = &ds_pcr;
    if (ctx->vkCreatePipelineLayout(ctx->device, &plci, NULL, &ctx->ds_pl) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    VkPushConstantRange cull_pcr;
    cull_pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    cull_pcr.offset = 0u;
    cull_pcr.size = (uint32_t)sizeof(uint32_t);

    plci.pSetLayouts = &ctx->cull_dsl;
    plci.pushConstantRangeCount = 1u;
    plci.pPushConstantRanges = &cull_pcr;
    if (ctx->vkCreatePipelineLayout(ctx->device, &plci, NULL, &ctx->cull_pl) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* Compute pipelines. */
    VkComputePipelineCreateInfo cpci[2];
    memset(cpci, 0, sizeof(cpci));
    cpci[0].sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
    cpci[0].stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    cpci[0].stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    cpci[0].stage.module = ctx->ds_shader;
    cpci[0].stage.pName = "main";
    cpci[0].layout = ctx->ds_pl;

    cpci[1].sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
    cpci[1].stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    cpci[1].stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    cpci[1].stage.module = ctx->cull_shader;
    cpci[1].stage.pName = "main";
    cpci[1].layout = ctx->cull_pl;

    VkPipeline pipes[2] = { VK_NULL_HANDLE, VK_NULL_HANDLE };
    if (ctx->vkCreateComputePipelines(ctx->device, VK_NULL_HANDLE, 2u, cpci, NULL, pipes) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }
    ctx->ds_pipe = pipes[0];
    ctx->cull_pipe = pipes[1];

    /* Nearest clamp-to-edge sampler for Hi-Z pyramid. */
    VkSamplerCreateInfo sci;
    memset(&sci, 0, sizeof(sci));
    sci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
    sci.magFilter = VK_FILTER_NEAREST;
    sci.minFilter = VK_FILTER_NEAREST;
    sci.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    sci.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sci.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sci.minLod = 0.0f;
    sci.maxLod = 32.0f;
    if (ctx->vkCreateSampler(ctx->device, &sci, NULL, &ctx->sampler) != VK_SUCCESS) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* Persistent GPU-resident section metadata SSBO (5.0 MiB). */
    const VkDeviceSize meta_bytes =
        (VkDeviceSize)BOREALIUM_GD_MAX_SECTIONS * (VkDeviceSize)BOREALIUM_GD_SECTION_META_BYTES;
    if (!gd_create_device_buffer(ctx, meta_bytes,
                                 VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                                 &ctx->section_meta_buf, &ctx->section_meta_mem)) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* 1x1 dummy Hi-Z texture for frame-0 binding validity. */
    if (!gd_create_dummy_hiz(ctx)) {
        borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
        return NULL;
    }

    /* Allocate multi-frame ring slots (compact prefix-summed indirect buffers: 5 MiB/phase). */
    const VkDeviceSize indirect_bytes =
        (VkDeviceSize)BOREALIUM_GD_MAX_TOTAL_DRAWS * (VkDeviceSize)BOREALIUM_GD_INDIRECT_STRIDE;
    const VkDeviceSize count_bytes =
        (VkDeviceSize)BOREALIUM_GD_MAX_BUCKETS * sizeof(uint32_t);
    const VkDeviceSize init_staging_bytes =
        (VkDeviceSize)BOREALIUM_GD_INITIAL_PATCH_CAP * (VkDeviceSize)BOREALIUM_GD_SECTION_META_BYTES;

    for (uint32_t i = 0u; i < BOREALIUM_GD_RING_SIZE; ++i) {
        GdRingSlot *s = &ctx->ring[i];
        if (!gd_create_device_buffer(ctx, indirect_bytes,
                                     VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
                                     &s->phase1_indirect_buf, &s->phase1_indirect_mem)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_host_or_device_buffer(ctx, count_bytes,
                                             VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                                             VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT |
                                             VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                                             &s->phase1_count_buf, &s->phase1_count_mem, &s->phase1_count_mapped)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_device_buffer(ctx, indirect_bytes,
                                     VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
                                     &s->phase2_indirect_buf, &s->phase2_indirect_mem)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_host_or_device_buffer(ctx, count_bytes,
                                             VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                                             VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT |
                                             VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                                             &s->phase2_count_buf, &s->phase2_count_mem, &s->phase2_count_mapped)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_host_or_device_buffer(ctx, BOREALIUM_GD_PHASE2_QUEUE_BYTES,
                                             VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                                             VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT |
                                             VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                                             &s->phase2_queue_buf, &s->phase2_queue_mem, &s->phase2_queue_mapped)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_uma_buffer(ctx, BOREALIUM_GD_CAMERA_UBO_BYTES,
                                  VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                                  &s->camera_ubo_buf_p1, &s->camera_ubo_mem_p1, &s->camera_ubo_mapped_p1)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_uma_buffer(ctx, BOREALIUM_GD_CAMERA_UBO_BYTES,
                                  VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                                  &s->camera_ubo_buf_p2, &s->camera_ubo_mem_p2, &s->camera_ubo_mapped_p2)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_uma_buffer(ctx, BOREALIUM_GD_FRAME_VIS_TOTAL_BYTES,
                                  VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                                  &s->frame_vis_buf, &s->frame_vis_mem, &s->frame_vis_mapped)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        if (!gd_create_uma_buffer(ctx, init_staging_bytes,
                                  VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                                  &s->patch_staging_buf, &s->patch_staging_mem, &s->patch_staging_mapped)) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        s->patch_staging_cap = BOREALIUM_GD_INITIAL_PATCH_CAP;

        VkDescriptorPoolSize pool_sizes[4];
        pool_sizes[0].type = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        pool_sizes[0].descriptorCount = 2u;
        pool_sizes[1].type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        pool_sizes[1].descriptorCount = 10u;
        pool_sizes[2].type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        pool_sizes[2].descriptorCount = BOREALIUM_GD_MAX_MIPS + 2u;
        pool_sizes[3].type = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        pool_sizes[3].descriptorCount = BOREALIUM_GD_MAX_MIPS;

        VkDescriptorPoolCreateInfo dpci;
        memset(&dpci, 0, sizeof(dpci));
        dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        dpci.maxSets = BOREALIUM_GD_MAX_MIPS + 2u;
        dpci.poolSizeCount = 4u;
        dpci.pPoolSizes = pool_sizes;
        if (ctx->vkCreateDescriptorPool(ctx->device, &dpci, NULL, &s->desc_pool) != VK_SUCCESS) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }

        VkDescriptorSetLayout layouts[BOREALIUM_GD_MAX_MIPS + 2u];
        layouts[0] = ctx->cull_dsl;
        layouts[1] = ctx->cull_dsl;
        for (uint32_t m = 0u; m < BOREALIUM_GD_MAX_MIPS; ++m) {
            layouts[2u + m] = ctx->ds_dsl;
        }

        VkDescriptorSet sets[BOREALIUM_GD_MAX_MIPS + 2u];
        VkDescriptorSetAllocateInfo dsai;
        memset(&dsai, 0, sizeof(dsai));
        dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsai.descriptorPool = s->desc_pool;
        dsai.descriptorSetCount = BOREALIUM_GD_MAX_MIPS + 2u;
        dsai.pSetLayouts = layouts;
        if (ctx->vkAllocateDescriptorSets(ctx->device, &dsai, sets) != VK_SUCCESS) {
            borealium_gpu_driven_destroy(ctx, 0ULL, 0ULL);
            return NULL;
        }
        s->cull_set_p1 = sets[0];
        s->cull_set_p2 = sets[1];
        for (uint32_t m = 0u; m < BOREALIUM_GD_MAX_MIPS; ++m) {
            s->ds_sets[m] = sets[2u + m];
        }
    }

    return ctx;
}

static void gd_destroy_slot_buffer(BorealiumGpuDrivenContext *ctx,
                                   VkBuffer buf,
                                   VkDeviceMemory mem,
                                   void *mapped) {
    if (mapped && mem != VK_NULL_HANDLE && ctx->vkUnmapMemory) {
        ctx->vkUnmapMemory(ctx->device, mem);
    }
    if (buf != VK_NULL_HANDLE && ctx->vkDestroyBuffer) {
        ctx->vkDestroyBuffer(ctx->device, buf, NULL);
    }
    if (mem != VK_NULL_HANDLE && ctx->vkFreeMemory) {
        ctx->vkFreeMemory(ctx->device, mem, NULL);
    }
}

void borealium_gpu_driven_destroy(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_submit_semaphore,
    uint64_t last_submitted_index)
{
    if (!ctx) return;

    if (ctx->device != VK_NULL_HANDLE) {
        uint64_t wait_target = ctx->max_recorded_submit_index;
        if (last_submitted_index < wait_target) {
            wait_target = last_submitted_index;
        }
        bool synced = (wait_target == 0ULL);
        if (!synced && vk_submit_semaphore != 0ULL && ctx->vkWaitSemaphores) {
            VkSemaphore sem = (VkSemaphore)(uintptr_t)vk_submit_semaphore;
            VkSemaphoreWaitInfo wi;
            memset(&wi, 0, sizeof(wi));
            wi.sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO;
            wi.semaphoreCount = 1u;
            wi.pSemaphores = &sem;
            wi.pValues = &wait_target;
            if (ctx->vkWaitSemaphores(ctx->device, &wi, 2000000000ULL) == VK_SUCCESS) {
                synced = true;
            }
        }
        if (!synced && ctx->vkDeviceWaitIdle) {
            ctx->vkDeviceWaitIdle(ctx->device);
        }

        if (ctx->ext_depth_mutex_init) pthread_mutex_lock(&ctx->ext_depth_mutex);
        gd_retire_hiz_pyramid(ctx, 0ULL);
        gd_clear_ext_depth_cache(ctx, 0ULL);
        gd_reap_retired(ctx, true);
        if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);

        for (uint32_t i = 0u; i < BOREALIUM_GD_RING_SIZE; ++i) {
            GdRingSlot *s = &ctx->ring[i];
            if (s->desc_pool != VK_NULL_HANDLE && ctx->vkDestroyDescriptorPool) {
                ctx->vkDestroyDescriptorPool(ctx->device, s->desc_pool, NULL);
            }
            gd_destroy_slot_buffer(ctx, s->patch_staging_buf, s->patch_staging_mem, s->patch_staging_mapped);
            gd_destroy_slot_buffer(ctx, s->frame_vis_buf, s->frame_vis_mem, s->frame_vis_mapped);
            gd_destroy_slot_buffer(ctx, s->camera_ubo_buf_p2, s->camera_ubo_mem_p2, s->camera_ubo_mapped_p2);
            gd_destroy_slot_buffer(ctx, s->camera_ubo_buf_p1, s->camera_ubo_mem_p1, s->camera_ubo_mapped_p1);
            gd_destroy_slot_buffer(ctx, s->phase2_queue_buf, s->phase2_queue_mem, s->phase2_queue_mapped);
            gd_destroy_slot_buffer(ctx, s->phase2_count_buf, s->phase2_count_mem, s->phase2_count_mapped);
            gd_destroy_slot_buffer(ctx, s->phase2_indirect_buf, s->phase2_indirect_mem, NULL);
            gd_destroy_slot_buffer(ctx, s->phase1_count_buf, s->phase1_count_mem, s->phase1_count_mapped);
            gd_destroy_slot_buffer(ctx, s->phase1_indirect_buf, s->phase1_indirect_mem, NULL);
        }

        if (ctx->dummy_hiz_view != VK_NULL_HANDLE && ctx->vkDestroyImageView) {
            ctx->vkDestroyImageView(ctx->device, ctx->dummy_hiz_view, NULL);
        }
        if (ctx->dummy_hiz_img != VK_NULL_HANDLE && ctx->vkDestroyImage) {
            ctx->vkDestroyImage(ctx->device, ctx->dummy_hiz_img, NULL);
        }
        if (ctx->dummy_hiz_mem != VK_NULL_HANDLE && ctx->vkFreeMemory) {
            ctx->vkFreeMemory(ctx->device, ctx->dummy_hiz_mem, NULL);
        }
        gd_destroy_slot_buffer(ctx, ctx->section_meta_buf, ctx->section_meta_mem, NULL);

        if (ctx->sampler != VK_NULL_HANDLE && ctx->vkDestroySampler) {
            ctx->vkDestroySampler(ctx->device, ctx->sampler, NULL);
        }
        if (ctx->ds_pipe != VK_NULL_HANDLE && ctx->vkDestroyPipeline) {
            ctx->vkDestroyPipeline(ctx->device, ctx->ds_pipe, NULL);
        }
        if (ctx->cull_pipe != VK_NULL_HANDLE && ctx->vkDestroyPipeline) {
            ctx->vkDestroyPipeline(ctx->device, ctx->cull_pipe, NULL);
        }
        if (ctx->ds_pl != VK_NULL_HANDLE && ctx->vkDestroyPipelineLayout) {
            ctx->vkDestroyPipelineLayout(ctx->device, ctx->ds_pl, NULL);
        }
        if (ctx->cull_pl != VK_NULL_HANDLE && ctx->vkDestroyPipelineLayout) {
            ctx->vkDestroyPipelineLayout(ctx->device, ctx->cull_pl, NULL);
        }
        if (ctx->ds_dsl != VK_NULL_HANDLE && ctx->vkDestroyDescriptorSetLayout) {
            ctx->vkDestroyDescriptorSetLayout(ctx->device, ctx->ds_dsl, NULL);
        }
        if (ctx->cull_dsl != VK_NULL_HANDLE && ctx->vkDestroyDescriptorSetLayout) {
            ctx->vkDestroyDescriptorSetLayout(ctx->device, ctx->cull_dsl, NULL);
        }
        if (ctx->ds_shader != VK_NULL_HANDLE && ctx->vkDestroyShaderModule) {
            ctx->vkDestroyShaderModule(ctx->device, ctx->ds_shader, NULL);
        }
        if (ctx->cull_shader != VK_NULL_HANDLE && ctx->vkDestroyShaderModule) {
            ctx->vkDestroyShaderModule(ctx->device, ctx->cull_shader, NULL);
        }
    }

    free(ctx->retired);
    if (ctx->ext_depth_mutex_init) {
        pthread_mutex_destroy(&ctx->ext_depth_mutex);
        ctx->ext_depth_mutex_init = false;
    }
    if (ctx->vulkan_dl_handle) {
        dlclose(ctx->vulkan_dl_handle);
    }
    free(ctx);
}

int32_t borealium_gpu_driven_acquire_slot(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_submit_semaphore,
    uint64_t fallback_completed_index)
{
    if (!ctx) return -1;

    if (ctx->ext_depth_mutex_init) pthread_mutex_lock(&ctx->ext_depth_mutex);
    gd_poll_completed_semaphore(ctx, vk_submit_semaphore, fallback_completed_index);

    for (uint32_t i = 0u; i < BOREALIUM_GD_RING_SIZE; ++i) {
        GdRingSlot *s = &ctx->ring[i];
        if (s->in_flight && ctx->last_completed_submit_index >= s->recorded_submit_index) {
            s->in_flight = false;
            s->phase2_recorded = false;
        }
    }
    gd_reap_retired(ctx, false);
    if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);

    for (uint32_t off = 0u; off < BOREALIUM_GD_RING_SIZE; ++off) {
        uint32_t idx = (ctx->next_slot_hint + off) % BOREALIUM_GD_RING_SIZE;
        if (!ctx->ring[idx].in_flight) {
            ctx->next_slot_hint = (idx + 1u) % BOREALIUM_GD_RING_SIZE;
            return (int32_t)idx;
        }
    }
    return -1;
}

void borealium_gpu_driven_touch_slot_submit_index(
    BorealiumGpuDrivenContext *ctx,
    int32_t slot,
    uint64_t current_submit_index)
{
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return;
    GdRingSlot *s = &ctx->ring[slot];
    if (current_submit_index > s->recorded_submit_index) {
        s->recorded_submit_index = current_submit_index;
    }
    if (current_submit_index > ctx->max_recorded_submit_index) {
        ctx->max_recorded_submit_index = current_submit_index;
    }
}

void borealium_gpu_driven_on_ext_depth_closed(
    BorealiumGpuDrivenContext *ctx,
    uint64_t vk_depth_image_handle,
    uint64_t texture_gen,
    uint64_t vk_submit_semaphore,
    bool destroying)
{
    if (!ctx || vk_depth_image_handle == 0ULL) return;
    if (ctx->ext_depth_mutex_init) pthread_mutex_lock(&ctx->ext_depth_mutex);
    gd_poll_completed_semaphore(ctx, vk_submit_semaphore, ctx->last_completed_submit_index);
    if (ctx->ext_depth_view != VK_NULL_HANDLE &&
        (ctx->ext_depth_image == vk_depth_image_handle ||
         (texture_gen != 0ULL && ctx->ext_depth_gen == texture_gen))) {
        gd_clear_ext_depth_cache(ctx, ctx->ext_depth_last_used_submit);
    }
    gd_reap_retired(ctx, false);
    if (destroying) {
        /* VulkanGpuTexture.destroy() only executes once the GPU has finished with vkImage,
         * immediately before vmaDestroyImage; ensure no retired VkImageView still references it. */
        gd_reap_retired_for_image(ctx, vk_depth_image_handle);
    }
    if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);
}

void borealium_gpu_driven_invalidate_ext_depth(BorealiumGpuDrivenContext *ctx) {
    if (!ctx) return;
    if (ctx->ext_depth_mutex_init) pthread_mutex_lock(&ctx->ext_depth_mutex);
    gd_clear_ext_depth_cache(ctx, ctx->ext_depth_last_used_submit);
    if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);
}

uint64_t borealium_gpu_driven_get_phase1_indirect_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot) {
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return 0ULL;
    return (uint64_t)(uintptr_t)ctx->ring[slot].phase1_indirect_buf;
}

uint64_t borealium_gpu_driven_get_phase1_count_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot) {
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return 0ULL;
    return (uint64_t)(uintptr_t)ctx->ring[slot].phase1_count_buf;
}

uint64_t borealium_gpu_driven_get_phase2_indirect_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot) {
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return 0ULL;
    return (uint64_t)(uintptr_t)ctx->ring[slot].phase2_indirect_buf;
}

uint64_t borealium_gpu_driven_get_phase2_count_buffer(const BorealiumGpuDrivenContext *ctx, int32_t slot) {
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return 0ULL;
    return (uint64_t)(uintptr_t)ctx->ring[slot].phase2_count_buf;
}

uint32_t borealium_gpu_driven_get_hiz_width(const BorealiumGpuDrivenContext *ctx) {
    return ctx ? ctx->hiz_width : 0u;
}

uint32_t borealium_gpu_driven_get_hiz_height(const BorealiumGpuDrivenContext *ctx) {
    return ctx ? ctx->hiz_height : 0u;
}

uint32_t borealium_gpu_driven_get_hiz_mip_count(const BorealiumGpuDrivenContext *ctx) {
    return ctx ? ctx->mip_count : 0u;
}

bool borealium_gpu_driven_is_hiz_ready(const BorealiumGpuDrivenContext *ctx) {
    return ctx && ctx->hiz_full_view != VK_NULL_HANDLE && ctx->hiz_layout_initialized;
}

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
    uint32_t section_high_water)
{
    if (!ctx || vk_cmd_buf_handle == 0ULL || !camera_ubo) return false;
    if (slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return false;
    if (visible_region_count > BOREALIUM_GD_MAX_REGION_SLOTS) return false;
    if (visible_region_count > 0u && (!visible_region_slots || !packed_region_data)) return false;
    if (active_slot_count > BOREALIUM_GD_MAX_SECTIONS) return false;
    if (active_slot_count > 0u && !active_slot_ids) return false;
    if (patch_count > BOREALIUM_GD_MAX_SECTIONS) return false;
    if (patch_count > 0u && (!patch_slot_ids || !patch_words_20)) return false;

    GdRingSlot *s = &ctx->ring[slot];
    if (s->in_flight) return false;

    (void)section_high_water;
    if (max_active_bucket_count > BOREALIUM_GD_MAX_BUCKETS) {
        max_active_bucket_count = BOREALIUM_GD_MAX_BUCKETS;
    }

    uint64_t retire_seq = ctx->max_recorded_submit_index > current_submit_index
                          ? ctx->max_recorded_submit_index
                          : current_submit_index;

    if (patch_count > 0u) {
        if (ctx->ext_depth_mutex_init) pthread_mutex_lock(&ctx->ext_depth_mutex);
        bool patch_cap_ok = gd_ensure_patch_staging_capacity(ctx, s, patch_count, retire_seq);
        if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);
        if (!patch_cap_ok) {
            return false;
        }
    }

    VkCommandBuffer cmd = (VkCommandBuffer)(uintptr_t)vk_cmd_buf_handle;

    /* 0a. One-time zero-clear of persistent sectionMetaBuf so untouched slots have active=0. */
    if (!ctx->section_meta_initialized) {
        ctx->vkCmdFillBuffer(cmd, ctx->section_meta_buf, 0, VK_WHOLE_SIZE, 0u);
        gd_emit_memory_barrier(
            ctx, cmd,
            VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_2_TRANSFER_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
        ctx->section_meta_initialized = true;
    }

    /* 0b. One-time clear & transition of 1x1 dummy Hi-Z texture -> SHADER_READ_ONLY_OPTIMAL. */
    if (!ctx->dummy_hiz_initialized) {
        VkImageSubresourceRange range;
        range.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        range.baseMipLevel = 0u;
        range.levelCount = 1u;
        range.baseArrayLayer = 0u;
        range.layerCount = 1u;

        gd_emit_image_barrier(
            ctx, cmd, ctx->dummy_hiz_img, VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u,
            VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_PIPELINE_STAGE_2_NONE, VK_ACCESS_2_NONE,
            VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0u,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);

        VkClearColorValue clear_val;
        memset(&clear_val, 0, sizeof(clear_val));
        ctx->vkCmdClearColorImage(
            cmd, ctx->dummy_hiz_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clear_val, 1u, &range);

        gd_emit_image_barrier(
            ctx, cmd, ctx->dummy_hiz_img, VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        ctx->dummy_hiz_initialized = true;
    }

    /* 1. Copy 320-byte Phase 1 camera packet + sparse visible-region visibility/bucket layout
     *    and compact activeSlots[] into UMA memory, while CPU-zeroing active draw counters. */
    memcpy(s->camera_ubo_mapped_p1, camera_ubo, BOREALIUM_GD_CAMERA_UBO_BYTES);

    const bool reset_phase2 = allow_mid_frame_hiz && (camera_ubo->prev_cam_block_int[3] != 0);
    uint32_t *vis_dst = (uint32_t *)s->frame_vis_mapped;
    uint32_t *bucket_base_dst = vis_dst + BOREALIUM_GD_REGION_VIS_WORDS;
    uint32_t *bucket_max_dst = bucket_base_dst + BOREALIUM_GD_MAX_BUCKETS;
    uint32_t *active_slots_dst = vis_dst + BOREALIUM_GD_FRAME_VIS_WORDS;

    uint32_t *p1_cnt_mapped = (uint32_t *)s->phase1_count_mapped;
    uint32_t *p2_cnt_mapped = reset_phase2 ? (uint32_t *)s->phase2_count_mapped : NULL;

    for (uint32_t i = 0u; i < visible_region_count; ++i) {
        int32_t r = visible_region_slots[i];
        if (r < 0 || (uint32_t)r >= BOREALIUM_GD_MAX_REGION_SLOTS) {
            continue;
        }
        const uint32_t *src = packed_region_data + (size_t)i * BOREALIUM_GD_PACKED_REGION_WORDS;
        memcpy(vis_dst + ((uint32_t)r << 3u), src, 8u * sizeof(uint32_t));
        uint32_t b0 = (uint32_t)r << 1u;
        uint32_t b1 = b0 | 1u;
        bucket_base_dst[b0] = src[8];
        bucket_max_dst[b0]  = src[9];
        bucket_base_dst[b1] = src[10];
        bucket_max_dst[b1]  = src[11];
        if (p1_cnt_mapped) {
            p1_cnt_mapped[b0] = 0u;
            p1_cnt_mapped[b1] = 0u;
        }
        if (p2_cnt_mapped) {
            p2_cnt_mapped[b0] = 0u;
            p2_cnt_mapped[b1] = 0u;
        }
    }

    if (active_slot_count > 0u && active_slot_ids != active_slots_dst) {
        memcpy(active_slots_dst, active_slot_ids, (size_t)active_slot_count * sizeof(uint32_t));
    }

    /* 2. Apply incremental dirty section metadata patches into persistent sectionMetaBuf. */
    bool did_gpu_transfer = false;
    if (patch_count > 0u) {
        gd_emit_memory_barrier(
            ctx, cmd,
            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT);

        uint8_t *staging = (uint8_t *)s->patch_staging_mapped;
        memcpy(staging, patch_words_20, (size_t)patch_count * (size_t)BOREALIUM_GD_SECTION_META_BYTES);

        VkBufferCopy copies[BOREALIUM_GD_MAX_COPY_REGIONS];
        uint32_t copy_count = 0u;
        uint32_t idx = 0u;

        while (idx < patch_count) {
            int32_t dst_slot = patch_slot_ids[idx];
            if (dst_slot < 0 || (uint32_t)dst_slot >= BOREALIUM_GD_MAX_SECTIONS) {
                idx++;
                continue;
            }
            uint32_t run_start = idx;
            uint32_t run_len = 1u;
            while (idx + run_len < patch_count &&
                   patch_slot_ids[idx + run_len] == dst_slot + (int32_t)run_len &&
                   (uint32_t)(dst_slot + (int32_t)run_len) < BOREALIUM_GD_MAX_SECTIONS) {
                run_len++;
            }

            copies[copy_count].srcOffset = (VkDeviceSize)run_start * (VkDeviceSize)BOREALIUM_GD_SECTION_META_BYTES;
            copies[copy_count].dstOffset = (VkDeviceSize)(uint32_t)dst_slot * (VkDeviceSize)BOREALIUM_GD_SECTION_META_BYTES;
            copies[copy_count].size = (VkDeviceSize)run_len * (VkDeviceSize)BOREALIUM_GD_SECTION_META_BYTES;
            copy_count++;

            if (copy_count == BOREALIUM_GD_MAX_COPY_REGIONS) {
                ctx->vkCmdCopyBuffer(cmd, s->patch_staging_buf, ctx->section_meta_buf, copy_count, copies);
                copy_count = 0u;
            }
            idx += run_len;
        }
        if (copy_count > 0u) {
            ctx->vkCmdCopyBuffer(cmd, s->patch_staging_buf, ctx->section_meta_buf, copy_count, copies);
        }
        did_gpu_transfer = true;
    }

    /* 3. Clear Phase 1 draw counts and Phase 2 queue header ONLY when needed:
     *    - On Apple Silicon UMA: already CPU-zeroed above (ZERO vkCmdFillBuffer / ZERO vkCmdUpdateBuffer!).
     *    - On discrete GPUs: range-bounded vkCmdFillBuffer over active buckets (never VK_WHOLE_SIZE).
     *    - Phase 2 queue header reset is skipped completely in single-phase mode (!reset_phase2). */
    uint32_t active_bucket_bytes = (max_active_bucket_count > 0u ? max_active_bucket_count : 1u) * (uint32_t)sizeof(uint32_t);
    s->active_bucket_bytes = active_bucket_bytes;
    s->phase2_counts_prezeroed = (p2_cnt_mapped != NULL);

    if (!p1_cnt_mapped) {
        ctx->vkCmdFillBuffer(cmd, s->phase1_count_buf, 0, active_bucket_bytes, 0u);
        did_gpu_transfer = true;
    }
    if (reset_phase2) {
        if (s->phase2_queue_mapped) {
            uint32_t *hdr = (uint32_t *)s->phase2_queue_mapped;
            hdr[0] = 0u;
            hdr[1] = 1u;
            hdr[2] = 1u;
            hdr[3] = 0u;
        } else {
            const uint32_t phase2_hdr[4] = { 0u, 1u, 1u, 0u };
            ctx->vkCmdUpdateBuffer(cmd, s->phase2_queue_buf, 0, sizeof(phase2_hdr), phase2_hdr);
            did_gpu_transfer = true;
        }
    }

    if (active_slot_count > 0u) {
        /* 4. Emit Transfer -> Compute barrier ONLY when a GPU transfer actually ran (host-coherent
         *    UMA writes prior to vkQueueSubmit are automatically visible without a barrier). */
        if (did_gpu_transfer) {
            gd_emit_memory_barrier(
                ctx, cmd,
                VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        /* 5. Dispatch Phase 1 compact compute shader (local_size_x = 32) over ONLY active_slot_count
         *    sections in visible regions (phase = 2u -> activeSlots[gid]), NEVER section_high_water! */
        gd_update_cull_descriptor_set_p1(ctx, s);
        ctx->vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->cull_pipe);
        ctx->vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->cull_pl,
                                     0u, 1u, &s->cull_set_p1, 0u, NULL);
        const uint32_t phase_compact = 2u;
        ctx->vkCmdPushConstants(cmd, ctx->cull_pl, VK_SHADER_STAGE_COMPUTE_BIT,
                                0u, sizeof(phase_compact), &phase_compact);
        ctx->vkCmdDispatch(cmd, (active_slot_count + 31u) / 32u, 1u, 1u);

        /* 6. ONE narrow COMPUTE -> DRAW_INDIRECT | COMPUTE barrier (Phase 1 draws + Phase 2 queue). */
        gd_emit_memory_barrier(
            ctx, cmd,
            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_SHADER_WRITE_BIT,
            VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT);
    } else if (did_gpu_transfer) {
        gd_emit_memory_barrier(
            ctx, cmd,
            VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT);
    }

    s->recorded_submit_index = current_submit_index;
    s->phase2_recorded = false;
    s->in_flight = true;
    if (current_submit_index > ctx->max_recorded_submit_index) {
        ctx->max_recorded_submit_index = current_submit_index;
    }
    return true;
}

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
    const BorealiumGpuDrivenCameraUbo *phase2_camera_ubo)
{
    if (!ctx || vk_cmd_buf_handle == 0ULL || vk_depth_image_handle == 0ULL) return false;
    if (slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) return false;
    if (width == 0u || height == 0u) return false;
    if (run_phase2_cull && !phase2_camera_ubo) return false;

    GdRingSlot *s = &ctx->ring[slot];
    if (s->phase2_recorded) {
        return false;
    }

    uint64_t retire_seq = ctx->max_recorded_submit_index > current_submit_index
                          ? ctx->max_recorded_submit_index
                          : current_submit_index;

    uint32_t hiz_w = 0u;
    uint32_t hiz_h = 0u;
    gd_calc_hiz_dims(width, height, &hiz_w, &hiz_h);

    if (ctx->ext_depth_mutex_init) pthread_mutex_lock(&ctx->ext_depth_mutex);
    if (!gd_ensure_hiz_pyramid(ctx, hiz_w, hiz_h, retire_seq)) {
        if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);
        return false;
    }
    if (!gd_ensure_ext_depth_view(ctx, vk_depth_image_handle, depth_texture_gen,
                                  depth_vk_format, width, height, retire_seq)) {
        if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);
        return false;
    }

    gd_update_ds_descriptor_sets(ctx, s);
    if (current_submit_index > ctx->ext_depth_last_used_submit) {
        ctx->ext_depth_last_used_submit = current_submit_index;
    }
    if (ctx->ext_depth_mutex_init) pthread_mutex_unlock(&ctx->ext_depth_mutex);

    VkCommandBuffer cmd = (VkCommandBuffer)(uintptr_t)vk_cmd_buf_handle;
    VkImage depth_img = (VkImage)(uintptr_t)vk_depth_image_handle;
    VkImageAspectFlags depth_aspect = VK_IMAGE_ASPECT_DEPTH_BIT |
        (gd_depth_format_has_stencil(depth_vk_format) ? VK_IMAGE_ASPECT_STENCIL_BIT : 0u);

    /*
     * 1. Depth attachment write (EARLY + LATE fragment tests) -> Compute sampled read on main.depth,
     *    plus WAR barrier on hiz_image before overwriting mips 0..N-1 with current-frame opaque depth.
     */
    gd_emit_image_barrier(
        ctx, cmd, depth_img, depth_aspect, 0u, 1u,
        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
        VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
        VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
        VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
        VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
        VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_ACCESS_SHADER_READ_BIT);

    gd_emit_image_barrier(
        ctx, cmd, ctx->hiz_image, VK_IMAGE_ASPECT_COLOR_BIT, 0u, ctx->mip_count,
        ctx->hiz_layout_initialized ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
        VK_IMAGE_LAYOUT_GENERAL,
        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_NONE,
        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0u,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

    /* 2. Generate conservative opaque-only Hi-Z mip pyramid capped to <= 512px on the longer edge. */
    ctx->vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->ds_pipe);

    uint32_t prev_w = width;
    uint32_t prev_h = height;

    for (uint32_t m = 0u; m < ctx->mip_count; ++m) {
        uint32_t dst_w = (m == 0u) ? ctx->hiz_width : gd_mip_dim(prev_w, 1u);
        uint32_t dst_h = (m == 0u) ? ctx->hiz_height : gd_mip_dim(prev_h, 1u);

        GdHiZDownsamplePush push;
        push.src_width = prev_w;
        push.src_height = prev_h;
        push.dst_width = dst_w;
        push.dst_height = dst_h;
        push.reverse_z = reverse_z ? 1u : 0u;
        push.copy_only = (m == 0u && dst_w == prev_w && dst_h == prev_h) ? 1u : 0u;

        ctx->vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->ds_pl,
                                     0u, 1u, &s->ds_sets[m], 0u, NULL);
        ctx->vkCmdPushConstants(cmd, ctx->ds_pl, VK_SHADER_STAGE_COMPUTE_BIT,
                                0u, (uint32_t)sizeof(push), &push);
        ctx->vkCmdDispatch(cmd, (dst_w + 7u) / 8u, (dst_h + 7u) / 8u, 1u);

        /*
         * Immediately after mip 0 finishes reading main.depth, emit the required WAR barrier
         * before Phase 2 opaque draws, solid entities, translucents, or clears write main.depth.
         */
        if (m == 0u) {
            gd_emit_image_barrier(
                ctx, cmd, depth_img, depth_aspect, 0u, 1u,
                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_NONE,
                VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT |
                VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT |
                VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT |
                VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
                VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0u,
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT |
                VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT |
                VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT |
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
                VK_ACCESS_TRANSFER_WRITE_BIT);
        }

        gd_emit_image_barrier(
            ctx, cmd, ctx->hiz_image, VK_IMAGE_ASPECT_COLOR_BIT, m, 1u,
            VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);

        prev_w = dst_w;
        prev_h = dst_h;
    }

    ctx->hiz_layout_initialized = true;

    /*
     * 3. Phase 2 indirect compute cull against the fresh current-frame opaque Hi-Z pyramid
     *    (zero CPU readback: dispatches directly from Phase2QueueBuffer written in Phase 1).
     */
    if (run_phase2_cull) {
        BorealiumGpuDrivenCameraUbo p2_ubo = *phase2_camera_ubo;
        p2_ubo.hiz_params[0] = ctx->hiz_width;
        p2_ubo.hiz_params[1] = ctx->hiz_height;
        p2_ubo.hiz_params[2] = ctx->mip_count;
        p2_ubo.hiz_params[3] = reverse_z ? 1u : 0u;
        memcpy(s->camera_ubo_mapped_p2, &p2_ubo, BOREALIUM_GD_CAMERA_UBO_BYTES);

        if (!s->phase2_counts_prezeroed) {
            uint32_t clear_bytes = s->active_bucket_bytes > 0u
                                   ? s->active_bucket_bytes
                                   : (uint32_t)(BOREALIUM_GD_MAX_BUCKETS * sizeof(uint32_t));
            ctx->vkCmdFillBuffer(cmd, s->phase2_count_buf, 0, clear_bytes, 0u);
            gd_emit_memory_barrier(
                ctx, cmd,
                VK_PIPELINE_STAGE_2_TRANSFER_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT |
                VK_ACCESS_2_SHADER_STORAGE_READ_BIT |
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        gd_update_cull_descriptor_set_p2(ctx, s);
        ctx->vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->cull_pipe);
        ctx->vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->cull_pl,
                                     0u, 1u, &s->cull_set_p2, 0u, NULL);
        const uint32_t phase1 = 1u;
        ctx->vkCmdPushConstants(cmd, ctx->cull_pl, VK_SHADER_STAGE_COMPUTE_BIT,
                                0u, sizeof(phase1), &phase1);
        ctx->vkCmdDispatchIndirect(cmd, s->phase2_queue_buf, 0);

        gd_emit_memory_barrier(
            ctx, cmd,
            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
            VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_SHADER_WRITE_BIT,
            VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
    }

    s->phase2_recorded = true;
    if (current_submit_index > s->recorded_submit_index) {
        s->recorded_submit_index = current_submit_index;
    }
    s->in_flight = true;
    if (current_submit_index > ctx->max_recorded_submit_index) {
        ctx->max_recorded_submit_index = current_submit_index;
    }
    return true;
}

/* ============================================================================
 * JNI Bindings for org.aurora.borealium.gpudriven.GpuDrivenNative
 * ============================================================================ */

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeCreate(
    JNIEnv *env, jclass cls,
    jlong vkInstance, jlong vkPhysicalDevice, jlong vkDevice,
    jlong pfnGetInstanceProcAddr, jlong pfnGetDeviceProcAddr)
{
    (void)env;
    (void)cls;
    BorealiumGpuDrivenContext *ctx = borealium_gpu_driven_create(
        (uint64_t)vkInstance, (uint64_t)vkPhysicalDevice, (uint64_t)vkDevice,
        (uint64_t)pfnGetInstanceProcAddr, (uint64_t)pfnGetDeviceProcAddr);
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeDestroy(
    JNIEnv *env, jclass cls, jlong ctxPtr, jlong vkSubmitSemaphore, jlong lastSubmittedIndex)
{
    (void)env;
    (void)cls;
    borealium_gpu_driven_destroy(
        (BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr,
        (uint64_t)vkSubmitSemaphore,
        (uint64_t)lastSubmittedIndex);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeAcquireSlot(
    JNIEnv *env, jclass cls, jlong ctxPtr, jlong vkSubmitSemaphore, jlong fallbackCompletedIndex)
{
    (void)env;
    (void)cls;
    return (jint)borealium_gpu_driven_acquire_slot(
        (BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr,
        (uint64_t)vkSubmitSemaphore,
        (uint64_t)fallbackCompletedIndex);
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeTouchSlotSubmitIndex(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot, jlong currentSubmitIndex)
{
    (void)env;
    (void)cls;
    borealium_gpu_driven_touch_slot_submit_index(
        (BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr,
        (int32_t)slot,
        (uint64_t)currentSubmitIndex);
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeOnExtDepthClosed(
    JNIEnv *env, jclass cls, jlong ctxPtr, jlong vkDepthImage, jlong textureGen, jlong vkSubmitSemaphore,
    jboolean destroying)
{
    (void)env;
    (void)cls;
    borealium_gpu_driven_on_ext_depth_closed(
        (BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr,
        (uint64_t)vkDepthImage,
        (uint64_t)textureGen,
        (uint64_t)vkSubmitSemaphore,
        destroying == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeInvalidateExtDepth(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    borealium_gpu_driven_invalidate_ext_depth((BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetPhase1IndirectBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)env;
    (void)cls;
    return (jlong)borealium_gpu_driven_get_phase1_indirect_buffer(
        (const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr, (int32_t)slot);
}

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetPhase1CountBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)env;
    (void)cls;
    return (jlong)borealium_gpu_driven_get_phase1_count_buffer(
        (const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr, (int32_t)slot);
}

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetPhase2IndirectBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)env;
    (void)cls;
    return (jlong)borealium_gpu_driven_get_phase2_indirect_buffer(
        (const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr, (int32_t)slot);
}

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetPhase2CountBuffer(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot)
{
    (void)env;
    (void)cls;
    return (jlong)borealium_gpu_driven_get_phase2_count_buffer(
        (const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr, (int32_t)slot);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetHiZWidth(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    return (jint)borealium_gpu_driven_get_hiz_width((const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetHiZHeight(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    return (jint)borealium_gpu_driven_get_hiz_height((const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeGetHiZMipCount(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    return (jint)borealium_gpu_driven_get_hiz_mip_count((const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeIsHiZReady(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    return borealium_gpu_driven_is_hiz_ready((const BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeRecordPhase1Cull(
    JNIEnv *env, jclass cls,
    jlong ctxPtr, jlong vkCmdBuf, jint slot, jlong currentSubmitIndex,
    jintArray cameraUboWords80,
    jintArray visibleRegionSlots, jint visibleRegionCount,
    jintArray packedRegionData,
    jintArray activeSlotIds, jint activeSlotCount,
    jint maxActiveBucketCount,
    jboolean allowMidFrameHiZ,
    jintArray patchSlotIds, jintArray patchWords20, jint patchCount,
    jint sectionHighWater)
{
    (void)cls;
    BorealiumGpuDrivenContext *ctx = (BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr;
    if (!ctx || !cameraUboWords80) {
        return JNI_FALSE;
    }
    if (slot < 0 || (uint32_t)slot >= BOREALIUM_GD_RING_SIZE) {
        return JNI_FALSE;
    }
    GdRingSlot *s = &ctx->ring[slot];
    if (s->in_flight || !s->frame_vis_mapped) {
        return JNI_FALSE;
    }
    if ((*env)->GetArrayLength(env, cameraUboWords80) < (jsize)BOREALIUM_GD_CAMERA_UBO_WORDS) {
        return JNI_FALSE;
    }

    uint32_t reg_cnt = visibleRegionCount > 0 ? (uint32_t)visibleRegionCount : 0u;
    if (reg_cnt > BOREALIUM_GD_MAX_REGION_SLOTS) {
        return JNI_FALSE;
    }
    if (reg_cnt > 0u) {
        if (!visibleRegionSlots || !packedRegionData) {
            return JNI_FALSE;
        }
        if ((uint32_t)(*env)->GetArrayLength(env, visibleRegionSlots) < reg_cnt ||
            (uint32_t)(*env)->GetArrayLength(env, packedRegionData) < reg_cnt * BOREALIUM_GD_PACKED_REGION_WORDS) {
            return JNI_FALSE;
        }
    }

    uint32_t act_cnt = activeSlotCount > 0 ? (uint32_t)activeSlotCount : 0u;
    if (act_cnt > BOREALIUM_GD_MAX_SECTIONS) {
        return JNI_FALSE;
    }
    if (act_cnt > 0u) {
        if (!activeSlotIds || (uint32_t)(*env)->GetArrayLength(env, activeSlotIds) < act_cnt) {
            return JNI_FALSE;
        }
    }

    BorealiumGpuDrivenCameraUbo ubo;
    (*env)->GetIntArrayRegion(env, cameraUboWords80, 0, (jsize)BOREALIUM_GD_CAMERA_UBO_WORDS, (jint *)&ubo);
    if ((*env)->ExceptionCheck(env)) {
        return JNI_FALSE;
    }

    uint32_t pc = patchCount > 0 ? (uint32_t)patchCount : 0u;
    if (pc > BOREALIUM_GD_MAX_SECTIONS) {
        return JNI_FALSE;
    }

    int32_t *slot_ids = NULL;
    uint32_t *words = NULL;
    int32_t stack_slots[256];
    uint32_t stack_words[256 * 20];

    if (pc > 0u) {
        if (!patchSlotIds || !patchWords20) {
            return JNI_FALSE;
        }
        if ((uint32_t)(*env)->GetArrayLength(env, patchSlotIds) < pc ||
            (uint32_t)(*env)->GetArrayLength(env, patchWords20) < pc * 20u) {
            return JNI_FALSE;
        }
        if (pc <= 256u) {
            slot_ids = stack_slots;
            words = stack_words;
        } else {
            slot_ids = (int32_t *)malloc((size_t)pc * sizeof(int32_t));
            words = (uint32_t *)malloc((size_t)pc * 20u * sizeof(uint32_t));
            if (!slot_ids || !words) {
                free(slot_ids);
                free(words);
                return JNI_FALSE;
            }
        }
        (*env)->GetIntArrayRegion(env, patchSlotIds, 0, (jsize)pc, (jint *)slot_ids);
        (*env)->GetIntArrayRegion(env, patchWords20, 0, (jsize)(pc * 20u), (jint *)words);
        if ((*env)->ExceptionCheck(env)) {
            if (pc > 256u) {
                free(slot_ids);
                free(words);
            }
            return JNI_FALSE;
        }
    }

    if (reg_cnt > 0u) {
        (*env)->GetIntArrayRegion(env, visibleRegionSlots, 0, (jsize)reg_cnt, (jint *)ctx->region_slot_scratch);
        (*env)->GetIntArrayRegion(env, packedRegionData, 0,
                                  (jsize)(reg_cnt * BOREALIUM_GD_PACKED_REGION_WORDS),
                                  (jint *)ctx->region_data_scratch);
        if ((*env)->ExceptionCheck(env)) {
            if (pc > 256u) {
                free(slot_ids);
                free(words);
            }
            return JNI_FALSE;
        }
    }

    /* Slot is verified idle (!s->in_flight): copy activeSlotIds directly into UMA mapped memory
     * (zero intermediate 256 KiB scratch buffer, zero double memcpy). */
    uint32_t *active_dst = ((uint32_t *)s->frame_vis_mapped) + BOREALIUM_GD_FRAME_VIS_WORDS;
    if (act_cnt > 0u) {
        (*env)->GetIntArrayRegion(env, activeSlotIds, 0, (jsize)act_cnt, (jint *)active_dst);
        if ((*env)->ExceptionCheck(env)) {
            if (pc > 256u) {
                free(slot_ids);
                free(words);
            }
            return JNI_FALSE;
        }
    }

    bool ok = borealium_gpu_driven_record_phase1_cull(
        ctx,
        (uint64_t)vkCmdBuf,
        (int32_t)slot,
        (uint64_t)currentSubmitIndex,
        &ubo,
        reg_cnt > 0u ? ctx->region_slot_scratch : NULL,
        reg_cnt,
        reg_cnt > 0u ? ctx->region_data_scratch : NULL,
        act_cnt > 0u ? active_dst : NULL,
        act_cnt,
        maxActiveBucketCount > 0 ? (uint32_t)maxActiveBucketCount : 0u,
        allowMidFrameHiZ == JNI_TRUE,
        slot_ids,
        words,
        pc,
        sectionHighWater > 0 ? (uint32_t)sectionHighWater : 0u);

    if (pc > 256u) {
        free(slot_ids);
        free(words);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_gpudriven_GpuDrivenNative_nativeRecordMidFrameHiZAndPhase2(
    JNIEnv *env, jclass cls,
    jlong ctxPtr, jlong vkCmdBuf, jint slot, jlong currentSubmitIndex,
    jlong vkDepthImage, jlong depthTextureGen, jint depthVkFormat,
    jint width, jint height, jboolean reverseZ,
    jboolean runPhase2Cull, jintArray phase2CameraUboWords80)
{
    (void)cls;
    BorealiumGpuDrivenContext *ctx = (BorealiumGpuDrivenContext *)(uintptr_t)ctxPtr;
    if (!ctx) return JNI_FALSE;

    BorealiumGpuDrivenCameraUbo p2_ubo;
    const BorealiumGpuDrivenCameraUbo *p2_ubo_ptr = NULL;
    if (runPhase2Cull) {
        if (!phase2CameraUboWords80 ||
            (*env)->GetArrayLength(env, phase2CameraUboWords80) < (jsize)BOREALIUM_GD_CAMERA_UBO_WORDS) {
            return JNI_FALSE;
        }
        (*env)->GetIntArrayRegion(env, phase2CameraUboWords80, 0,
                                  (jsize)BOREALIUM_GD_CAMERA_UBO_WORDS, (jint *)&p2_ubo);
        if ((*env)->ExceptionCheck(env)) {
            return JNI_FALSE;
        }
        p2_ubo_ptr = &p2_ubo;
    }

    bool ok = borealium_gpu_driven_record_mid_frame_hiz_and_phase2(
        ctx,
        (uint64_t)vkCmdBuf,
        (int32_t)slot,
        (uint64_t)currentSubmitIndex,
        (uint64_t)vkDepthImage,
        (uint64_t)depthTextureGen,
        (int32_t)depthVkFormat,
        width > 0 ? (uint32_t)width : 0u,
        height > 0 ? (uint32_t)height : 0u,
        reverseZ ? 1u : 0u,
        runPhase2Cull ? true : false,
        p2_ubo_ptr);
    return ok ? JNI_TRUE : JNI_FALSE;
}
