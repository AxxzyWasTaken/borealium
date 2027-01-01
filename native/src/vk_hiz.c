#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <dlfcn.h>

#include "borealium_hiz.h"
#include "borealium_hiz_spv.h"

#define BOREALIUM_MAX_RETIRED 64u

typedef struct {
    uint32_t src_width;
    uint32_t src_height;
    uint32_t dst_width;
    uint32_t dst_height;
    uint32_t reverse_z;
    uint32_t copy_only;
} HiZDownsamplePush;

typedef struct {
    float view_proj[16];
    float cam_pos_expand[4];
    uint32_t hiz_width;
    uint32_t hiz_height;
    uint32_t mip_count;
    uint32_t section_count;
    uint32_t reverse_z;
    float depth_bias;
    float near_plane;
    uint32_t pad0;
} HiZCullPush;

typedef enum {
    RETIRED_IMAGE = 1,
    RETIRED_MEMORY = 2,
    RETIRED_VIEW = 3,
    RETIRED_POOL = 4
} RetiredKind;

typedef struct {
    RetiredKind kind;
    uint64_t handle;
    uint64_t retire_seq;
} RetiredObject;

typedef struct {
    VkBuffer aabb_buf;
    VkDeviceMemory aabb_mem;
    void *aabb_mapped;

    VkBuffer vis_buf;
    VkDeviceMemory vis_mem;
    void *vis_mapped;

    VkFence fence;
    VkDescriptorPool desc_pool;
    VkDescriptorSet cull_set;
    VkDescriptorSet ds_sets[BOREALIUM_HIZ_MAX_MIPS];

    uint64_t submit_seq;
    uint32_t section_count;
    uint32_t bound_hiz_gen;
    uint64_t bound_depth_view;
    bool in_flight;
    bool completed_unread;
} HiZRingSlot;

struct BorealiumHiZContext {
    VkInstance instance;
    VkPhysicalDevice physical_device;
    VkDevice device;
    void *vulkan_dl_handle;

    PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr vkGetDeviceProcAddr;

    /* Instance functions */
    PFN_vkGetPhysicalDeviceMemoryProperties vkGetPhysicalDeviceMemoryProperties;
    PFN_vkGetPhysicalDeviceProperties2 vkGetPhysicalDeviceProperties2;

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
    PFN_vkCreateFence vkCreateFence;
    PFN_vkDestroyFence vkDestroyFence;
    PFN_vkGetFenceStatus vkGetFenceStatus;
    PFN_vkResetFences vkResetFences;
    PFN_vkWaitForFences vkWaitForFences;
    PFN_vkQueueSubmit vkQueueSubmit;
    PFN_vkCmdBindPipeline vkCmdBindPipeline;
    PFN_vkCmdBindDescriptorSets vkCmdBindDescriptorSets;
    PFN_vkCmdPushConstants vkCmdPushConstants;
    PFN_vkCmdPipelineBarrier vkCmdPipelineBarrier;
    PFN_vkCmdDispatch vkCmdDispatch;

    VkPhysicalDeviceMemoryProperties mem_props;

    VkShaderModule ds_shader;
    VkShaderModule cull_shader;
    VkDescriptorSetLayout ds_dsl;
    VkDescriptorSetLayout cull_dsl;
    VkPipelineLayout ds_pl;
    VkPipelineLayout cull_pl;
    VkPipeline ds_pipe;
    VkPipeline cull_pipe;
    VkSampler sampler;

    VkImage hiz_image;
    VkDeviceMemory hiz_mem;
    VkImageView hiz_full_view;
    VkImageView hiz_mip_views[BOREALIUM_HIZ_MAX_MIPS];
    uint32_t hiz_width;
    uint32_t hiz_height;
    uint32_t mip_count;
    uint32_t hiz_gen;
    bool hiz_layout_initialized;

    uint64_t ext_depth_image;
    int32_t ext_depth_format;
    VkImageView ext_depth_view;

    HiZRingSlot ring[BOREALIUM_HIZ_RING_SIZE];
    uint64_t next_submit_seq;
    uint64_t completed_seq;

    RetiredObject retired[BOREALIUM_MAX_RETIRED];
    uint32_t retired_count;
};

static uint32_t mip_dim(uint32_t base, uint32_t mip) {
    uint32_t v = base >> mip;
    return v > 0u ? v : 1u;
}

static uint32_t calc_mip_count(uint32_t w, uint32_t h) {
    uint32_t m = w > h ? w : h;
    uint32_t count = 1u;
    while (m > 1u && count < BOREALIUM_HIZ_MAX_MIPS) {
        m >>= 1u;
        count++;
    }
    return count;
}

