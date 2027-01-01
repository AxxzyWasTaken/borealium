#ifndef BOREALIUM_CMD_STREAM_H
#define BOREALIUM_CMD_STREAM_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#define BOREALIUM_STATIC_ASSERT(cond, msg) static_assert(cond, msg)
#else
#define BOREALIUM_STATIC_ASSERT(cond, msg) _Static_assert(cond, msg)
#endif

#define BOREALIUM_CMD_STREAM_ABI_VERSION 2u

/* Stream & packet safety limits (all packets are 8-byte aligned multiples of 8 bytes). */
#define BOREALIUM_CMD_STREAM_MAX_BYTES           (4u * 1024u * 1024u)
#define BOREALIUM_CMD_MAX_DESCRIPTOR_SETS        16u
#define BOREALIUM_CMD_MAX_DYNAMIC_OFFSETS        32u
#define BOREALIUM_CMD_MAX_PUSH_CONSTANTS_BYTES   256u
#define BOREALIUM_CMD_MAX_VERTEX_BINDINGS        16u
#define BOREALIUM_CMD_MAX_VIEWPORTS              16u
#define BOREALIUM_CMD_MAX_SCISSORS               16u
#define BOREALIUM_CMD_MAX_PUSH_DESCRIPTORS       32u
#define BOREALIUM_CMD_MAX_MULTI_DRAWS            256u
#define BOREALIUM_CMD_MAX_DRAW_INDEXED_BATCH     256u

/* Vulkan descriptor type constants (matches vulkan_core.h VkDescriptorType). */
#define BOREALIUM_VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET 35u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_SAMPLER                 0u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER  1u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE           2u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_IMAGE           3u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER    4u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER          6u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_BUFFER          7u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC  8u
#define BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC  9u

/* Command stream opcodes (1..16). */
enum BorealiumCmdOpcode {
    BOREALIUM_CMD_BIND_PIPELINE               = 1,
    BOREALIUM_CMD_BIND_DESCRIPTOR_SETS        = 2,
    BOREALIUM_CMD_PUSH_CONSTANTS              = 3,
    BOREALIUM_CMD_BIND_VERTEX_BUFFERS         = 4,
    BOREALIUM_CMD_BIND_INDEX_BUFFER           = 5,
    BOREALIUM_CMD_SET_VIEWPORT                = 6,
    BOREALIUM_CMD_SET_SCISSOR                 = 7,
    BOREALIUM_CMD_DRAW                        = 8,
    BOREALIUM_CMD_DRAW_INDEXED                = 9,
    BOREALIUM_CMD_DRAW_INDIRECT               = 10,
    BOREALIUM_CMD_DRAW_INDEXED_INDIRECT       = 11,
    BOREALIUM_CMD_DRAW_INDEXED_INDIRECT_COUNT = 12,
    BOREALIUM_CMD_PUSH_DESCRIPTOR_SET         = 13,
    BOREALIUM_CMD_DRAW_MULTI_EXT              = 14,
    BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT      = 15,
    BOREALIUM_CMD_DRAW_INDEXED_BATCH          = 16
};

/* Return codes: >= 0 is number of commands executed; < 0 is a validation error (zero commands dispatched). */
enum BorealiumCmdStreamError {
    BOREALIUM_CMD_ERR_NULL_ARG       = -1,
    BOREALIUM_CMD_ERR_ABI_MISMATCH   = -2,
    BOREALIUM_CMD_ERR_ALIGNMENT      = -3,
    BOREALIUM_CMD_ERR_BOUNDS         = -4,
    BOREALIUM_CMD_ERR_UNKNOWN_OPCODE = -5,
    BOREALIUM_CMD_ERR_INVALID_PACKET = -6,
    BOREALIUM_CMD_ERR_NULL_DISPATCH  = -7
};

/* ABI-exact Vulkan VkViewport (24 bytes). */
typedef struct {
    float x;
    float y;
    float width;
    float height;
    float minDepth;
    float maxDepth;
} BorealiumVkViewport;

/* ABI-exact Vulkan VkOffset2D / VkExtent2D / VkRect2D (16 bytes). */
typedef struct {
    int32_t  x;
    int32_t  y;
    uint32_t width;
    uint32_t height;
} BorealiumVkRect2D;

/* ABI-exact Vulkan VkDescriptorBufferInfo (24 bytes). */
typedef struct {
    uint64_t buffer;
    uint64_t offset;
    uint64_t range;
} BorealiumVkDescriptorBufferInfo;

/* ABI-exact Vulkan VkDescriptorImageInfo (24 bytes on LP64). */
typedef struct {
    uint64_t sampler;
    uint64_t imageView;
    uint32_t imageLayout;
    uint32_t _pad;
} BorealiumVkDescriptorImageInfo;

