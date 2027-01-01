#include "borealium_cmd_stream.h"

#include <limits.h>
#include <stdbool.h>
#include <stdalign.h>
#include <stddef.h>
#include <string.h>

#if defined(__GNUC__) || defined(__clang__)
#define BOREALIUM_NOINLINE __attribute__((noinline))
#else
#define BOREALIUM_NOINLINE
#endif

_Static_assert(sizeof(BorealiumVkMultiDrawInfoEXT) == 8u, "MultiDrawInfoEXT size");
_Static_assert(alignof(BorealiumVkMultiDrawInfoEXT) == 4u, "MultiDrawInfoEXT align");
_Static_assert(offsetof(BorealiumVkMultiDrawInfoEXT, firstVertex) == 0u, "firstVertex offset");
_Static_assert(offsetof(BorealiumVkMultiDrawInfoEXT, vertexCount) == 4u, "vertexCount offset");

_Static_assert(sizeof(BorealiumVkMultiDrawIndexedInfoEXT) == 12u, "MultiDrawIndexedInfoEXT size");
_Static_assert(alignof(BorealiumVkMultiDrawIndexedInfoEXT) == 4u, "MultiDrawIndexedInfoEXT align");
_Static_assert(offsetof(BorealiumVkMultiDrawIndexedInfoEXT, firstIndex) == 0u, "firstIndex offset");
_Static_assert(offsetof(BorealiumVkMultiDrawIndexedInfoEXT, indexCount) == 4u, "indexCount offset");
_Static_assert(offsetof(BorealiumVkMultiDrawIndexedInfoEXT, vertexOffset) == 8u, "vertexOffset offset");

static BOREALIUM_NOINLINE void dispatch_draw_multi_unaligned(
        void *cmd_buf,
        const BorealiumVkDispatchTable *dispatch,
        uint32_t draw_count,
        const uint8_t *payload,
        uint32_t instance_count,
        uint32_t first_instance) {
    BorealiumVkMultiDrawInfoEXT infos[BOREALIUM_CMD_MAX_MULTI_DRAWS];
    memcpy(infos, payload, (size_t) draw_count * sizeof(BorealiumVkMultiDrawInfoEXT));
    dispatch->cmd_draw_multi_ext(
            cmd_buf,
            draw_count,
            infos,
            instance_count,
            first_instance,
            (uint32_t) sizeof(BorealiumVkMultiDrawInfoEXT));
}

static BOREALIUM_NOINLINE void dispatch_draw_multi_indexed_unaligned(
        void *cmd_buf,
        const BorealiumVkDispatchTable *dispatch,
        uint32_t draw_count,
        const uint8_t *payload,
        uint32_t instance_count,
        uint32_t first_instance,
        const int32_t *p_vertex_offset) {
    BorealiumVkMultiDrawIndexedInfoEXT infos[BOREALIUM_CMD_MAX_MULTI_DRAWS];
    memcpy(infos, payload, (size_t) draw_count * sizeof(BorealiumVkMultiDrawIndexedInfoEXT));
    dispatch->cmd_draw_multi_indexed_ext(
            cmd_buf,
            draw_count,
            infos,
            instance_count,
            first_instance,
            (uint32_t) sizeof(BorealiumVkMultiDrawIndexedInfoEXT),
            p_vertex_offset);
}