static int32_t find_memory_type(const VkPhysicalDeviceMemoryProperties *props,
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

static void retire_object(BorealiumHiZContext *ctx, RetiredKind kind, uint64_t handle) {
    if (handle == 0ULL) return;
    if (ctx->retired_count < BOREALIUM_MAX_RETIRED) {
        ctx->retired[ctx->retired_count].kind = kind;
        ctx->retired[ctx->retired_count].handle = handle;
        ctx->retired[ctx->retired_count].retire_seq = ctx->next_submit_seq;
        ctx->retired_count++;
    }
}

static void destroy_retired_object(BorealiumHiZContext *ctx, const RetiredObject *obj) {
    switch (obj->kind) {
        case RETIRED_VIEW:
            ctx->vkDestroyImageView(ctx->device, (VkImageView)(uintptr_t)obj->handle, NULL);
            break;
        case RETIRED_IMAGE:
            ctx->vkDestroyImage(ctx->device, (VkImage)(uintptr_t)obj->handle, NULL);
            break;
        case RETIRED_MEMORY:
            ctx->vkFreeMemory(ctx->device, (VkDeviceMemory)(uintptr_t)obj->handle, NULL);
            break;
        case RETIRED_POOL:
            ctx->vkDestroyDescriptorPool(ctx->device, (VkDescriptorPool)(uintptr_t)obj->handle, NULL);
            break;
    }
}

static void reap_retired(BorealiumHiZContext *ctx, bool force_all) {
    uint32_t write_idx = 0;
    for (uint32_t i = 0; i < ctx->retired_count; ++i) {
        if (force_all || ctx->completed_seq >= ctx->retired[i].retire_seq) {
            destroy_retired_object(ctx, &ctx->retired[i]);
        } else {
            ctx->retired[write_idx++] = ctx->retired[i];
        }
    }
    ctx->retired_count = write_idx;
}

static void retire_hiz_pyramid(BorealiumHiZContext *ctx) {
    for (uint32_t m = 0; m < BOREALIUM_HIZ_MAX_MIPS; ++m) {
        if (ctx->hiz_mip_views[m] != VK_NULL_HANDLE) {
            retire_object(ctx, RETIRED_VIEW, (uint64_t)(uintptr_t)ctx->hiz_mip_views[m]);
            ctx->hiz_mip_views[m] = VK_NULL_HANDLE;
        }
    }
    if (ctx->hiz_full_view != VK_NULL_HANDLE) {
        retire_object(ctx, RETIRED_VIEW, (uint64_t)(uintptr_t)ctx->hiz_full_view);
        ctx->hiz_full_view = VK_NULL_HANDLE;
    }
    if (ctx->hiz_image != VK_NULL_HANDLE) {
        retire_object(ctx, RETIRED_IMAGE, (uint64_t)(uintptr_t)ctx->hiz_image);
        ctx->hiz_image = VK_NULL_HANDLE;
    }
    if (ctx->hiz_mem != VK_NULL_HANDLE) {
        retire_object(ctx, RETIRED_MEMORY, (uint64_t)(uintptr_t)ctx->hiz_mem);
        ctx->hiz_mem = VK_NULL_HANDLE;
    }
    ctx->hiz_width = 0;
    ctx->hiz_height = 0;
    ctx->mip_count = 0;
    ctx->hiz_layout_initialized = false;
}

static bool ensure_hiz_pyramid(BorealiumHiZContext *ctx, uint32_t width, uint32_t height) {
    if (width == 0u || height == 0u) return false;
    if (ctx->hiz_image != VK_NULL_HANDLE && ctx->hiz_width == width && ctx->hiz_height == height) {
        return true;
    }

    retire_hiz_pyramid(ctx);

    uint32_t mips = calc_mip_count(width, height);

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
    int32_t mem_idx = find_memory_type(&ctx->mem_props, req.memoryTypeBits,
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
    ctx->hiz_gen++;
    ctx->hiz_layout_initialized = false;

    for (uint32_t m = 0; m < mips; ++m) {
        ivci.subresourceRange.baseMipLevel = m;
        ivci.subresourceRange.levelCount = 1u;
        if (ctx->vkCreateImageView(ctx->device, &ivci, NULL, &ctx->hiz_mip_views[m]) != VK_SUCCESS) {
            retire_hiz_pyramid(ctx);
            reap_retired(ctx, false);
            return false;
        }
    }
    return true;
}

static bool ensure_ext_depth_view(BorealiumHiZContext *ctx, uint64_t depth_image_handle, int32_t vk_format) {
    if (depth_image_handle == 0ULL) return false;
    if (ctx->ext_depth_view != VK_NULL_HANDLE &&
        ctx->ext_depth_image == depth_image_handle &&
        ctx->ext_depth_format == vk_format) {
        return true;
    }

    if (ctx->ext_depth_view != VK_NULL_HANDLE) {
        retire_object(ctx, RETIRED_VIEW, (uint64_t)(uintptr_t)ctx->ext_depth_view);
        ctx->ext_depth_view = VK_NULL_HANDLE;
    }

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
        ctx->ext_depth_image = 0ULL;
        ctx->ext_depth_format = 0;
        return false;
    }
    ctx->ext_depth_image = depth_image_handle;
    ctx->ext_depth_format = vk_format;
    ctx->ext_depth_view = view;
    return true;
}

static bool create_uma_buffer(BorealiumHiZContext *ctx, VkDeviceSize size, VkBufferUsageFlags usage,
                              VkBuffer *out_buf, VkDeviceMemory *out_mem, void **out_mapped) {
    VkBufferCreateInfo bci;
    memset(&bci, 0, sizeof(bci));
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = size;
    bci.usage = usage;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    if (ctx->vkCreateBuffer(ctx->device, &bci, NULL, out_buf) != VK_SUCCESS) {
        return false;
    }

    VkMemoryRequirements req;
    ctx->vkGetBufferMemoryRequirements(ctx->device, *out_buf, &req);

    /* Prefer Apple Silicon UMA (DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT), fallback to HOST_VISIBLE | HOST_COHERENT. */
    int32_t mem_idx = find_memory_type(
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
        return false;
    }
    if (ctx->vkBindBufferMemory(ctx->device, *out_buf, *out_mem, 0) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, *out_mem, NULL);
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_mem = VK_NULL_HANDLE;
        *out_buf = VK_NULL_HANDLE;
        return false;
    }
    if (ctx->vkMapMemory(ctx->device, *out_mem, 0, size, 0, out_mapped) != VK_SUCCESS) {
        ctx->vkFreeMemory(ctx->device, *out_mem, NULL);
        ctx->vkDestroyBuffer(ctx->device, *out_buf, NULL);
        *out_mem = VK_NULL_HANDLE;
        *out_buf = VK_NULL_HANDLE;
        return false;
    }
    memset(*out_mapped, 0, (size_t)size);
    return true;
}

static bool load_vk_functions(BorealiumHiZContext *ctx) {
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
    LOAD_DEV(vkCreateFence);
    LOAD_DEV(vkDestroyFence);
    LOAD_DEV(vkGetFenceStatus);
    LOAD_DEV(vkResetFences);
    LOAD_DEV(vkWaitForFences);
    LOAD_DEV(vkQueueSubmit);
    LOAD_DEV(vkCmdBindPipeline);
    LOAD_DEV(vkCmdBindDescriptorSets);
    LOAD_DEV(vkCmdPushConstants);
    LOAD_DEV(vkCmdPipelineBarrier);
    LOAD_DEV(vkCmdDispatch);

#undef LOAD_INST
#undef LOAD_DEV
    return true;
}