/* ABI-exact Vulkan VkWriteDescriptorSet (64 bytes on LP64). */
typedef struct {
    uint32_t sType;
    uint32_t _pad0;
    const void *pNext;
    uint64_t dstSet;
    uint32_t dstBinding;
    uint32_t dstArrayElement;
    uint32_t descriptorCount;
    uint32_t descriptorType;
    const BorealiumVkDescriptorImageInfo *pImageInfo;
    const BorealiumVkDescriptorBufferInfo *pBufferInfo;
    const uint64_t *pTexelBufferView;
} BorealiumVkWriteDescriptorSet;

/* ABI-exact Vulkan VkMultiDrawInfoEXT (8 bytes). */
typedef struct {
    uint32_t firstVertex;
    uint32_t vertexCount;
} BorealiumVkMultiDrawInfoEXT;

/* ABI-exact Vulkan VkMultiDrawIndexedInfoEXT (12 bytes). */
typedef struct {
    uint32_t firstIndex;
    uint32_t indexCount;
    int32_t  vertexOffset;
} BorealiumVkMultiDrawIndexedInfoEXT;

/* ABI-exact Vulkan VkDrawIndexedIndirectCommand (20 bytes). */
typedef struct {
    uint32_t indexCount;
    uint32_t instanceCount;
    uint32_t firstIndex;
    int32_t  vertexOffset;
    uint32_t firstInstance;
} BorealiumVkDrawIndexedIndirectCommand;

/* Vulkan C-ABI function pointers (LP64 Linux). */
typedef void (*BorealiumPFN_vkCmdBindPipeline)(
        void *commandBuffer, uint32_t pipelineBindPoint, uint64_t pipeline);

typedef void (*BorealiumPFN_vkCmdBindDescriptorSets)(
        void *commandBuffer, uint32_t pipelineBindPoint, uint64_t layout,
        uint32_t firstSet, uint32_t descriptorSetCount, const uint64_t *pDescriptorSets,
        uint32_t dynamicOffsetCount, const uint32_t *pDynamicOffsets);

typedef void (*BorealiumPFN_vkCmdPushConstants)(
        void *commandBuffer, uint64_t layout, uint32_t stageFlags,
        uint32_t offset, uint32_t size, const void *pValues);

typedef void (*BorealiumPFN_vkCmdBindVertexBuffers)(
        void *commandBuffer, uint32_t firstBinding, uint32_t bindingCount,
        const uint64_t *pBuffers, const uint64_t *pOffsets);

typedef void (*BorealiumPFN_vkCmdBindIndexBuffer)(
        void *commandBuffer, uint64_t buffer, uint64_t offset, uint32_t indexType);

typedef void (*BorealiumPFN_vkCmdSetViewport)(
        void *commandBuffer, uint32_t firstViewport, uint32_t viewportCount,
        const BorealiumVkViewport *pViewports);

typedef void (*BorealiumPFN_vkCmdSetScissor)(
        void *commandBuffer, uint32_t firstScissor, uint32_t scissorCount,
        const BorealiumVkRect2D *pScissors);

typedef void (*BorealiumPFN_vkCmdDraw)(
        void *commandBuffer, uint32_t vertexCount, uint32_t instanceCount,
        uint32_t firstVertex, uint32_t firstInstance);

typedef void (*BorealiumPFN_vkCmdDrawIndexed)(
        void *commandBuffer, uint32_t indexCount, uint32_t instanceCount,
        uint32_t firstIndex, int32_t vertexOffset, uint32_t firstInstance);

typedef void (*BorealiumPFN_vkCmdDrawIndirect)(
        void *commandBuffer, uint64_t buffer, uint64_t offset,
        uint32_t drawCount, uint32_t stride);

typedef void (*BorealiumPFN_vkCmdDrawIndexedIndirect)(
        void *commandBuffer, uint64_t buffer, uint64_t offset,
        uint32_t drawCount, uint32_t stride);

typedef void (*BorealiumPFN_vkCmdDrawIndexedIndirectCount)(
        void *commandBuffer, uint64_t buffer, uint64_t offset,
        uint64_t countBuffer, uint64_t countBufferOffset,
        uint32_t maxDrawCount, uint32_t stride);

typedef void (*BorealiumPFN_vkCmdPushDescriptorSet)(
        void *commandBuffer, uint32_t pipelineBindPoint, uint64_t layout,
        uint32_t set, uint32_t descriptorWriteCount,
        const BorealiumVkWriteDescriptorSet *pDescriptorWrites);

typedef void (*BorealiumPFN_vkCmdDrawMultiEXT)(
        void *commandBuffer, uint32_t drawCount,
        const BorealiumVkMultiDrawInfoEXT *pVertexInfo,
        uint32_t instanceCount, uint32_t firstInstance, uint32_t stride);

typedef void (*BorealiumPFN_vkCmdDrawMultiIndexedEXT)(
        void *commandBuffer, uint32_t drawCount,
        const BorealiumVkMultiDrawIndexedInfoEXT *pIndexInfo,
        uint32_t instanceCount, uint32_t firstInstance, uint32_t stride,
        const int32_t *pVertexOffset);

/*
 * Off-heap Vulkan command dispatch table (128 bytes on 64-bit platforms).
 * Populated once per logical device from LWJGL VKCapabilitiesDevice.
 */