static inline uint16_t read_u16(const uint8_t *p) {
    uint16_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

static inline uint32_t read_u32(const uint8_t *p) {
    uint32_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

static inline int32_t read_i32(const uint8_t *p) {
    int32_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

static inline uint64_t read_u64(const uint8_t *p) {
    uint64_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

static inline uint32_t align8_u32(uint32_t v) {
    return (v + 7u) & ~7u;
}

static inline bool is_buffer_descriptor_type(uint32_t desc_type) {
    return desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            || desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            || desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC
            || desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC;
}

static inline bool is_image_descriptor_type(uint32_t desc_type) {
    return desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_SAMPLER
            || desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
            || desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE
            || desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
}

static inline bool is_texel_buffer_descriptor_type(uint32_t desc_type) {
    return desc_type == BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
}

static int32_t validate_stream(
        const BorealiumVkDispatchTable *dispatch,
        const uint8_t *stream,
        uint32_t byte_len) {
    uint32_t off = 0u;
    int32_t cmd_count = 0;

    while (off < byte_len) {
        if ((byte_len - off) < 8u) {
            return BOREALIUM_CMD_ERR_BOUNDS;
        }
        const uint8_t *pkt = stream + off;
        const uint16_t opcode = read_u16(pkt + 0u);
        const uint16_t aux = read_u16(pkt + 2u);
        const uint32_t pkt_bytes = read_u32(pkt + 4u);

        if (aux != 0u) {
            return BOREALIUM_CMD_ERR_INVALID_PACKET;
        }
        if (pkt_bytes < 8u || (pkt_bytes & 7u) != 0u) {
            return BOREALIUM_CMD_ERR_ALIGNMENT;
        }
        if (pkt_bytes > (byte_len - off)) {
            return BOREALIUM_CMD_ERR_BOUNDS;
        }

        switch (opcode) {
            case BOREALIUM_CMD_BIND_PIPELINE:
                if (pkt_bytes != 24u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_bind_pipeline == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_BIND_DESCRIPTOR_SETS: {
                if (pkt_bytes < 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t set_count = read_u32(pkt + 16u);
                const uint32_t dyn_count = read_u32(pkt + 20u);
                if (set_count == 0u || set_count > BOREALIUM_CMD_MAX_DESCRIPTOR_SETS
                        || dyn_count > BOREALIUM_CMD_MAX_DYNAMIC_OFFSETS) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 32u + (set_count * 8u) + align8_u32(dyn_count * 4u);
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_bind_descriptor_sets == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_PUSH_CONSTANTS: {
                if (pkt_bytes < 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t offset = read_u32(pkt + 12u);
                const uint32_t size = read_u32(pkt + 16u);
                const uint32_t reserved = read_u32(pkt + 20u);
                if (reserved != 0u || (offset & 3u) != 0u || size < 4u || (size & 3u) != 0u
                        || size > BOREALIUM_CMD_MAX_PUSH_CONSTANTS_BYTES
                        || ((uint64_t) offset + (uint64_t) size) > 0xFFFFFFFFULL) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 32u + align8_u32(size);
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_push_constants == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_BIND_VERTEX_BUFFERS: {
                if (pkt_bytes < 16u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t binding_count = read_u32(pkt + 12u);
                if (binding_count == 0u || binding_count > BOREALIUM_CMD_MAX_VERTEX_BINDINGS) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 16u + (binding_count * 16u);
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_bind_vertex_buffers == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_BIND_INDEX_BUFFER:
                if (pkt_bytes != 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_bind_index_buffer == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_SET_VIEWPORT: {
                if (pkt_bytes < 16u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t vp_count = read_u32(pkt + 12u);
                if (vp_count == 0u || vp_count > BOREALIUM_CMD_MAX_VIEWPORTS) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 16u + (vp_count * (uint32_t) sizeof(BorealiumVkViewport));
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_set_viewport == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_SET_SCISSOR: {
                if (pkt_bytes < 16u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t sc_count = read_u32(pkt + 12u);
                if (sc_count == 0u || sc_count > BOREALIUM_CMD_MAX_SCISSORS) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 16u + (sc_count * (uint32_t) sizeof(BorealiumVkRect2D));
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_set_scissor == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_DRAW:
                if (pkt_bytes != 24u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_DRAW_INDEXED:
                if (pkt_bytes != 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_indexed == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_DRAW_INDIRECT:
                if (pkt_bytes != 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_indirect == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_DRAW_INDEXED_INDIRECT:
                if (pkt_bytes != 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_indexed_indirect == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_DRAW_INDEXED_INDIRECT_COUNT:
                if (pkt_bytes != 48u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_indexed_indirect_count == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;

            case BOREALIUM_CMD_PUSH_DESCRIPTOR_SET: {
                if (pkt_bytes < 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t write_count = read_u32(pkt + 16u);
                const uint32_t reserved = read_u32(pkt + 20u);
                if (reserved != 0u || write_count == 0u || write_count > BOREALIUM_CMD_MAX_PUSH_DESCRIPTORS) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 32u + (write_count * 32u);
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                for (uint32_t i = 0u; i < write_count; i++) {
                    const uint8_t *entry = pkt + 32u + (i * 32u);
                    const uint32_t desc_type = read_u32(entry + 4u);
                    if (is_texel_buffer_descriptor_type(desc_type)) {
                        const uint64_t view = read_u64(entry + 8u);
                        const uint64_t h1 = read_u64(entry + 16u);
                        const uint64_t extra = read_u64(entry + 24u);
                        if (view == 0ULL || h1 != 0ULL || extra != 0ULL) {
                            return BOREALIUM_CMD_ERR_INVALID_PACKET;
                        }
                    } else if (!is_buffer_descriptor_type(desc_type) && !is_image_descriptor_type(desc_type)) {
                        return BOREALIUM_CMD_ERR_INVALID_PACKET;
                    }
                }
                if (dispatch->cmd_push_descriptor_set == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_DRAW_MULTI_EXT: {
                if (pkt_bytes < 24u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t reserved = read_u32(pkt + 20u);
                if (reserved != 0u || draw_count == 0u || draw_count > BOREALIUM_CMD_MAX_MULTI_DRAWS) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 24u + (draw_count * (uint32_t) sizeof(BorealiumVkMultiDrawInfoEXT));
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_multi_ext == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT: {
                if (pkt_bytes < 32u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t has_vertex_offset = read_u32(pkt + 20u);
                const int32_t vertex_offset = read_i32(pkt + 24u);
                const uint32_t reserved = read_u32(pkt + 28u);
                if (reserved != 0u || draw_count == 0u || draw_count > BOREALIUM_CMD_MAX_MULTI_DRAWS
                        || has_vertex_offset > 1u
                        || (has_vertex_offset == 0u && vertex_offset != 0)) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 32u + align8_u32(draw_count * (uint32_t) sizeof(BorealiumVkMultiDrawIndexedInfoEXT));
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_multi_indexed_ext == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            case BOREALIUM_CMD_DRAW_INDEXED_BATCH: {
                if (pkt_bytes < 16u) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t reserved = read_u32(pkt + 12u);
                if (reserved != 0u || draw_count == 0u || draw_count > BOREALIUM_CMD_MAX_DRAW_INDEXED_BATCH) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                const uint32_t expected = 16u + align8_u32(
                        draw_count * (uint32_t) sizeof(BorealiumVkDrawIndexedIndirectCommand));
                if (pkt_bytes != expected) {
                    return BOREALIUM_CMD_ERR_INVALID_PACKET;
                }
                if (dispatch->cmd_draw_indexed == NULL) {
                    return BOREALIUM_CMD_ERR_NULL_DISPATCH;
                }
                break;
            }

            default:
                return BOREALIUM_CMD_ERR_UNKNOWN_OPCODE;
        }

        off += pkt_bytes;
        if (cmd_count == INT32_MAX) {
            return BOREALIUM_CMD_ERR_BOUNDS;
        }
        cmd_count++;
    }

    return cmd_count;
}

int32_t borealium_vk_cmd_stream_execute(
        void *cmd_buf,
        const BorealiumVkDispatchTable *dispatch,
        const uint8_t *stream,
        uint32_t byte_len) {
    if (cmd_buf == NULL || dispatch == NULL) {
        return BOREALIUM_CMD_ERR_NULL_ARG;
    }
    if (((uintptr_t) dispatch & 7u) != 0u) {
        return BOREALIUM_CMD_ERR_ALIGNMENT;
    }
    if (dispatch->abi_version != BOREALIUM_CMD_STREAM_ABI_VERSION) {
        return BOREALIUM_CMD_ERR_ABI_MISMATCH;
    }
    if (byte_len == 0u) {
        return 0;
    }
    if (stream == NULL) {
        return BOREALIUM_CMD_ERR_NULL_ARG;
    }
    if (((uintptr_t) stream & 7u) != 0u || (byte_len & 7u) != 0u) {
        return BOREALIUM_CMD_ERR_ALIGNMENT;
    }
    if (byte_len > BOREALIUM_CMD_STREAM_MAX_BYTES) {
        return BOREALIUM_CMD_ERR_BOUNDS;
    }

    /* Pass 1: atomic full-stream validation before issuing any Vulkan call. */
    const int32_t validated_count = validate_stream(dispatch, stream, byte_len);
    if (validated_count <= 0) {
        return validated_count;
    }

    /* Pass 2: tight typed dispatch loop (strict-aliasing & ARM64-alignment safe). */
    uint32_t off = 0u;
    while (off < byte_len) {
        const uint8_t *pkt = stream + off;
        const uint16_t opcode = read_u16(pkt + 0u);
        const uint32_t pkt_bytes = read_u32(pkt + 4u);

        switch (opcode) {
            case BOREALIUM_CMD_BIND_PIPELINE: {
                const uint32_t bind_point = read_u32(pkt + 8u);
                const uint64_t pipeline = read_u64(pkt + 16u);
                dispatch->cmd_bind_pipeline(cmd_buf, bind_point, pipeline);
                break;
            }

            case BOREALIUM_CMD_BIND_DESCRIPTOR_SETS: {
                const uint32_t bind_point = read_u32(pkt + 8u);
                const uint32_t first_set = read_u32(pkt + 12u);
                const uint32_t set_count = read_u32(pkt + 16u);
                const uint32_t dyn_count = read_u32(pkt + 20u);
                const uint64_t layout = read_u64(pkt + 24u);

                uint64_t sets[BOREALIUM_CMD_MAX_DESCRIPTOR_SETS];
                uint32_t dyn_offsets[BOREALIUM_CMD_MAX_DYNAMIC_OFFSETS];
                memcpy(sets, pkt + 32u, (size_t) set_count * sizeof(uint64_t));
                const uint32_t *dyn_ptr = NULL;
                if (dyn_count > 0u) {
                    memcpy(dyn_offsets, pkt + 32u + (set_count * 8u), (size_t) dyn_count * sizeof(uint32_t));
                    dyn_ptr = dyn_offsets;
                }
                dispatch->cmd_bind_descriptor_sets(
                        cmd_buf, bind_point, layout, first_set, set_count, sets, dyn_count, dyn_ptr);
                break;
            }

            case BOREALIUM_CMD_PUSH_CONSTANTS: {
                const uint32_t stage_flags = read_u32(pkt + 8u);
                const uint32_t offset = read_u32(pkt + 12u);
                const uint32_t size = read_u32(pkt + 16u);
                const uint64_t layout = read_u64(pkt + 24u);
                /* pkt + 32 is guaranteed 8-byte aligned; pass directly without redundant stack copy. */
                dispatch->cmd_push_constants(cmd_buf, layout, stage_flags, offset, size, pkt + 32u);
                break;
            }

            case BOREALIUM_CMD_BIND_VERTEX_BUFFERS: {
                const uint32_t first_binding = read_u32(pkt + 8u);
                const uint32_t binding_count = read_u32(pkt + 12u);

                uint64_t buffers[BOREALIUM_CMD_MAX_VERTEX_BINDINGS];
                uint64_t offsets[BOREALIUM_CMD_MAX_VERTEX_BINDINGS];
                memcpy(buffers, pkt + 16u, (size_t) binding_count * sizeof(uint64_t));
                memcpy(offsets, pkt + 16u + (binding_count * 8u), (size_t) binding_count * sizeof(uint64_t));
                dispatch->cmd_bind_vertex_buffers(cmd_buf, first_binding, binding_count, buffers, offsets);
                break;
            }

            case BOREALIUM_CMD_BIND_INDEX_BUFFER: {
                const uint32_t index_type = read_u32(pkt + 8u);
                const uint64_t buffer = read_u64(pkt + 16u);
                const uint64_t offset = read_u64(pkt + 24u);
                dispatch->cmd_bind_index_buffer(cmd_buf, buffer, offset, index_type);
                break;
            }

            case BOREALIUM_CMD_SET_VIEWPORT: {
                const uint32_t first_vp = read_u32(pkt + 8u);
                const uint32_t vp_count = read_u32(pkt + 12u);

                BorealiumVkViewport viewports[BOREALIUM_CMD_MAX_VIEWPORTS];
                memcpy(viewports, pkt + 16u, (size_t) vp_count * sizeof(BorealiumVkViewport));
                dispatch->cmd_set_viewport(cmd_buf, first_vp, vp_count, viewports);
                break;
            }

            case BOREALIUM_CMD_SET_SCISSOR: {
                const uint32_t first_sc = read_u32(pkt + 8u);
                const uint32_t sc_count = read_u32(pkt + 12u);

                BorealiumVkRect2D scissors[BOREALIUM_CMD_MAX_SCISSORS];
                memcpy(scissors, pkt + 16u, (size_t) sc_count * sizeof(BorealiumVkRect2D));
                dispatch->cmd_set_scissor(cmd_buf, first_sc, sc_count, scissors);
                break;
            }

            case BOREALIUM_CMD_DRAW: {
                const uint32_t vertex_count = read_u32(pkt + 8u);
                const uint32_t instance_count = read_u32(pkt + 12u);
                const uint32_t first_vertex = read_u32(pkt + 16u);
                const uint32_t first_instance = read_u32(pkt + 20u);
                dispatch->cmd_draw(cmd_buf, vertex_count, instance_count, first_vertex, first_instance);
                break;
            }

            case BOREALIUM_CMD_DRAW_INDEXED: {
                const uint32_t index_count = read_u32(pkt + 8u);
                const uint32_t instance_count = read_u32(pkt + 12u);
                const uint32_t first_index = read_u32(pkt + 16u);
                const int32_t vertex_offset = read_i32(pkt + 20u);
                const uint32_t first_instance = read_u32(pkt + 24u);
                dispatch->cmd_draw_indexed(
                        cmd_buf, index_count, instance_count, first_index, vertex_offset, first_instance);
                break;
            }

            case BOREALIUM_CMD_DRAW_INDIRECT: {
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t stride = read_u32(pkt + 12u);
                const uint64_t buffer = read_u64(pkt + 16u);
                const uint64_t offset = read_u64(pkt + 24u);
                dispatch->cmd_draw_indirect(cmd_buf, buffer, offset, draw_count, stride);
                break;
            }

            case BOREALIUM_CMD_DRAW_INDEXED_INDIRECT: {
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t stride = read_u32(pkt + 12u);
                const uint64_t buffer = read_u64(pkt + 16u);
                const uint64_t offset = read_u64(pkt + 24u);
                dispatch->cmd_draw_indexed_indirect(cmd_buf, buffer, offset, draw_count, stride);
                break;
            }

            case BOREALIUM_CMD_DRAW_INDEXED_INDIRECT_COUNT: {
                const uint32_t max_draw_count = read_u32(pkt + 8u);
                const uint32_t stride = read_u32(pkt + 12u);
                const uint64_t buffer = read_u64(pkt + 16u);
                const uint64_t offset = read_u64(pkt + 24u);
                const uint64_t count_buffer = read_u64(pkt + 32u);
                const uint64_t count_offset = read_u64(pkt + 40u);
                dispatch->cmd_draw_indexed_indirect_count(
                        cmd_buf, buffer, offset, count_buffer, count_offset, max_draw_count, stride);
                break;
            }

            case BOREALIUM_CMD_PUSH_DESCRIPTOR_SET: {
                const uint32_t bind_point = read_u32(pkt + 8u);
                const uint32_t set = read_u32(pkt + 12u);
                const uint32_t write_count = read_u32(pkt + 16u);
                const uint64_t layout = read_u64(pkt + 24u);

                BorealiumVkWriteDescriptorSet writes[BOREALIUM_CMD_MAX_PUSH_DESCRIPTORS];
                BorealiumVkDescriptorBufferInfo buf_infos[BOREALIUM_CMD_MAX_PUSH_DESCRIPTORS];
                BorealiumVkDescriptorImageInfo img_infos[BOREALIUM_CMD_MAX_PUSH_DESCRIPTORS];
                uint64_t texel_views[BOREALIUM_CMD_MAX_PUSH_DESCRIPTORS];

                for (uint32_t i = 0u; i < write_count; i++) {
                    const uint8_t *entry = pkt + 32u + (i * 32u);
                    const uint32_t dst_binding = read_u32(entry + 0u);
                    const uint32_t desc_type = read_u32(entry + 4u);
                    const uint64_t h0 = read_u64(entry + 8u);
                    const uint64_t h1 = read_u64(entry + 16u);
                    const uint64_t extra = read_u64(entry + 24u);

                    writes[i].sType = BOREALIUM_VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                    writes[i]._pad0 = 0u;
                    writes[i].pNext = NULL;
                    writes[i].dstSet = 0ULL;
                    writes[i].dstBinding = dst_binding;
                    writes[i].dstArrayElement = 0u;
                    writes[i].descriptorCount = 1u;
                    writes[i].descriptorType = desc_type;

                    if (is_buffer_descriptor_type(desc_type)) {
                        buf_infos[i].buffer = h0;
                        buf_infos[i].offset = h1;
                        buf_infos[i].range = extra;
                        writes[i].pBufferInfo = &buf_infos[i];
                        writes[i].pImageInfo = NULL;
                        writes[i].pTexelBufferView = NULL;
                    } else if (is_texel_buffer_descriptor_type(desc_type)) {
                        texel_views[i] = h0;
                        writes[i].pTexelBufferView = &texel_views[i];
                        writes[i].pBufferInfo = NULL;
                        writes[i].pImageInfo = NULL;
                    } else {
                        img_infos[i].sampler = h0;
                        img_infos[i].imageView = h1;
                        img_infos[i].imageLayout = (uint32_t) extra;
                        img_infos[i]._pad = 0u;
                        writes[i].pImageInfo = &img_infos[i];
                        writes[i].pBufferInfo = NULL;
                        writes[i].pTexelBufferView = NULL;
                    }
                }
                dispatch->cmd_push_descriptor_set(cmd_buf, bind_point, layout, set, write_count, writes);
                break;
            }

            case BOREALIUM_CMD_DRAW_MULTI_EXT: {
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t instance_count = read_u32(pkt + 12u);
                const uint32_t first_instance = read_u32(pkt + 16u);
                const uint8_t *payload = pkt + 24u;

                /* Stream and pkt are 8-byte aligned so pkt + 24 is >= 4-byte aligned for zero-copy dispatch. */
                if ((((uintptr_t) payload) & (alignof(BorealiumVkMultiDrawInfoEXT) - 1u)) == 0u) {
                    dispatch->cmd_draw_multi_ext(
                            cmd_buf,
                            draw_count,
                            (const BorealiumVkMultiDrawInfoEXT *) (const void *) payload,
                            instance_count,
                            first_instance,
                            (uint32_t) sizeof(BorealiumVkMultiDrawInfoEXT));
                } else {
                    dispatch_draw_multi_unaligned(
                            cmd_buf, dispatch, draw_count, payload, instance_count, first_instance);
                }
                break;
            }

            case BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT: {
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint32_t instance_count = read_u32(pkt + 12u);
                const uint32_t first_instance = read_u32(pkt + 16u);
                const uint32_t has_vertex_offset = read_u32(pkt + 20u);
                const int32_t vertex_offset = read_i32(pkt + 24u);
                const uint8_t *payload = pkt + 32u;
                const int32_t *p_vo = has_vertex_offset != 0u ? &vertex_offset : NULL;

                /* Stream and pkt are 8-byte aligned so pkt + 32 is >= 4-byte aligned for zero-copy dispatch. */
                if ((((uintptr_t) payload) & (alignof(BorealiumVkMultiDrawIndexedInfoEXT) - 1u)) == 0u) {
                    dispatch->cmd_draw_multi_indexed_ext(
                            cmd_buf,
                            draw_count,
                            (const BorealiumVkMultiDrawIndexedInfoEXT *) (const void *) payload,
                            instance_count,
                            first_instance,
                            (uint32_t) sizeof(BorealiumVkMultiDrawIndexedInfoEXT),
                            p_vo);
                } else {
                    dispatch_draw_multi_indexed_unaligned(
                            cmd_buf, dispatch, draw_count, payload, instance_count, first_instance, p_vo);
                }
                break;
            }

            case BOREALIUM_CMD_DRAW_INDEXED_BATCH: {
                const uint32_t draw_count = read_u32(pkt + 8u);
                const uint8_t *cur = pkt + 16u;
                BorealiumPFN_vkCmdDrawIndexed fn = dispatch->cmd_draw_indexed;
                for (uint32_t i = 0u; i < draw_count; i++) {
                    const uint32_t index_count = read_u32(cur + 0u);
                    const uint32_t instance_count = read_u32(cur + 4u);
                    const uint32_t first_index = read_u32(cur + 8u);
                    const int32_t vertex_offset = read_i32(cur + 12u);
                    const uint32_t first_instance = read_u32(cur + 16u);
                    fn(cmd_buf, index_count, instance_count, first_index, vertex_offset, first_instance);
                    cur += 20u;
                }
                break;
            }

            default:
                /* Unreachable after Pass 1 validation. */
                return BOREALIUM_CMD_ERR_UNKNOWN_OPCODE;
        }

        off += pkt_bytes;
    }

    return validated_count;
}