BorealiumHiZContext *borealium_hiz_create(
    uint64_t vk_instance_handle,
    uint64_t vk_physical_device_handle,
    uint64_t vk_device_handle,
    uint64_t pfn_vk_get_instance_proc_addr,
    uint64_t pfn_vk_get_device_proc_addr)
{
    if (vk_instance_handle == 0ULL || vk_physical_device_handle == 0ULL || vk_device_handle == 0ULL) {
        return NULL;
    }

    BorealiumHiZContext *ctx = (BorealiumHiZContext *)calloc(1, sizeof(BorealiumHiZContext));
    if (!ctx) return NULL;

    ctx->instance = (VkInstance)(uintptr_t)vk_instance_handle;
    ctx->physical_device = (VkPhysicalDevice)(uintptr_t)vk_physical_device_handle;
    ctx->device = (VkDevice)(uintptr_t)vk_device_handle;
    ctx->vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)(uintptr_t)pfn_vk_get_instance_proc_addr;
    ctx->vkGetDeviceProcAddr = (PFN_vkGetDeviceProcAddr)(uintptr_t)pfn_vk_get_device_proc_addr;

    if (!ctx->vkGetInstanceProcAddr) {
        ctx->vulkan_dl_handle = dlopen("libvulkan.so.1", RTLD_LAZY | RTLD_LOCAL);
        if (!ctx->vulkan_dl_handle) ctx->vulkan_dl_handle = dlopen("libvulkan.so", RTLD_LAZY | RTLD_LOCAL);
        if (ctx->vulkan_dl_handle) {
            ctx->vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(ctx->vulkan_dl_handle, "vkGetInstanceProcAddr");
        }
    }
    if (!ctx->vkGetInstanceProcAddr) {
        borealium_hiz_destroy(ctx);
        return NULL;
    }
    if (!ctx->vkGetDeviceProcAddr) {
        ctx->vkGetDeviceProcAddr = (PFN_vkGetDeviceProcAddr)ctx->vkGetInstanceProcAddr(ctx->instance, "vkGetDeviceProcAddr");
    }
    if (!ctx->vkGetDeviceProcAddr || !load_vk_functions(ctx)) {
        borealium_hiz_destroy(ctx);
        return NULL;
    }

    /* Check Vulkan 1.1 subgroup ballot capability if vkGetPhysicalDeviceProperties2 is present. */
    if (ctx->vkGetPhysicalDeviceProperties2) {
        VkPhysicalDeviceSubgroupProperties sg;
        memset(&sg, 0, sizeof(sg));
        sg.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES;

        VkPhysicalDeviceProperties2 p2;
        memset(&p2, 0, sizeof(p2));
        p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
        p2.pNext = &sg;
        ctx->vkGetPhysicalDeviceProperties2(ctx->physical_device, &p2);

        if ((sg.supportedStages & VK_SHADER_STAGE_COMPUTE_BIT) == 0 ||
            (sg.supportedOperations & VK_SUBGROUP_FEATURE_BALLOT_BIT) == 0) {
            borealium_hiz_destroy(ctx);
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
        borealium_hiz_destroy(ctx);
        return NULL;
    }
    smci.codeSize = sizeof(k_borealium_hiz_cull_spv);
    smci.pCode = k_borealium_hiz_cull_spv;
    if (ctx->vkCreateShaderModule(ctx->device, &smci, NULL, &ctx->cull_shader) != VK_SUCCESS) {
        borealium_hiz_destroy(ctx);
        return NULL;
    }

    /* Downsample descriptor set layout: binding 0 = combined image sampler, binding 1 = storage image. */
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
        borealium_hiz_destroy(ctx);
        return NULL;
    }

    /* Cull descriptor set layout: binding 0 = sampler2D, binding 1 = AABB SSBO, binding 2 = vis SSBO. */
    VkDescriptorSetLayoutBinding cull_bindings[3];
    memset(cull_bindings, 0, sizeof(cull_bindings));
    cull_bindings[0].binding = 0u;
    cull_bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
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

    dslci.bindingCount = 3u;
    dslci.pBindings = cull_bindings;
    if (ctx->vkCreateDescriptorSetLayout(ctx->device, &dslci, NULL, &ctx->cull_dsl) != VK_SUCCESS) {
        borealium_hiz_destroy(ctx);
        return NULL;
    }

    /* Pipeline layouts. */
    VkPushConstantRange pcr;
    pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    pcr.offset = 0u;
    pcr.size = (uint32_t)sizeof(HiZDownsamplePush);

    VkPipelineLayoutCreateInfo plci;
    memset(&plci, 0, sizeof(plci));
    plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plci.setLayoutCount = 1u;
    plci.pSetLayouts = &ctx->ds_dsl;
    plci.pushConstantRangeCount = 1u;
    plci.pPushConstantRanges = &pcr;
    if (ctx->vkCreatePipelineLayout(ctx->device, &plci, NULL, &ctx->ds_pl) != VK_SUCCESS) {
        borealium_hiz_destroy(ctx);
        return NULL;
    }

    pcr.size = (uint32_t)sizeof(HiZCullPush);
    plci.pSetLayouts = &ctx->cull_dsl;
    if (ctx->vkCreatePipelineLayout(ctx->device, &plci, NULL, &ctx->cull_pl) != VK_SUCCESS) {
        borealium_hiz_destroy(ctx);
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
        borealium_hiz_destroy(ctx);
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
        borealium_hiz_destroy(ctx);
        return NULL;
    }

    /* Ring slots: persistent UMA SSBOs + fence + per-slot descriptor pool/sets. */
    const VkDeviceSize aabb_bytes = (VkDeviceSize)BOREALIUM_HIZ_MAX_SECTIONS * sizeof(BorealiumHiZAABB);
    const VkDeviceSize vis_bytes = (VkDeviceSize)BOREALIUM_HIZ_VIS_WORDS * sizeof(uint32_t);

    for (uint32_t i = 0; i < BOREALIUM_HIZ_RING_SIZE; ++i) {
        HiZRingSlot *s = &ctx->ring[i];
        if (!create_uma_buffer(ctx, aabb_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                               &s->aabb_buf, &s->aabb_mem, &s->aabb_mapped)) {
            borealium_hiz_destroy(ctx);
            return NULL;
        }
        if (!create_uma_buffer(ctx, vis_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                               &s->vis_buf, &s->vis_mem, &s->vis_mapped)) {
            borealium_hiz_destroy(ctx);
            return NULL;
        }

        VkFenceCreateInfo fci;
        memset(&fci, 0, sizeof(fci));
        fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        if (ctx->vkCreateFence(ctx->device, &fci, NULL, &s->fence) != VK_SUCCESS) {
            borealium_hiz_destroy(ctx);
            return NULL;
        }

        VkDescriptorPoolSize pool_sizes[3];
        pool_sizes[0].type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        pool_sizes[0].descriptorCount = BOREALIUM_HIZ_MAX_MIPS + 1u;
        pool_sizes[1].type = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        pool_sizes[1].descriptorCount = BOREALIUM_HIZ_MAX_MIPS;
        pool_sizes[2].type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        pool_sizes[2].descriptorCount = 2u;

        VkDescriptorPoolCreateInfo dpci;
        memset(&dpci, 0, sizeof(dpci));
        dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        dpci.maxSets = BOREALIUM_HIZ_MAX_MIPS + 1u;
        dpci.poolSizeCount = 3u;
        dpci.pPoolSizes = pool_sizes;
        if (ctx->vkCreateDescriptorPool(ctx->device, &dpci, NULL, &s->desc_pool) != VK_SUCCESS) {
            borealium_hiz_destroy(ctx);
            return NULL;
        }

        VkDescriptorSetLayout layouts[BOREALIUM_HIZ_MAX_MIPS + 1u];
        layouts[0] = ctx->cull_dsl;
        for (uint32_t m = 0; m < BOREALIUM_HIZ_MAX_MIPS; ++m) {
            layouts[1u + m] = ctx->ds_dsl;
        }

        VkDescriptorSet sets[BOREALIUM_HIZ_MAX_MIPS + 1u];
        VkDescriptorSetAllocateInfo dsai;
        memset(&dsai, 0, sizeof(dsai));
        dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsai.descriptorPool = s->desc_pool;
        dsai.descriptorSetCount = BOREALIUM_HIZ_MAX_MIPS + 1u;
        dsai.pSetLayouts = layouts;
        if (ctx->vkAllocateDescriptorSets(ctx->device, &dsai, sets) != VK_SUCCESS) {
            borealium_hiz_destroy(ctx);
            return NULL;
        }
        s->cull_set = sets[0];
        for (uint32_t m = 0; m < BOREALIUM_HIZ_MAX_MIPS; ++m) {
            s->ds_sets[m] = sets[1u + m];
        }
    }

    return ctx;
}