typedef struct {
    uint32_t                                   abi_version;
    uint32_t                                   reserved;
    BorealiumPFN_vkCmdBindPipeline             cmd_bind_pipeline;
    BorealiumPFN_vkCmdBindDescriptorSets       cmd_bind_descriptor_sets;
    BorealiumPFN_vkCmdPushConstants            cmd_push_constants;
    BorealiumPFN_vkCmdBindVertexBuffers        cmd_bind_vertex_buffers;
    BorealiumPFN_vkCmdBindIndexBuffer          cmd_bind_index_buffer;
    BorealiumPFN_vkCmdSetViewport              cmd_set_viewport;
    BorealiumPFN_vkCmdSetScissor               cmd_set_scissor;
    BorealiumPFN_vkCmdDraw                     cmd_draw;
    BorealiumPFN_vkCmdDrawIndexed              cmd_draw_indexed;
    BorealiumPFN_vkCmdDrawIndirect             cmd_draw_indirect;
    BorealiumPFN_vkCmdDrawIndexedIndirect      cmd_draw_indexed_indirect;
    BorealiumPFN_vkCmdDrawIndexedIndirectCount cmd_draw_indexed_indirect_count;
    BorealiumPFN_vkCmdPushDescriptorSet        cmd_push_descriptor_set;
    BorealiumPFN_vkCmdDrawMultiEXT             cmd_draw_multi_ext;
    BorealiumPFN_vkCmdDrawMultiIndexedEXT      cmd_draw_multi_indexed_ext;
} BorealiumVkDispatchTable;

BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkViewport) == 24u, "BorealiumVkViewport must be 24 bytes");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkRect2D) == 16u, "BorealiumVkRect2D must be 16 bytes");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkDescriptorBufferInfo) == 24u, "BorealiumVkDescriptorBufferInfo must be 24 bytes");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkDescriptorImageInfo) == 24u, "BorealiumVkDescriptorImageInfo must be 24 bytes");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkWriteDescriptorSet) == 64u, "BorealiumVkWriteDescriptorSet must be 64 bytes");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, pNext) == 8u, "VkWriteDescriptorSet.pNext offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, dstSet) == 16u, "VkWriteDescriptorSet.dstSet offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, dstBinding) == 24u, "VkWriteDescriptorSet.dstBinding offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, descriptorType) == 36u, "VkWriteDescriptorSet.descriptorType offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, pImageInfo) == 40u, "VkWriteDescriptorSet.pImageInfo offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, pBufferInfo) == 48u, "VkWriteDescriptorSet.pBufferInfo offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkWriteDescriptorSet, pTexelBufferView) == 56u, "VkWriteDescriptorSet.pTexelBufferView offset mismatch");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkMultiDrawInfoEXT) == 8u, "BorealiumVkMultiDrawInfoEXT must be 8 bytes");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkMultiDrawIndexedInfoEXT) == 12u, "BorealiumVkMultiDrawIndexedInfoEXT must be 12 bytes");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkDrawIndexedIndirectCommand) == 20u, "BorealiumVkDrawIndexedIndirectCommand must be 20 bytes");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDrawIndexedIndirectCommand, indexCount) == 0u, "indexCount offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDrawIndexedIndirectCommand, instanceCount) == 4u, "instanceCount offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDrawIndexedIndirectCommand, firstIndex) == 8u, "firstIndex offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDrawIndexedIndirectCommand, vertexOffset) == 12u, "vertexOffset offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDrawIndexedIndirectCommand, firstInstance) == 16u, "firstInstance offset mismatch");
BOREALIUM_STATIC_ASSERT(sizeof(void *) == 8u, "Borealium command stream requires 64-bit pointers");
BOREALIUM_STATIC_ASSERT(sizeof(BorealiumVkDispatchTable) == 128u, "BorealiumVkDispatchTable must be 128 bytes");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDispatchTable, cmd_bind_pipeline) == 8u, "dispatch offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDispatchTable, cmd_draw_indexed_indirect_count) == 96u, "dispatch offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDispatchTable, cmd_push_descriptor_set) == 104u, "dispatch offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDispatchTable, cmd_draw_multi_ext) == 112u, "dispatch offset mismatch");
BOREALIUM_STATIC_ASSERT(offsetof(BorealiumVkDispatchTable, cmd_draw_multi_indexed_ext) == 120u, "dispatch offset mismatch");

/*
 * Two-pass atomic command-stream decoder & dispatcher.
 *
 * Pass 1 validates every packet's alignment, bounds, opcode, payload length, and required
 * dispatch function pointer before issuing any Vulkan call. If any packet fails validation,
 * zero Vulkan calls are emitted and a negative BorealiumCmdStreamError is returned.
 *
 * Pass 2 decodes and dispatches every command in exact stream order and returns the number
 * of executed commands (>= 0).
 */
__attribute__((visibility("default")))
int32_t borealium_vk_cmd_stream_execute(
        void *cmd_buf,
        const BorealiumVkDispatchTable *dispatch,
        const uint8_t *stream,
        uint32_t byte_len);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_CMD_STREAM_H */