void borealium_hiz_destroy(BorealiumHiZContext *ctx) {
    if (!ctx) return;

    if (ctx->device != VK_NULL_HANDLE) {
        /* Wait ONLY on our own in-flight ring fences during teardown (never vkDeviceWaitIdle). */
        for (uint32_t i = 0; i < BOREALIUM_HIZ_RING_SIZE; ++i) {
            HiZRingSlot *s = &ctx->ring[i];
            if (s->in_flight && s->fence != VK_NULL_HANDLE && ctx->vkWaitForFences) {
                ctx->vkWaitForFences(ctx->device, 1u, &s->fence, VK_TRUE, 2000000000ULL);
                s->in_flight = false;
            }
        }

        retire_hiz_pyramid(ctx);
        if (ctx->ext_depth_view != VK_NULL_HANDLE) {
            retire_object(ctx, RETIRED_VIEW, (uint64_t)(uintptr_t)ctx->ext_depth_view);
            ctx->ext_depth_view = VK_NULL_HANDLE;
        }
        reap_retired(ctx, true);

        for (uint32_t i = 0; i < BOREALIUM_HIZ_RING_SIZE; ++i) {
            HiZRingSlot *s = &ctx->ring[i];
            if (s->desc_pool != VK_NULL_HANDLE && ctx->vkDestroyDescriptorPool) {
                ctx->vkDestroyDescriptorPool(ctx->device, s->desc_pool, NULL);
            }
            if (s->fence != VK_NULL_HANDLE && ctx->vkDestroyFence) {
                ctx->vkDestroyFence(ctx->device, s->fence, NULL);
            }
            if (s->aabb_mapped && s->aabb_mem != VK_NULL_HANDLE && ctx->vkUnmapMemory) {
                ctx->vkUnmapMemory(ctx->device, s->aabb_mem);
            }
            if (s->aabb_buf != VK_NULL_HANDLE && ctx->vkDestroyBuffer) {
                ctx->vkDestroyBuffer(ctx->device, s->aabb_buf, NULL);
            }
            if (s->aabb_mem != VK_NULL_HANDLE && ctx->vkFreeMemory) {
                ctx->vkFreeMemory(ctx->device, s->aabb_mem, NULL);
            }
            if (s->vis_mapped && s->vis_mem != VK_NULL_HANDLE && ctx->vkUnmapMemory) {
                ctx->vkUnmapMemory(ctx->device, s->vis_mem);
            }
            if (s->vis_buf != VK_NULL_HANDLE && ctx->vkDestroyBuffer) {
                ctx->vkDestroyBuffer(ctx->device, s->vis_buf, NULL);
            }
            if (s->vis_mem != VK_NULL_HANDLE && ctx->vkFreeMemory) {
                ctx->vkFreeMemory(ctx->device, s->vis_mem, NULL);
            }
        }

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

    if (ctx->vulkan_dl_handle) {
        dlclose(ctx->vulkan_dl_handle);
    }
    free(ctx);
}

void borealium_hiz_poll_ready(BorealiumHiZContext *ctx, int32_t *out_ready_slot, uint32_t *out_section_count) {
    if (out_ready_slot) *out_ready_slot = -1;
    if (out_section_count) *out_section_count = 0u;
    if (!ctx) return;

    int32_t newest_slot = -1;
    uint64_t newest_seq = 0ULL;

    for (uint32_t i = 0; i < BOREALIUM_HIZ_RING_SIZE; ++i) {
        HiZRingSlot *s = &ctx->ring[i];
        if (s->in_flight) {
            VkResult st = ctx->vkGetFenceStatus(ctx->device, s->fence);
            if (st == VK_SUCCESS) {
                s->in_flight = false;
                s->completed_unread = true;
                if (s->submit_seq > ctx->completed_seq) {
                    ctx->completed_seq = s->submit_seq;
                }
            }
        }
        if (s->completed_unread && s->submit_seq > newest_seq) {
            newest_seq = s->submit_seq;
            newest_slot = (int32_t)i;
        }
    }

    if (newest_slot >= 0) {
        for (uint32_t i = 0; i < BOREALIUM_HIZ_RING_SIZE; ++i) {
            ctx->ring[i].completed_unread = false;
        }
        if (out_ready_slot) *out_ready_slot = newest_slot;
        if (out_section_count) *out_section_count = ctx->ring[newest_slot].section_count;
    }

    reap_retired(ctx, false);
}

int32_t borealium_hiz_acquire_write_slot(BorealiumHiZContext *ctx) {
    if (!ctx) return -1;
    for (uint32_t i = 0; i < BOREALIUM_HIZ_RING_SIZE; ++i) {
        HiZRingSlot *s = &ctx->ring[i];
        if (!s->in_flight) {
            return (int32_t)i;
        }
        if (ctx->vkGetFenceStatus(ctx->device, s->fence) == VK_SUCCESS) {
            s->in_flight = false;
            s->completed_unread = true;
            if (s->submit_seq > ctx->completed_seq) {
                ctx->completed_seq = s->submit_seq;
            }
            return (int32_t)i;
        }
    }
    return -1;
}

BorealiumHiZAABB *borealium_hiz_get_aabb_ptr(BorealiumHiZContext *ctx, int32_t slot) {
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_HIZ_RING_SIZE) return NULL;
    return (BorealiumHiZAABB *)ctx->ring[slot].aabb_mapped;
}

const uint32_t *borealium_hiz_get_vis_ptr(const BorealiumHiZContext *ctx, int32_t slot) {
    if (!ctx || slot < 0 || (uint32_t)slot >= BOREALIUM_HIZ_RING_SIZE) return NULL;
    return (const uint32_t *)ctx->ring[slot].vis_mapped;
}

static void update_slot_descriptors(BorealiumHiZContext *ctx, HiZRingSlot *s) {
    if (s->bound_hiz_gen == ctx->hiz_gen &&
        s->bound_depth_view == (uint64_t)(uintptr_t)ctx->ext_depth_view) {
        return;
    }

    VkDescriptorImageInfo img_infos[BOREALIUM_HIZ_MAX_MIPS * 2u + 1u];
    VkDescriptorBufferInfo buf_infos[2];
    VkWriteDescriptorSet writes[BOREALIUM_HIZ_MAX_MIPS * 2u + 3u];
    uint32_t w = 0u;
    uint32_t ii = 0u;

    /* Cull descriptor set */
    img_infos[ii].sampler = ctx->sampler;
    img_infos[ii].imageView = ctx->hiz_full_view;
    img_infos[ii].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

    memset(&writes[w], 0, sizeof(writes[w]));
    writes[w].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[w].dstSet = s->cull_set;
    writes[w].dstBinding = 0u;
    writes[w].descriptorCount = 1u;
    writes[w].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    writes[w].pImageInfo = &img_infos[ii];
    w++;
    ii++;

    buf_infos[0].buffer = s->aabb_buf;
    buf_infos[0].offset = 0;
    buf_infos[0].range = VK_WHOLE_SIZE;

    memset(&writes[w], 0, sizeof(writes[w]));
    writes[w].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[w].dstSet = s->cull_set;
    writes[w].dstBinding = 1u;
    writes[w].descriptorCount = 1u;
    writes[w].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[w].pBufferInfo = &buf_infos[0];
    w++;

    buf_infos[1].buffer = s->vis_buf;
    buf_infos[1].offset = 0;
    buf_infos[1].range = VK_WHOLE_SIZE;

    memset(&writes[w], 0, sizeof(writes[w]));
    writes[w].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[w].dstSet = s->cull_set;
    writes[w].dstBinding = 2u;
    writes[w].descriptorCount = 1u;
    writes[w].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[w].pBufferInfo = &buf_infos[1];
    w++;

    /* Downsample descriptor sets for each mip */
    for (uint32_t m = 0; m < ctx->mip_count; ++m) {
        img_infos[ii].sampler = ctx->sampler;
        img_infos[ii].imageView = (m == 0u) ? ctx->ext_depth_view : ctx->hiz_mip_views[m - 1u];
        img_infos[ii].imageLayout = (m == 0u) ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

        memset(&writes[w], 0, sizeof(writes[w]));
        writes[w].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[w].dstSet = s->ds_sets[m];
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
        writes[w].dstSet = s->ds_sets[m];
        writes[w].dstBinding = 1u;
        writes[w].descriptorCount = 1u;
        writes[w].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        writes[w].pImageInfo = &img_infos[ii];
        w++;
        ii++;
    }

    ctx->vkUpdateDescriptorSets(ctx->device, w, writes, 0u, NULL);
    s->bound_hiz_gen = ctx->hiz_gen;
    s->bound_depth_view = (uint64_t)(uintptr_t)ctx->ext_depth_view;
}

static bool depth_format_has_stencil(int32_t vk_format) {
    /* VK_FORMAT_D16_UNORM_S8_UINT=128, VK_FORMAT_D24_UNORM_S8_UINT=129, VK_FORMAT_D32_SFLOAT_S8_UINT=130 */
    return vk_format == VK_FORMAT_D16_UNORM_S8_UINT ||
           vk_format == VK_FORMAT_D24_UNORM_S8_UINT ||
           vk_format == VK_FORMAT_D32_SFLOAT_S8_UINT;
}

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
    uint32_t section_count)
{
    if (!ctx || vk_cmd_buf_handle == 0ULL || vk_depth_image_handle == 0ULL || !view_proj_16) {
        return false;
    }
    if (section_count == 0u) {
        return false;
    }
    if (slot < 0 || (uint32_t)slot >= BOREALIUM_HIZ_RING_SIZE) return false;
    if (section_count > BOREALIUM_HIZ_MAX_SECTIONS) section_count = BOREALIUM_HIZ_MAX_SECTIONS;

    HiZRingSlot *s = &ctx->ring[slot];
    if (s->in_flight) return false;

    if (!ensure_hiz_pyramid(ctx, width, height)) return false;
    if (!ensure_ext_depth_view(ctx, vk_depth_image_handle, depth_vk_format)) return false;

    update_slot_descriptors(ctx, s);

    VkCommandBuffer cmd = (VkCommandBuffer)(uintptr_t)vk_cmd_buf_handle;

    /* 1. Barrier on RenderPearl depth image (stays in VK_IMAGE_LAYOUT_GENERAL) & Hi-Z image -> GENERAL. */
    VkImageMemoryBarrier barriers[2];
    memset(barriers, 0, sizeof(barriers));

    barriers[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barriers[0].srcAccessMask = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    barriers[0].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    barriers[0].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    barriers[0].newLayout = VK_IMAGE_LAYOUT_GENERAL;
    barriers[0].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barriers[0].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barriers[0].image = (VkImage)(uintptr_t)vk_depth_image_handle;
    barriers[0].subresourceRange.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT |
        (depth_format_has_stencil(depth_vk_format) ? VK_IMAGE_ASPECT_STENCIL_BIT : 0u);
    barriers[0].subresourceRange.baseMipLevel = 0u;
    barriers[0].subresourceRange.levelCount = 1u;
    barriers[0].subresourceRange.baseArrayLayer = 0u;
    barriers[0].subresourceRange.layerCount = 1u;

    barriers[1].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barriers[1].srcAccessMask = ctx->hiz_layout_initialized ? VK_ACCESS_SHADER_READ_BIT : 0u;
    barriers[1].dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    barriers[1].oldLayout = ctx->hiz_layout_initialized ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED;
    barriers[1].newLayout = VK_IMAGE_LAYOUT_GENERAL;
    barriers[1].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barriers[1].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barriers[1].image = ctx->hiz_image;
    barriers[1].subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    barriers[1].subresourceRange.baseMipLevel = 0u;
    barriers[1].subresourceRange.levelCount = ctx->mip_count;
    barriers[1].subresourceRange.baseArrayLayer = 0u;
    barriers[1].subresourceRange.layerCount = 1u;

    ctx->vkCmdPipelineBarrier(
        cmd,
        VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0u,
        0u, NULL,
        0u, NULL,
        2u, barriers);

    /* 2. Generate Hi-Z mip pyramid (mip 0 copy, mips 1..N-1 conservative downsample). */
    ctx->vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->ds_pipe);

    uint32_t prev_w = width;
    uint32_t prev_h = height;

    for (uint32_t m = 0; m < ctx->mip_count; ++m) {
        uint32_t dst_w = (m == 0u) ? width : mip_dim(prev_w, 1u);
        uint32_t dst_h = (m == 0u) ? height : mip_dim(prev_h, 1u);

        HiZDownsamplePush push;
        push.src_width = prev_w;
        push.src_height = prev_h;
        push.dst_width = dst_w;
        push.dst_height = dst_h;
        push.reverse_z = reverse_z ? 1u : 0u;
        push.copy_only = (m == 0u) ? 1u : 0u;

        ctx->vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->ds_pl,
                                     0u, 1u, &s->ds_sets[m], 0u, NULL);
        ctx->vkCmdPushConstants(cmd, ctx->ds_pl, VK_SHADER_STAGE_COMPUTE_BIT,
                                0u, (uint32_t)sizeof(push), &push);
        ctx->vkCmdDispatch(cmd, (dst_w + 7u) / 8u, (dst_h + 7u) / 8u, 1u);

        VkImageMemoryBarrier mip_barrier;
        memset(&mip_barrier, 0, sizeof(mip_barrier));
        mip_barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        mip_barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        mip_barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        mip_barrier.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        mip_barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        mip_barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        mip_barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        mip_barrier.image = ctx->hiz_image;
        mip_barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        mip_barrier.subresourceRange.baseMipLevel = m;
        mip_barrier.subresourceRange.levelCount = 1u;
        mip_barrier.subresourceRange.baseArrayLayer = 0u;
        mip_barrier.subresourceRange.layerCount = 1u;

        ctx->vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0u,
            0u, NULL,
            0u, NULL,
            1u, &mip_barrier);

        prev_w = dst_w;
        prev_h = dst_h;
    }

    ctx->hiz_layout_initialized = true;

    /* 3. Run Hi-Z section occlusion culler using subgroupBallot. */
    if (section_count > 0u) {
        HiZCullPush cpush;
        memcpy(cpush.view_proj, view_proj_16, sizeof(cpush.view_proj));
        cpush.cam_pos_expand[0] = cam_x;
        cpush.cam_pos_expand[1] = cam_y;
        cpush.cam_pos_expand[2] = cam_z;
        cpush.cam_pos_expand[3] = expand_margin;
        cpush.hiz_width = width;
        cpush.hiz_height = height;
        cpush.mip_count = ctx->mip_count;
        cpush.section_count = section_count;
        cpush.reverse_z = reverse_z ? 1u : 0u;
        cpush.depth_bias = depth_bias;
        cpush.near_plane = 0.05f;
        cpush.pad0 = 0u;

        ctx->vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->cull_pipe);
        ctx->vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ctx->cull_pl,
                                     0u, 1u, &s->cull_set, 0u, NULL);
        ctx->vkCmdPushConstants(cmd, ctx->cull_pl, VK_SHADER_STAGE_COMPUTE_BIT,
                                0u, (uint32_t)sizeof(cpush), &cpush);
        ctx->vkCmdDispatch(cmd, (section_count + 31u) / 32u, 1u, 1u);

        VkBufferMemoryBarrier vis_barrier;
        memset(&vis_barrier, 0, sizeof(vis_barrier));
        vis_barrier.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        vis_barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        vis_barrier.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        vis_barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        vis_barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        vis_barrier.buffer = s->vis_buf;
        vis_barrier.offset = 0;
        vis_barrier.size = ((VkDeviceSize)((section_count + 31u) / 32u)) * sizeof(uint32_t);

        ctx->vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_HOST_BIT,
            0u,
            0u, NULL,
            1u, &vis_barrier,
            0u, NULL);
    }

    s->section_count = section_count;
    return true;
}

bool borealium_hiz_signal_slot_fence(BorealiumHiZContext *ctx, uint64_t vk_queue_handle, int32_t slot) {
    if (!ctx || vk_queue_handle == 0ULL || slot < 0 || (uint32_t)slot >= BOREALIUM_HIZ_RING_SIZE) {
        return false;
    }
    HiZRingSlot *s = &ctx->ring[slot];
    if (s->in_flight) return false;

    if (ctx->vkResetFences(ctx->device, 1u, &s->fence) != VK_SUCCESS) {
        return false;
    }
    VkQueue queue = (VkQueue)(uintptr_t)vk_queue_handle;
    if (ctx->vkQueueSubmit(queue, 0u, NULL, s->fence) != VK_SUCCESS) {
        return false;
    }
    ctx->next_submit_seq++;
    s->submit_seq = ctx->next_submit_seq;
    s->in_flight = true;
    s->completed_unread = false;
    return true;
}

/* ============================================================================
 * Deterministic CPU reference matching hiz_downsample.comp & hiz_cull.comp
 * ============================================================================ */

static float clamp01(float v) {
    if (v < 0.0f) return 0.0f;
    if (v > 1.0f) return 1.0f;
    return v;
}

void borealium_hiz_downsample_cpu(
    const float *src,
    uint32_t src_w,
    uint32_t src_h,
    float *dst,
    uint32_t dst_w,
    uint32_t dst_h,
    uint32_t reverse_z)
{
    if (!src || !dst || src_w == 0u || src_h == 0u || dst_w == 0u || dst_h == 0u) return;

    const int32_t tap_x = ((src_w & 1u) != 0u && src_w > 1u) ? 3 : 2;
    const int32_t tap_y = ((src_h & 1u) != 0u && src_h > 1u) ? 3 : 2;
    const int32_t max_x = (int32_t)src_w - 1;
    const int32_t max_y = (int32_t)src_h - 1;

    for (uint32_t y = 0u; y < dst_h; ++y) {
        for (uint32_t x = 0u; x < dst_w; ++x) {
            int32_t bx = (int32_t)x * 2;
            int32_t by = (int32_t)y * 2;
            float acc = reverse_z ? 1.0f : 0.0f;

            for (int32_t dy = 0; dy < tap_y; ++dy) {
                int32_t sy = by + dy;
                if (sy < 0) sy = 0;
                if (sy > max_y) sy = max_y;
                for (int32_t dx = 0; dx < tap_x; ++dx) {
                    int32_t sx = bx + dx;
                    if (sx < 0) sx = 0;
                    if (sx > max_x) sx = max_x;
                    float d = clamp01(src[(uint32_t)sy * src_w + (uint32_t)sx]);
                    acc = reverse_z ? (d < acc ? d : acc) : (d > acc ? d : acc);
                }
            }
            dst[y * dst_w + x] = acc;
        }
    }
}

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
    uint32_t *out_vis_bitset)
{
    if (!mips || !mip_w || !mip_h || mip_count == 0u || !view_proj_16 || !cam_pos_3 || !aabbs || !out_vis_bitset) {
        return;
    }

    uint32_t word_count = (section_count + 31u) / 32u;
    memset(out_vis_bitset, 0, (size_t)word_count * sizeof(uint32_t));

    uint32_t hiz_w = mip_w[0];
    uint32_t hiz_h = mip_h[0];
    if (hiz_w == 0u || hiz_h == 0u) return;

    for (uint32_t idx = 0u; idx < section_count; ++idx) {
        float bmin_x = aabbs[idx].min_x - expand_margin;
        float bmin_y = aabbs[idx].min_y - expand_margin;
        float bmin_z = aabbs[idx].min_z - expand_margin;
        float bmax_x = aabbs[idx].max_x + expand_margin;
        float bmax_y = aabbs[idx].max_y + expand_margin;
        float bmax_z = aabbs[idx].max_z + expand_margin;

        bool visible = false;

        /* Guard 1: Camera inside expanded AABB -> visible. */
        if (cam_pos_3[0] >= bmin_x && cam_pos_3[0] <= bmax_x &&
            cam_pos_3[1] >= bmin_y && cam_pos_3[1] <= bmax_y &&
            cam_pos_3[2] >= bmin_z && cam_pos_3[2] <= bmax_z) {
            visible = true;
        } else {
            float ndc_min_x = 1e9f, ndc_min_y = 1e9f;
            float ndc_max_x = -1e9f, ndc_max_y = -1e9f;
            float min_z = 1e9f, max_z = -1e9f;
            bool near_guard = false;

            for (int c = 0; c < 8; ++c) {
                float px = (c & 1) ? bmax_x : bmin_x;
                float py = (c & 2) ? bmax_y : bmin_y;
                float pz = (c & 4) ? bmax_z : bmin_z;

                float cx = view_proj_16[0] * px + view_proj_16[4] * py + view_proj_16[8] * pz + view_proj_16[12];
                float cy = view_proj_16[1] * px + view_proj_16[5] * py + view_proj_16[9] * pz + view_proj_16[13];
                float cz = view_proj_16[2] * px + view_proj_16[6] * py + view_proj_16[10] * pz + view_proj_16[14];
                float cw = view_proj_16[3] * px + view_proj_16[7] * py + view_proj_16[11] * pz + view_proj_16[15];

                if (cw <= 1e-5f || (reverse_z ? (cz > cw) : (cz < 0.0f))) {
                    near_guard = true;
                    break;
                }

                float inv_w = 1.0f / cw;
                float nx = cx * inv_w;
                float ny = cy * inv_w;
                float nz = cz * inv_w;

                if (nx < ndc_min_x) ndc_min_x = nx;
                if (ny < ndc_min_y) ndc_min_y = ny;
                if (nx > ndc_max_x) ndc_max_x = nx;
                if (ny > ndc_max_y) ndc_max_y = ny;
                if (nz < min_z) min_z = nz;
                if (nz > max_z) max_z = nz;
            }

            if (near_guard) {
                visible = true;
            } else {
                float uv_min_x = clamp01(ndc_min_x * 0.5f + 0.5f);
                float uv_min_y = clamp01(ndc_min_y * 0.5f + 0.5f);
                float uv_max_x = clamp01(ndc_max_x * 0.5f + 0.5f);
                float uv_max_y = clamp01(ndc_max_y * 0.5f + 0.5f);

                if (uv_max_x <= 0.0f || uv_min_x >= 1.0f || uv_max_y <= 0.0f || uv_min_y >= 1.0f) {
                    visible = false;
                } else {
                    float rect_w = (uv_max_x - uv_min_x) * (float)hiz_w;
                    float rect_h = (uv_max_y - uv_min_y) * (float)hiz_h;
                    float max_dim = rect_w > rect_h ? rect_w : rect_h;
                    if (max_dim < 1.0f) max_dim = 1.0f;

                    int32_t mip = (int32_t)ceilf(log2f(max_dim));
                    if (mip < 0) mip = 0;
                    if ((uint32_t)mip >= mip_count) mip = (int32_t)mip_count - 1;

                    uint32_t mw = mip_w[mip];
                    uint32_t mh = mip_h[mip];
                    const float *mdata = mips[mip];

                    int32_t tx0 = (int32_t)floorf(uv_min_x * (float)mw);
                    int32_t ty0 = (int32_t)floorf(uv_min_y * (float)mh);
                    int32_t tx1 = (int32_t)floorf(uv_max_x * (float)mw);
                    int32_t ty1 = (int32_t)floorf(uv_max_y * (float)mh);

                    if (tx0 < 0) tx0 = 0;
                    if (tx0 >= (int32_t)mw) tx0 = (int32_t)mw - 1;
                    if (tx1 < 0) tx1 = 0;
                    if (tx1 >= (int32_t)mw) tx1 = (int32_t)mw - 1;
                    if (ty0 < 0) ty0 = 0;
                    if (ty0 >= (int32_t)mh) ty0 = (int32_t)mh - 1;
                    if (ty1 < 0) ty1 = 0;
                    if (ty1 >= (int32_t)mh) ty1 = (int32_t)mh - 1;

                    float d00 = mdata[(uint32_t)ty0 * mw + (uint32_t)tx0];
                    float d10 = mdata[(uint32_t)ty0 * mw + (uint32_t)tx1];
                    float d01 = mdata[(uint32_t)ty1 * mw + (uint32_t)tx0];
                    float d11 = mdata[(uint32_t)ty1 * mw + (uint32_t)tx1];

                    if (reverse_z) {
                        float m0 = d00 < d10 ? d00 : d10;
                        float m1 = d01 < d11 ? d01 : d11;
                        float hiz_min = m0 < m1 ? m0 : m1;
                        float box_closest = clamp01(max_z);
                        visible = (box_closest >= (hiz_min - depth_bias));
                    } else {
                        float m0 = d00 > d10 ? d00 : d10;
                        float m1 = d01 > d11 ? d01 : d11;
                        float hiz_max = m0 > m1 ? m0 : m1;
                        float box_closest = clamp01(min_z);
                        visible = (box_closest <= (hiz_max + depth_bias));
                    }
                }
            }
        }

        if (visible) {
            out_vis_bitset[idx >> 5u] |= (1u << (idx & 31u));
        }
    }
}

/* ============================================================================
 * JNI Bindings for org.aurora.borealium.vk.VulkanHiZNative
 * ============================================================================ */

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeCreate(
    JNIEnv *env, jclass cls,
    jlong vkInstance, jlong vkPhysicalDevice, jlong vkDevice,
    jlong pfnGetInstanceProcAddr, jlong pfnGetDeviceProcAddr)
{
    (void)env;
    (void)cls;
    BorealiumHiZContext *ctx = borealium_hiz_create(
        (uint64_t)vkInstance, (uint64_t)vkPhysicalDevice, (uint64_t)vkDevice,
        (uint64_t)pfnGetInstanceProcAddr, (uint64_t)pfnGetDeviceProcAddr);
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeDestroy(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    borealium_hiz_destroy((BorealiumHiZContext *)(uintptr_t)ctxPtr);
}

JNIEXPORT jlong JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativePollReady(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    int32_t slot = -1;
    uint32_t count = 0u;
    borealium_hiz_poll_ready((BorealiumHiZContext *)(uintptr_t)ctxPtr, &slot, &count);
    if (slot < 0) return -1L;
    return (((jlong)slot) << 32) | ((jlong)count & 0xFFFFFFFFL);
}

JNIEXPORT jint JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeAcquireWriteSlot(
    JNIEnv *env, jclass cls, jlong ctxPtr)
{
    (void)env;
    (void)cls;
    return (jint)borealium_hiz_acquire_write_slot((BorealiumHiZContext *)(uintptr_t)ctxPtr);
}

#define BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS 256u

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeUploadAabbs(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot, jfloatArray aabbs6, jint sectionCount)
{
    (void)cls;
    BorealiumHiZContext *ctx = (BorealiumHiZContext *)(uintptr_t)ctxPtr;
    BorealiumHiZAABB *dst = borealium_hiz_get_aabb_ptr(ctx, (int32_t)slot);
    if (!dst || !aabbs6 || sectionCount <= 0) return JNI_FALSE;

    uint32_t n = (uint32_t)sectionCount;
    if (n > BOREALIUM_HIZ_MAX_SECTIONS) n = BOREALIUM_HIZ_MAX_SECTIONS;

    jsize len = (*env)->GetArrayLength(env, aabbs6);
    if ((uint32_t)len < n * 6u) return JNI_FALSE;

    /* Copy strictly sectionCount * 6 floats in 6 KiB stack chunks via GetFloatArrayRegion
       instead of GetFloatArrayElements, which copies the entire 1.57 MiB backing array under ZGC. */
    float chunk[BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS * 6u];
    uint32_t offset = 0u;
    while (offset < n) {
        uint32_t batch = n - offset;
        if (batch > BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS) {
            batch = BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS;
        }
        (*env)->GetFloatArrayRegion(
            env, aabbs6, (jsize)(offset * 6u), (jsize)(batch * 6u), chunk);
        if ((*env)->ExceptionCheck(env)) {
            return JNI_FALSE;
        }
        for (uint32_t i = 0u; i < batch; ++i) {
            const float *s = chunk + i * 6u;
            BorealiumHiZAABB *d = &dst[offset + i];
            d->min_x = s[0];
            d->min_y = s[1];
            d->min_z = s[2];
            d->pad0  = 0.0f;
            d->max_x = s[3];
            d->max_y = s[4];
            d->max_z = s[5];
            d->pad1  = 0.0f;
        }
        offset += batch;
    }

    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeReadVisibility(
    JNIEnv *env, jclass cls, jlong ctxPtr, jint slot, jintArray outWords, jint wordCount)
{
    (void)cls;
    const BorealiumHiZContext *ctx = (const BorealiumHiZContext *)(uintptr_t)ctxPtr;
    const uint32_t *src = borealium_hiz_get_vis_ptr(ctx, (int32_t)slot);
    if (!src || !outWords || wordCount <= 0) return JNI_FALSE;

    uint32_t wc = (uint32_t)wordCount;
    if (wc > BOREALIUM_HIZ_VIS_WORDS) wc = BOREALIUM_HIZ_VIS_WORDS;

    (*env)->SetIntArrayRegion(env, outWords, 0, (jsize)wc, (const jint *)src);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeRecordCompute(
    JNIEnv *env, jclass cls,
    jlong ctxPtr, jlong vkCmdBuf, jlong vkDepthImage, jint depthVkFormat,
    jint width, jint height, jboolean reverseZ, jint slot,
    jfloatArray viewProj16, jfloat camX, jfloat camY, jfloat camZ,
    jfloat expandMargin, jfloat depthBias, jint sectionCount)
{
    (void)cls;
    BorealiumHiZContext *ctx = (BorealiumHiZContext *)(uintptr_t)ctxPtr;
    if (!ctx || !viewProj16 || (*env)->GetArrayLength(env, viewProj16) < 16) {
        return JNI_FALSE;
    }
    float vp[16];
    (*env)->GetFloatArrayRegion(env, viewProj16, 0, 16, vp);

    bool ok = borealium_hiz_record(
        ctx,
        (uint64_t)vkCmdBuf,
        (uint64_t)vkDepthImage,
        (int32_t)depthVkFormat,
        (uint32_t)width,
        (uint32_t)height,
        reverseZ ? 1u : 0u,
        (int32_t)slot,
        vp,
        (float)camX, (float)camY, (float)camZ,
        (float)expandMargin, (float)depthBias,
        (uint32_t)sectionCount);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeSignalSlotFence(
    JNIEnv *env, jclass cls, jlong ctxPtr, jlong vkQueue, jint slot)
{
    (void)env;
    (void)cls;
    BorealiumHiZContext *ctx = (BorealiumHiZContext *)(uintptr_t)ctxPtr;
    return borealium_hiz_signal_slot_fence(ctx, (uint64_t)vkQueue, (int32_t)slot) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeDownsampleCpu(
    JNIEnv *env, jclass cls,
    jfloatArray srcArr, jint srcW, jint srcH,
    jfloatArray dstArr, jint dstW, jint dstH,
    jboolean reverseZ)
{
    (void)cls;
    if (!srcArr || !dstArr || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return;

    jfloat *src = (*env)->GetFloatArrayElements(env, srcArr, NULL);
    jfloat *dst = (*env)->GetFloatArrayElements(env, dstArr, NULL);
    if (src && dst) {
        borealium_hiz_downsample_cpu(src, (uint32_t)srcW, (uint32_t)srcH,
                                     dst, (uint32_t)dstW, (uint32_t)dstH,
                                     reverseZ ? 1u : 0u);
    }
    if (src) (*env)->ReleaseFloatArrayElements(env, srcArr, src, JNI_ABORT);
    if (dst) (*env)->ReleaseFloatArrayElements(env, dstArr, dst, 0);
}

JNIEXPORT void JNICALL Java_org_aurora_borealium_vk_VulkanHiZNative_nativeEvalCpu(
    JNIEnv *env, jclass cls,
    jfloatArray depthMip0, jint width, jint height,
    jfloatArray viewProj16, jfloatArray camPos3,
    jfloat expandMargin, jfloat depthBias, jboolean reverseZ,
    jfloatArray aabbs6, jint sectionCount,
    jintArray outVisWords)
{
    (void)cls;
    if (!depthMip0 || !viewProj16 || !camPos3 || !aabbs6 || !outVisWords) return;
    if (width <= 0 || height <= 0 || sectionCount <= 0) return;

    uint32_t w = (uint32_t)width;
    uint32_t h = (uint32_t)height;
    uint32_t mips_cnt = calc_mip_count(w, h);
    uint32_t n = (uint32_t)sectionCount;
    if (n > BOREALIUM_HIZ_MAX_SECTIONS) n = BOREALIUM_HIZ_MAX_SECTIONS;

    float *mips[BOREALIUM_HIZ_MAX_MIPS];
    uint32_t mip_w[BOREALIUM_HIZ_MAX_MIPS];
    uint32_t mip_h[BOREALIUM_HIZ_MAX_MIPS];
    memset(mips, 0, sizeof(mips));

    mip_w[0] = w;
    mip_h[0] = h;
    mips[0] = (float *)malloc((size_t)w * (size_t)h * sizeof(float));
    if (!mips[0]) return;
    (*env)->GetFloatArrayRegion(env, depthMip0, 0, (jsize)(w * h), mips[0]);

    for (uint32_t m = 1u; m < mips_cnt; ++m) {
        mip_w[m] = mip_dim(mip_w[m - 1u], 1u);
        mip_h[m] = mip_dim(mip_h[m - 1u], 1u);
        mips[m] = (float *)malloc((size_t)mip_w[m] * (size_t)mip_h[m] * sizeof(float));
        if (!mips[m]) {
            for (uint32_t k = 0u; k < m; ++k) free(mips[k]);
            return;
        }
        borealium_hiz_downsample_cpu(
            mips[m - 1u], mip_w[m - 1u], mip_h[m - 1u],
            mips[m], mip_w[m], mip_h[m],
            reverseZ ? 1u : 0u);
    }

    float vp[16];
    float cam[3];
    (*env)->GetFloatArrayRegion(env, viewProj16, 0, 16, vp);
    (*env)->GetFloatArrayRegion(env, camPos3, 0, 3, cam);

    jsize aabbLen = (*env)->GetArrayLength(env, aabbs6);
    BorealiumHiZAABB *aabbs = (BorealiumHiZAABB *)malloc((size_t)n * sizeof(BorealiumHiZAABB));
    uint32_t word_count = (n + 31u) / 32u;
    uint32_t *vis = (uint32_t *)calloc((size_t)word_count, sizeof(uint32_t));

    if ((uint32_t)aabbLen >= n * 6u && aabbs && vis) {
        float chunk[BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS * 6u];
        uint32_t offset = 0u;
        bool read_ok = true;
        while (offset < n) {
            uint32_t batch = n - offset;
            if (batch > BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS) {
                batch = BOREALIUM_HIZ_UPLOAD_CHUNK_SECTIONS;
            }
            (*env)->GetFloatArrayRegion(
                env, aabbs6, (jsize)(offset * 6u), (jsize)(batch * 6u), chunk);
            if ((*env)->ExceptionCheck(env)) {
                read_ok = false;
                break;
            }
            for (uint32_t i = 0u; i < batch; ++i) {
                const float *s = chunk + i * 6u;
                BorealiumHiZAABB *d = &aabbs[offset + i];
                d->min_x = s[0];
                d->min_y = s[1];
                d->min_z = s[2];
                d->pad0  = 0.0f;
                d->max_x = s[3];
                d->max_y = s[4];
                d->max_z = s[5];
                d->pad1  = 0.0f;
            }
            offset += batch;
        }

        if (read_ok) {
            borealium_hiz_eval_cpu(
                (const float *const *)mips, mip_w, mip_h, mips_cnt,
                vp, cam, (float)expandMargin, (float)depthBias,
                reverseZ ? 1u : 0u, aabbs, n, vis);

            (*env)->SetIntArrayRegion(env, outVisWords, 0, (jsize)word_count, (const jint *)vis);
        }
    }

    free(aabbs);
    free(vis);
    for (uint32_t m = 0u; m < mips_cnt; ++m) {
        free(mips[m]);
    }
}
