#include "borealium_cmd_stream.h"

#include <assert.h>
#include <math.h>
#include <stdalign.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    int opcodes[2048];
    int count;
    void *last_cb;
    uint32_t last_bind_point;
    uint64_t last_pipeline;
    uint64_t last_layout;
    uint32_t last_first_set;
    uint32_t last_set_count;
    uint64_t last_sets[16];
    uint32_t last_dyn_count;
    uint32_t last_dyn_offsets[32];
    uint32_t last_push_stages;
    uint32_t last_push_offset;
    uint32_t last_push_size;
    uint8_t  last_push_bytes[256];
    uint32_t last_first_vb;
    uint32_t last_vb_count;
    uint64_t last_vbs[16];
    uint64_t last_vb_offsets[16];
    uint64_t last_ib;
    uint64_t last_ib_offset;
    uint32_t last_ib_type;
    BorealiumVkViewport last_vp;
    BorealiumVkRect2D   last_sc;
    uint32_t last_draw[4];
    uint32_t last_draw_idx[4];
    int32_t  last_vertex_offset;
    uint64_t last_ind_buf;
    uint64_t last_ind_off;
    uint32_t last_ind_count;
    uint32_t last_ind_stride;
    uint64_t last_cnt_buf;
    uint64_t last_cnt_off;

    /* Push descriptor state */
    uint32_t last_push_desc_bp;
    uint64_t last_push_desc_layout;
    uint32_t last_push_desc_set;
    uint32_t last_push_desc_count;
    uint32_t last_push_desc_bindings[32];
    uint32_t last_push_desc_types[32];
    BorealiumVkDescriptorBufferInfo last_push_desc_bufs[32];
    BorealiumVkDescriptorImageInfo  last_push_desc_imgs[32];
    uint64_t last_push_desc_texels[32];
    uint32_t total_push_desc_calls;

    /* Multi-draw state */
    const void *last_multi_ptr;
    uint32_t last_multi_count;
    uint32_t last_multi_inst;
    uint32_t last_multi_first_inst;
    uint32_t last_multi_stride;
    BorealiumVkMultiDrawInfoEXT last_multi_infos[16];

    const void *last_multi_idx_ptr;
    uint32_t last_multi_idx_count;
    uint32_t last_multi_idx_inst;
    uint32_t last_multi_idx_first_inst;
    uint32_t last_multi_idx_stride;
    int      last_multi_idx_has_vo;
    int32_t  last_multi_idx_vo;
    BorealiumVkMultiDrawIndexedInfoEXT last_multi_idx_infos[BOREALIUM_CMD_MAX_MULTI_DRAWS];
} MockRecorder;

static MockRecorder g_rec;

static void reset_rec(void) {
    memset(&g_rec, 0, sizeof(g_rec));
}

static void rec_op(void *cb, int op) {
    g_rec.last_cb = cb;
    if (g_rec.count < 2048) {
        g_rec.opcodes[g_rec.count] = op;
    }
    g_rec.count++;
}

static void mock_bind_pipeline(void *cb, uint32_t bp, uint64_t pipe) {
    rec_op(cb, BOREALIUM_CMD_BIND_PIPELINE);
    g_rec.last_bind_point = bp;
    g_rec.last_pipeline = pipe;
}

static void mock_bind_desc(
        void *cb, uint32_t bp, uint64_t layout, uint32_t first,
        uint32_t sc, const uint64_t *sets, uint32_t dc, const uint32_t *dyns) {
    rec_op(cb, BOREALIUM_CMD_BIND_DESCRIPTOR_SETS);
    g_rec.last_bind_point = bp;
    g_rec.last_layout = layout;
    g_rec.last_first_set = first;
    g_rec.last_set_count = sc;
    memcpy(g_rec.last_sets, sets, (size_t) sc * sizeof(uint64_t));
    g_rec.last_dyn_count = dc;
    if (dc > 0u) {
        assert(dyns != NULL);
        memcpy(g_rec.last_dyn_offsets, dyns, (size_t) dc * sizeof(uint32_t));
    } else {
        assert(dyns == NULL);
    }
}

static void mock_push_const(
        void *cb, uint64_t layout, uint32_t stages, uint32_t offset, uint32_t size, const void *vals) {
    rec_op(cb, BOREALIUM_CMD_PUSH_CONSTANTS);
    g_rec.last_layout = layout;
    g_rec.last_push_stages = stages;
    g_rec.last_push_offset = offset;
    g_rec.last_push_size = size;
    memcpy(g_rec.last_push_bytes, vals, (size_t) size);
}

static void mock_bind_vb(
        void *cb, uint32_t first, uint32_t count, const uint64_t *bufs, const uint64_t *offs) {
    rec_op(cb, BOREALIUM_CMD_BIND_VERTEX_BUFFERS);
    g_rec.last_first_vb = first;
    g_rec.last_vb_count = count;
    memcpy(g_rec.last_vbs, bufs, (size_t) count * sizeof(uint64_t));
    memcpy(g_rec.last_vb_offsets, offs, (size_t) count * sizeof(uint64_t));
}

static void mock_bind_ib(void *cb, uint64_t buf, uint64_t off, uint32_t type) {
    rec_op(cb, BOREALIUM_CMD_BIND_INDEX_BUFFER);
    g_rec.last_ib = buf;
    g_rec.last_ib_offset = off;
    g_rec.last_ib_type = type;
}

static void mock_set_vp(void *cb, uint32_t first, uint32_t count, const BorealiumVkViewport *vps) {
    rec_op(cb, BOREALIUM_CMD_SET_VIEWPORT);
    assert(first == 0u && count == 1u);
    g_rec.last_vp = vps[0];
}

static void mock_set_sc(void *cb, uint32_t first, uint32_t count, const BorealiumVkRect2D *scs) {
    rec_op(cb, BOREALIUM_CMD_SET_SCISSOR);
    assert(first == 0u && count == 1u);
    g_rec.last_sc = scs[0];
}

static void mock_draw(void *cb, uint32_t vc, uint32_t ic, uint32_t fv, uint32_t fi) {
    rec_op(cb, BOREALIUM_CMD_DRAW);
    g_rec.last_draw[0] = vc;
    g_rec.last_draw[1] = ic;
    g_rec.last_draw[2] = fv;
    g_rec.last_draw[3] = fi;
}

static void mock_draw_idx(void *cb, uint32_t ic, uint32_t inst, uint32_t fi, int32_t vo, uint32_t finst) {
    rec_op(cb, BOREALIUM_CMD_DRAW_INDEXED);
    g_rec.last_draw_idx[0] = ic;
    g_rec.last_draw_idx[1] = inst;
    g_rec.last_draw_idx[2] = fi;
    g_rec.last_draw_idx[3] = finst;
    g_rec.last_vertex_offset = vo;
}

static void mock_draw_ind(void *cb, uint64_t buf, uint64_t off, uint32_t cnt, uint32_t stride) {
    rec_op(cb, BOREALIUM_CMD_DRAW_INDIRECT);
    g_rec.last_ind_buf = buf;
    g_rec.last_ind_off = off;
    g_rec.last_ind_count = cnt;
    g_rec.last_ind_stride = stride;
}

static void mock_draw_idx_ind(void *cb, uint64_t buf, uint64_t off, uint32_t cnt, uint32_t stride) {
    rec_op(cb, BOREALIUM_CMD_DRAW_INDEXED_INDIRECT);
    g_rec.last_ind_buf = buf;
    g_rec.last_ind_off = off;
    g_rec.last_ind_count = cnt;
    g_rec.last_ind_stride = stride;
}

static void mock_draw_idx_ind_cnt(
        void *cb, uint64_t buf, uint64_t off, uint64_t cbuf, uint64_t coff, uint32_t max_cnt, uint32_t stride) {
    rec_op(cb, BOREALIUM_CMD_DRAW_INDEXED_INDIRECT_COUNT);
    g_rec.last_ind_buf = buf;
    g_rec.last_ind_off = off;
    g_rec.last_cnt_buf = cbuf;
    g_rec.last_cnt_off = coff;
    g_rec.last_ind_count = max_cnt;
    g_rec.last_ind_stride = stride;
}

static void mock_push_descriptor_set(
        void *cb, uint32_t bp, uint64_t layout, uint32_t set,
        uint32_t count, const BorealiumVkWriteDescriptorSet *writes) {
    rec_op(cb, BOREALIUM_CMD_PUSH_DESCRIPTOR_SET);
    g_rec.total_push_desc_calls++;
    g_rec.last_push_desc_bp = bp;
    g_rec.last_push_desc_layout = layout;
    g_rec.last_push_desc_set = set;
    g_rec.last_push_desc_count = count;
    assert(count > 0u && count <= 32u);
    for (uint32_t i = 0u; i < count; i++) {
        assert(writes[i].sType == BOREALIUM_VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
        assert(writes[i].pNext == NULL);
        assert(writes[i].dstSet == 0ULL);
        assert(writes[i].dstArrayElement == 0u);
        assert(writes[i].descriptorCount == 1u);
        g_rec.last_push_desc_bindings[i] = writes[i].dstBinding;
        g_rec.last_push_desc_types[i] = writes[i].descriptorType;
        if (writes[i].descriptorType == BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                || writes[i].descriptorType == BOREALIUM_VK_DESCRIPTOR_TYPE_STORAGE_BUFFER) {
            assert(writes[i].pBufferInfo != NULL);
            assert(writes[i].pImageInfo == NULL);
            assert(writes[i].pTexelBufferView == NULL);
            g_rec.last_push_desc_bufs[i] = *writes[i].pBufferInfo;
        } else if (writes[i].descriptorType == BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER) {
            assert(writes[i].pTexelBufferView != NULL);
            assert(*writes[i].pTexelBufferView != 0ULL);
            assert(writes[i].pBufferInfo == NULL);
            assert(writes[i].pImageInfo == NULL);
            g_rec.last_push_desc_texels[i] = *writes[i].pTexelBufferView;
        } else {
            assert(writes[i].pImageInfo != NULL);
            assert(writes[i].pBufferInfo == NULL);
            assert(writes[i].pTexelBufferView == NULL);
            g_rec.last_push_desc_imgs[i] = *writes[i].pImageInfo;
        }
    }
}

static void mock_draw_multi(
        void *cb, uint32_t draw_count, const BorealiumVkMultiDrawInfoEXT *infos,
        uint32_t inst_count, uint32_t first_inst, uint32_t stride) {
    rec_op(cb, BOREALIUM_CMD_DRAW_MULTI_EXT);
    assert(stride == sizeof(BorealiumVkMultiDrawInfoEXT));
    assert((((uintptr_t) infos) & (alignof(BorealiumVkMultiDrawInfoEXT) - 1u)) == 0u);
    g_rec.last_multi_ptr = infos;
    g_rec.last_multi_count = draw_count;
    g_rec.last_multi_inst = inst_count;
    g_rec.last_multi_first_inst = first_inst;
    g_rec.last_multi_stride = stride;
    uint32_t copy_n = draw_count < 16u ? draw_count : 16u;
    memcpy(g_rec.last_multi_infos, infos, (size_t) copy_n * sizeof(BorealiumVkMultiDrawInfoEXT));
}

static void mock_draw_multi_indexed(
        void *cb, uint32_t draw_count, const BorealiumVkMultiDrawIndexedInfoEXT *infos,
        uint32_t inst_count, uint32_t first_inst, uint32_t stride, const int32_t *p_vo) {
    rec_op(cb, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    assert(stride == sizeof(BorealiumVkMultiDrawIndexedInfoEXT));
    assert((((uintptr_t) infos) & (alignof(BorealiumVkMultiDrawIndexedInfoEXT) - 1u)) == 0u);
    g_rec.last_multi_idx_ptr = infos;
    g_rec.last_multi_idx_count = draw_count;
    g_rec.last_multi_idx_inst = inst_count;
    g_rec.last_multi_idx_first_inst = first_inst;
    g_rec.last_multi_idx_stride = stride;
    g_rec.last_multi_idx_has_vo = (p_vo != NULL) ? 1 : 0;
    g_rec.last_multi_idx_vo = (p_vo != NULL) ? *p_vo : 0;
    uint32_t copy_n = draw_count < BOREALIUM_CMD_MAX_MULTI_DRAWS ? draw_count : BOREALIUM_CMD_MAX_MULTI_DRAWS;
    memcpy(g_rec.last_multi_idx_infos, infos, (size_t) copy_n * sizeof(BorealiumVkMultiDrawIndexedInfoEXT));
}

static void put_u16(uint8_t *p, uint16_t v) { memcpy(p, &v, sizeof(v)); }
static void put_u32(uint8_t *p, uint32_t v) { memcpy(p, &v, sizeof(v)); }
static void put_i32(uint8_t *p, int32_t v)  { memcpy(p, &v, sizeof(v)); }
static void put_u64(uint8_t *p, uint64_t v) { memcpy(p, &v, sizeof(v)); }

static BorealiumVkDispatchTable make_dispatch(void) {
    BorealiumVkDispatchTable d;
    memset(&d, 0, sizeof(d));
    d.abi_version = BOREALIUM_CMD_STREAM_ABI_VERSION;
    d.cmd_bind_pipeline = mock_bind_pipeline;
    d.cmd_bind_descriptor_sets = mock_bind_desc;
    d.cmd_push_constants = mock_push_const;
    d.cmd_bind_vertex_buffers = mock_bind_vb;
    d.cmd_bind_index_buffer = mock_bind_ib;
    d.cmd_set_viewport = mock_set_vp;
    d.cmd_set_scissor = mock_set_sc;
    d.cmd_draw = mock_draw;
    d.cmd_draw_indexed = mock_draw_idx;
    d.cmd_draw_indirect = mock_draw_ind;
    d.cmd_draw_indexed_indirect = mock_draw_idx_ind;
    d.cmd_draw_indexed_indirect_count = mock_draw_idx_ind_cnt;
    d.cmd_push_descriptor_set = mock_push_descriptor_set;
    d.cmd_draw_multi_ext = mock_draw_multi;
    d.cmd_draw_multi_indexed_ext = mock_draw_multi_indexed;
    return d;
}

static void test_all_15_packets(void) {
    reset_rec();
    BorealiumVkDispatchTable d = make_dispatch();
    alignas(64) uint8_t buf[4096];
    memset(buf, 0, sizeof(buf));
    uint32_t off = 0u;

    /* 1. BIND_PIPELINE (24B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_BIND_PIPELINE);
    put_u32(buf + off + 4u, 24u);
    put_u32(buf + off + 8u, 0u);
    put_u64(buf + off + 16u, 0x1122334455667788ULL);
    off += 24u;

    /* 2. BIND_DESCRIPTOR_SETS (2 sets + 3 dynamic offsets => 32 + 16 + 16 = 64B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_BIND_DESCRIPTOR_SETS);
    put_u32(buf + off + 4u, 64u);
    put_u32(buf + off + 8u, 0u);
    put_u32(buf + off + 12u, 1u);
    put_u32(buf + off + 16u, 2u);
    put_u32(buf + off + 20u, 3u);
    put_u64(buf + off + 24u, 0xAABBCCDDEEFF0011ULL);
    put_u64(buf + off + 32u, 0x101ULL);
    put_u64(buf + off + 40u, 0x202ULL);
    put_u32(buf + off + 48u, 64u);
    put_u32(buf + off + 52u, 128u);
    put_u32(buf + off + 56u, 192u);
    off += 64u;

    /* 3. PUSH_CONSTANTS (12 bytes => 32 + 16 = 48B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_PUSH_CONSTANTS);
    put_u32(buf + off + 4u, 48u);
    put_u32(buf + off + 8u, 0x11u);
    put_u32(buf + off + 12u, 4u);
    put_u32(buf + off + 16u, 12u);
    put_u64(buf + off + 24u, 0xCAFEBABE12345678ULL);
    for (uint8_t i = 0; i < 12; i++) buf[off + 32u + i] = (uint8_t) (0xA0u + i);
    off += 48u;

    /* 4. BIND_VERTEX_BUFFERS (2 bindings => 16 + 32 = 48B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_BIND_VERTEX_BUFFERS);
    put_u32(buf + off + 4u, 48u);
    put_u32(buf + off + 8u, 0u);
    put_u32(buf + off + 12u, 2u);
    put_u64(buf + off + 16u, 0x5001ULL);
    put_u64(buf + off + 24u, 0x5002ULL);
    put_u64(buf + off + 32u, 16ULL);
    put_u64(buf + off + 40u, 32ULL);
    off += 48u;

    /* 5. BIND_INDEX_BUFFER (32B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_BIND_INDEX_BUFFER);
    put_u32(buf + off + 4u, 32u);
    put_u32(buf + off + 8u, 1u);
    put_u64(buf + off + 16u, 0x6001ULL);
    put_u64(buf + off + 24u, 256ULL);
    off += 32u;

    /* 6. SET_VIEWPORT (1 viewport => 16 + 24 = 40B) */
    BorealiumVkViewport vp = { 1.0f, 2.0f, 1920.0f, 1080.0f, 0.0f, 1.0f };
    put_u16(buf + off + 0u, BOREALIUM_CMD_SET_VIEWPORT);
    put_u32(buf + off + 4u, 40u);
    put_u32(buf + off + 8u, 0u);
    put_u32(buf + off + 12u, 1u);
    memcpy(buf + off + 16u, &vp, sizeof(vp));
    off += 40u;

    /* 7. SET_SCISSOR (1 scissor => 16 + 16 = 32B) */
    BorealiumVkRect2D sc = { 10, 20, 800u, 600u };
    put_u16(buf + off + 0u, BOREALIUM_CMD_SET_SCISSOR);
    put_u32(buf + off + 4u, 32u);
    put_u32(buf + off + 8u, 0u);
    put_u32(buf + off + 12u, 1u);
    memcpy(buf + off + 16u, &sc, sizeof(sc));
    off += 32u;

    /* 8. DRAW (24B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW);
    put_u32(buf + off + 4u, 24u);
    put_u32(buf + off + 8u, 36u);
    put_u32(buf + off + 12u, 2u);
    put_u32(buf + off + 16u, 3u);
    put_u32(buf + off + 20u, 4u);
    off += 24u;

    /* 9. DRAW_INDEXED (32B, negative vertexOffset) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_INDEXED);
    put_u32(buf + off + 4u, 32u);
    put_u32(buf + off + 8u, 72u);
    put_u32(buf + off + 12u, 1u);
    put_u32(buf + off + 16u, 6u);
    put_i32(buf + off + 20u, -17);
    put_u32(buf + off + 24u, 9u);
    off += 32u;

    /* 10. DRAW_INDIRECT (32B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_INDIRECT);
    put_u32(buf + off + 4u, 32u);
    put_u32(buf + off + 8u, 12u);
    put_u32(buf + off + 12u, 16u);
    put_u64(buf + off + 16u, 0x7001ULL);
    put_u64(buf + off + 24u, 64ULL);
    off += 32u;

    /* 11. DRAW_INDEXED_INDIRECT (32B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_INDEXED_INDIRECT);
    put_u32(buf + off + 4u, 32u);
    put_u32(buf + off + 8u, 24u);
    put_u32(buf + off + 12u, 20u);
    put_u64(buf + off + 16u, 0x7002ULL);
    put_u64(buf + off + 24u, 128ULL);
    off += 32u;

    /* 12. DRAW_INDEXED_INDIRECT_COUNT (48B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_INDEXED_INDIRECT_COUNT);
    put_u32(buf + off + 4u, 48u);
    put_u32(buf + off + 8u, 64u);
    put_u32(buf + off + 12u, 20u);
    put_u64(buf + off + 16u, 0x8001ULL);
    put_u64(buf + off + 24u, 512ULL);
    put_u64(buf + off + 32u, 0x9001ULL);
    put_u64(buf + off + 40u, 16ULL);
    off += 48u;

    /* 13. PUSH_DESCRIPTOR_SET (3 writes: UBO + COMBINED_IMAGE_SAMPLER + UNIFORM_TEXEL_BUFFER => 32 + 96 = 128B) */
    put_u16(buf + off + 0u, BOREALIUM_CMD_PUSH_DESCRIPTOR_SET);
    put_u32(buf + off + 4u, 128u);
    put_u32(buf + off + 8u, 0u);  /* GRAPHICS */
    put_u32(buf + off + 12u, 0u); /* set 0 */
    put_u32(buf + off + 16u, 3u); /* write_count */
    put_u32(buf + off + 20u, 0u); /* reserved */
    put_u64(buf + off + 24u, 0x5566778899AABBCCULL);
    /* Write 0: UNIFORM_BUFFER binding 0 */
    put_u32(buf + off + 32u + 0u, 0u);
    put_u32(buf + off + 32u + 4u, BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
    put_u64(buf + off + 32u + 8u, 0xB001ULL);
    put_u64(buf + off + 32u + 16u, 256ULL);
    put_u64(buf + off + 32u + 24u, 128ULL);
    /* Write 1: COMBINED_IMAGE_SAMPLER binding 2 */
    put_u32(buf + off + 64u + 0u, 2u);
    put_u32(buf + off + 64u + 4u, BOREALIUM_VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
    put_u64(buf + off + 64u + 8u, 0x5A01ULL);
    put_u64(buf + off + 64u + 16u, 0x1A01ULL);
    put_u64(buf + off + 64u + 24u, 1ULL); /* VK_IMAGE_LAYOUT_GENERAL */
    /* Write 2: UNIFORM_TEXEL_BUFFER binding 1 (e.g. u_SectionTimeInfo) */
    put_u32(buf + off + 96u + 0u, 1u);
    put_u32(buf + off + 96u + 4u, BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
    put_u64(buf + off + 96u + 8u, 0x7E01BEEFULL);
    put_u64(buf + off + 96u + 16u, 0ULL);
    put_u64(buf + off + 96u + 24u, 0ULL);
    off += 128u;

    /* 14. DRAW_MULTI_EXT (2 draws => 24 + 16 = 40B) */
    const uint32_t multi_pkt_off = off;
    BorealiumVkMultiDrawInfoEXT multi[2] = { { 0u, 12u }, { 12u, 24u } };
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_MULTI_EXT);
    put_u32(buf + off + 4u, 40u);
    put_u32(buf + off + 8u, 2u);
    put_u32(buf + off + 12u, 3u);
    put_u32(buf + off + 16u, 1u);
    put_u32(buf + off + 20u, 0u);
    memcpy(buf + off + 24u, multi, sizeof(multi));
    off += 40u;

    /* 15a. DRAW_MULTI_INDEXED_EXT (odd 3 draws, NULL pVertexOffset => 32 + align8(36) = 72B) */
    BorealiumVkMultiDrawIndexedInfoEXT multi_idx[3] = {
        { 0u, 6u, 0 },
        { 6u, 12u, -4 },
        { 18u, 18u, 100 }
    };
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    put_u32(buf + off + 4u, 72u);
    put_u32(buf + off + 8u, 3u);
    put_u32(buf + off + 12u, 1u);
    put_u32(buf + off + 16u, 0u);
    put_u32(buf + off + 20u, 0u); /* has_vertex_offset = 0 */
    put_i32(buf + off + 24u, 0);
    put_u32(buf + off + 28u, 0u);
    memcpy(buf + off + 32u, multi_idx, sizeof(multi_idx));
    off += 72u;

    /* 15b. DRAW_MULTI_INDEXED_EXT (even 2 draws, non-NULL pVertexOffset = -42 => 32 + 24 = 56B) */
    const uint32_t multi_idx_b_pkt_off = off;
    put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    put_u32(buf + off + 4u, 56u);
    put_u32(buf + off + 8u, 2u);
    put_u32(buf + off + 12u, 4u);
    put_u32(buf + off + 16u, 2u);
    put_u32(buf + off + 20u, 1u); /* has_vertex_offset = 1 */
    put_i32(buf + off + 24u, -42);
    put_u32(buf + off + 28u, 0u);
    memcpy(buf + off + 32u, multi_idx, 2u * sizeof(BorealiumVkMultiDrawIndexedInfoEXT));
    off += 56u;

    void *fake_cb = (void *) (uintptr_t) 0xDEADBEEFCAFE0000ULL;
    int32_t executed = borealium_vk_cmd_stream_execute(fake_cb, &d, buf, off);
    assert(executed == 16);
    assert(g_rec.count == 16);
    assert(g_rec.last_cb == fake_cb);
    for (int i = 0; i < 15; i++) {
        assert(g_rec.opcodes[i] == i + 1);
    }
    assert(g_rec.opcodes[15] == BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);

    assert(g_rec.last_pipeline == 0x1122334455667788ULL);
    assert(g_rec.last_set_count == 2u && g_rec.last_sets[0] == 0x101ULL && g_rec.last_sets[1] == 0x202ULL);
    assert(g_rec.last_dyn_count == 3u && g_rec.last_dyn_offsets[2] == 192u);
    assert(g_rec.last_push_size == 12u && g_rec.last_push_bytes[11] == 0xABu);
    assert(g_rec.last_vb_count == 2u && g_rec.last_vbs[1] == 0x5002ULL && g_rec.last_vb_offsets[1] == 32ULL);
    assert(g_rec.last_ib == 0x6001ULL && g_rec.last_ib_offset == 256ULL && g_rec.last_ib_type == 1u);
    assert(fabsf(g_rec.last_vp.width - 1920.0f) < 1e-5f);
    assert(g_rec.last_sc.x == 10 && g_rec.last_sc.height == 600u);
    assert(g_rec.last_draw[0] == 36u && g_rec.last_draw[3] == 4u);
    assert(g_rec.last_draw_idx[0] == 72u && g_rec.last_vertex_offset == -17);
    assert(g_rec.last_cnt_buf == 0x9001ULL && g_rec.last_cnt_off == 16ULL);

    /* Verify opcode 13 */
    assert(g_rec.last_push_desc_layout == 0x5566778899AABBCCULL);
    assert(g_rec.last_push_desc_count == 3u);
    assert(g_rec.last_push_desc_bindings[0] == 0u);
    assert(g_rec.last_push_desc_bufs[0].buffer == 0xB001ULL);
    assert(g_rec.last_push_desc_bufs[0].offset == 256ULL);
    assert(g_rec.last_push_desc_bufs[0].range == 128ULL);
    assert(g_rec.last_push_desc_bindings[1] == 2u);
    assert(g_rec.last_push_desc_imgs[1].sampler == 0x5A01ULL);
    assert(g_rec.last_push_desc_imgs[1].imageView == 0x1A01ULL);
    assert(g_rec.last_push_desc_imgs[1].imageLayout == 1u);
    assert(g_rec.last_push_desc_bindings[2] == 1u);
    assert(g_rec.last_push_desc_types[2] == BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
    assert(g_rec.last_push_desc_texels[2] == 0x7E01BEEFULL);

    /* Verify opcode 14 (zero-copy payload pointer directly inside stream) */
    assert(g_rec.last_multi_ptr == (const void *) (buf + multi_pkt_off + 24u));
    assert(g_rec.last_multi_count == 2u && g_rec.last_multi_inst == 3u && g_rec.last_multi_first_inst == 1u);
    assert(g_rec.last_multi_infos[0].firstVertex == 0u && g_rec.last_multi_infos[0].vertexCount == 12u);
    assert(g_rec.last_multi_infos[1].firstVertex == 12u && g_rec.last_multi_infos[1].vertexCount == 24u);

    /* Verify opcode 15b (last executed, zero-copy payload pointer directly inside stream) */
    assert(g_rec.last_multi_idx_ptr == (const void *) (buf + multi_idx_b_pkt_off + 32u));
    assert(g_rec.last_multi_idx_count == 2u && g_rec.last_multi_idx_inst == 4u && g_rec.last_multi_idx_first_inst == 2u);
    assert(g_rec.last_multi_idx_has_vo == 1 && g_rec.last_multi_idx_vo == -42);
    assert(g_rec.last_multi_idx_infos[1].firstIndex == 6u && g_rec.last_multi_idx_infos[1].vertexOffset == -4);
}

static void test_validation_rejects_atomically(void) {
    BorealiumVkDispatchTable d = make_dispatch();
    void *fake_cb = (void *) (uintptr_t) 0x12345678ULL;
    alignas(64) uint8_t buf[256];
    memset(buf, 0, sizeof(buf));

    /* Empty stream succeeds with 0 */
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, NULL, 0u) == 0);

    /* Null args */
    assert(borealium_vk_cmd_stream_execute(NULL, &d, buf, 0u) == BOREALIUM_CMD_ERR_NULL_ARG);
    assert(borealium_vk_cmd_stream_execute(fake_cb, NULL, buf, 0u) == BOREALIUM_CMD_ERR_NULL_ARG);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, NULL, 24u) == BOREALIUM_CMD_ERR_NULL_ARG);

    /* ABI mismatch (including old v1 table!) */
    BorealiumVkDispatchTable bad_abi = d;
    bad_abi.abi_version = 1u;
    assert(borealium_vk_cmd_stream_execute(fake_cb, &bad_abi, buf, 0u) == BOREALIUM_CMD_ERR_ABI_MISMATCH);

    /* Misaligned stream pointer and misaligned byteLen */
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf + 4u, 24u) == BOREALIUM_CMD_ERR_ALIGNMENT);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 20u) == BOREALIUM_CMD_ERR_ALIGNMENT);

    /* Valid packet 1 followed by unknown opcode packet 2: ZERO commands must execute! */
    reset_rec();
    put_u16(buf + 0u, BOREALIUM_CMD_DRAW);
    put_u32(buf + 4u, 24u);
    put_u16(buf + 24u, 999u);
    put_u32(buf + 28u, 16u);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 40u) == BOREALIUM_CMD_ERR_UNKNOWN_OPCODE);
    assert(g_rec.count == 0);

    /* Packet length exceeding remaining byteLen (bounds check) */
    reset_rec();
    put_u16(buf + 0u, BOREALIUM_CMD_DRAW);
    put_u32(buf + 4u, 64u);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 24u) == BOREALIUM_CMD_ERR_BOUNDS);
    assert(g_rec.count == 0);

    /* Invalid descriptor type (STORAGE_TEXEL_BUFFER = 5) inside PUSH_DESCRIPTOR_SET -> atomic reject */
    reset_rec();
    memset(buf, 0, sizeof(buf));
    put_u16(buf + 0u, BOREALIUM_CMD_DRAW);
    put_u32(buf + 4u, 24u);
    put_u16(buf + 24u, BOREALIUM_CMD_PUSH_DESCRIPTOR_SET);
    put_u32(buf + 28u, 64u);
    put_u32(buf + 40u, 1u);
    put_u32(buf + 60u, 5u); /* VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER (unsupported in stream) */
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 88u) == BOREALIUM_CMD_ERR_INVALID_PACKET);
    assert(g_rec.count == 0);

    /* UNIFORM_TEXEL_BUFFER with null view handle (0) -> atomic reject */
    reset_rec();
    put_u32(buf + 60u, BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
    put_u64(buf + 64u, 0ULL);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 88u) == BOREALIUM_CMD_ERR_INVALID_PACKET);
    assert(g_rec.count == 0);

    /* UNIFORM_TEXEL_BUFFER with non-zero reserved h1/extra -> atomic reject */
    reset_rec();
    put_u64(buf + 64u, 0x9999ULL);
    put_u64(buf + 72u, 1ULL);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 88u) == BOREALIUM_CMD_ERR_INVALID_PACKET);
    assert(g_rec.count == 0);
    put_u64(buf + 72u, 0ULL);
    put_u64(buf + 80u, 1ULL);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 88u) == BOREALIUM_CMD_ERR_INVALID_PACKET);
    assert(g_rec.count == 0);
    put_u64(buf + 80u, 0ULL);

    /* Null cmd_push_descriptor_set dispatch pointer -> atomic reject */
    reset_rec();
    BorealiumVkDispatchTable no_pd = d;
    no_pd.cmd_push_descriptor_set = NULL;
    put_u32(buf + 60u, BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &no_pd, buf, 88u) == BOREALIUM_CMD_ERR_NULL_DISPATCH);
    assert(g_rec.count == 0);

    /* Invalid DRAW_MULTI_INDEXED_EXT (has_vertex_offset == 0 with non-zero vertex_offset) */
    reset_rec();
    memset(buf, 0, sizeof(buf));
    put_u16(buf + 0u, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    put_u32(buf + 4u, 48u);
    put_u32(buf + 8u, 1u);
    put_u32(buf + 20u, 0u);
    put_i32(buf + 24u, 7);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 48u) == BOREALIUM_CMD_ERR_INVALID_PACKET);
    assert(g_rec.count == 0);
}

static void test_contrasting_alternating_push_descriptor_and_draw_stress(void) {
    reset_rec();
    BorealiumVkDispatchTable d = make_dispatch();
    const uint32_t pairs = 1000u;
    const uint32_t per_pair_bytes = 96u + 32u; /* PUSH_DESCRIPTOR_SET(2) + DRAW_INDEXED */
    const uint32_t total_bytes = pairs * per_pair_bytes;
    uint8_t *buf = (uint8_t *) aligned_alloc(64u, total_bytes);
    assert(buf != NULL);
    memset(buf, 0, total_bytes);

    uint32_t off = 0u;
    for (uint32_t i = 0u; i < pairs; i++) {
        put_u16(buf + off + 0u, BOREALIUM_CMD_PUSH_DESCRIPTOR_SET);
        put_u32(buf + off + 4u, 96u);
        put_u32(buf + off + 16u, 2u);
        put_u64(buf + off + 24u, 0x1000ULL + (i & 1u));
        put_u32(buf + off + 32u + 0u, 0u);
        put_u32(buf + off + 32u + 4u, BOREALIUM_VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
        put_u64(buf + off + 32u + 8u, 0x2000ULL);
        put_u64(buf + off + 32u + 16u, (uint64_t) i * 256ULL);
        put_u64(buf + off + 32u + 24u, 256ULL);
        put_u32(buf + off + 64u + 0u, 1u);
        put_u32(buf + off + 64u + 4u, BOREALIUM_VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
        put_u64(buf + off + 64u + 8u, 0x3000ULL + (i & 3u));
        put_u64(buf + off + 64u + 16u, 0x4000ULL + i);
        put_u64(buf + off + 64u + 24u, 1ULL);
        off += 96u;

        put_u16(buf + off + 0u, BOREALIUM_CMD_DRAW_INDEXED);
        put_u32(buf + off + 4u, 32u);
        put_u32(buf + off + 8u, 6u + (i & 7u));
        put_u32(buf + off + 12u, 1u);
        put_u32(buf + off + 16u, i * 6u);
        put_i32(buf + off + 20u, (int32_t) i);
        put_u32(buf + off + 24u, 0u);
        off += 32u;
    }

    void *fake_cb = (void *) (uintptr_t) 0xCAFE0001ULL;
    int32_t executed = borealium_vk_cmd_stream_execute(fake_cb, &d, buf, off);
    assert(executed == (int32_t) (pairs * 2u));
    assert(g_rec.count == (int) (pairs * 2u));
    assert(g_rec.total_push_desc_calls == pairs);
    assert(g_rec.last_push_desc_bufs[0].offset == (uint64_t) (pairs - 1u) * 256ULL);
    assert(g_rec.last_draw_idx[2] == (pairs - 1u) * 6u);
    free(buf);
}

static void test_draw_indexed_batch(void) {
    reset_rec();
    BorealiumVkDispatchTable d = make_dispatch();
    alignas(64) uint8_t buf[512];
    memset(buf, 0, sizeof(buf));

    /* Odd count (3 draws => 16 + align8(60) = 80B) with negative vertexOffset & custom instance fields */
    BorealiumVkDrawIndexedIndirectCommand cmds[3] = {
        { 36u, 1u, 0u, 0, 0u },
        { 72u, 2u, 36u, -128, 5u },
        { 18u, 1u, 108u, 4096, 0u }
    };
    put_u16(buf + 0u, BOREALIUM_CMD_DRAW_INDEXED_BATCH);
    put_u32(buf + 4u, 80u);
    put_u32(buf + 8u, 3u);
    put_u32(buf + 12u, 0u);
    memcpy(buf + 16u, cmds, sizeof(cmds));

    void *fake_cb = (void *) (uintptr_t) 0xABCD0001ULL;
    int32_t executed = borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 80u);
    assert(executed == 1);
    assert(g_rec.count == 3);
    assert(g_rec.opcodes[0] == BOREALIUM_CMD_DRAW_INDEXED);
    assert(g_rec.opcodes[1] == BOREALIUM_CMD_DRAW_INDEXED);
    assert(g_rec.opcodes[2] == BOREALIUM_CMD_DRAW_INDEXED);
    assert(g_rec.last_draw_idx[0] == 18u);
    assert(g_rec.last_draw_idx[1] == 1u);
    assert(g_rec.last_draw_idx[2] == 108u);
    assert(g_rec.last_vertex_offset == 4096);
    assert(g_rec.last_draw_idx[3] == 0u);

    /* Invalid draw_count == 0 rejected atomically */
    reset_rec();
    put_u32(buf + 4u, 16u);
    put_u32(buf + 8u, 0u);
    assert(borealium_vk_cmd_stream_execute(fake_cb, &d, buf, 16u) == BOREALIUM_CMD_ERR_INVALID_PACKET);
    assert(g_rec.count == 0);
}

static void test_zero_copy_multi_draw_indexed_batches(void) {
    BorealiumVkDispatchTable d = make_dispatch();
    void *fake_cb = (void *) (uintptr_t) 0x55AA1234ULL;

    /* 1. Max-size 256-draw batch (32 + 256 * 12 = 3104B) with NULL pVertexOffset */
    reset_rec();
    alignas(64) uint8_t max_buf[4096];
    memset(max_buf, 0, sizeof(max_buf));
    const uint32_t max_draws = BOREALIUM_CMD_MAX_MULTI_DRAWS;
    const uint32_t max_pkt_bytes = 32u + (max_draws * (uint32_t) sizeof(BorealiumVkMultiDrawIndexedInfoEXT));
    put_u16(max_buf + 0u, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    put_u32(max_buf + 4u, max_pkt_bytes);
    put_u32(max_buf + 8u, max_draws);
    put_u32(max_buf + 12u, 1u);
    put_u32(max_buf + 16u, 7u);
    put_u32(max_buf + 20u, 0u);
    put_i32(max_buf + 24u, 0);
    put_u32(max_buf + 28u, 0u);
    for (uint32_t i = 0u; i < max_draws; i++) {
        BorealiumVkMultiDrawIndexedInfoEXT entry = { i * 6u, 6u + (i & 3u), (int32_t) i - 128 };
        memcpy(max_buf + 32u + (i * sizeof(entry)), &entry, sizeof(entry));
    }

    int32_t executed = borealium_vk_cmd_stream_execute(fake_cb, &d, max_buf, max_pkt_bytes);
    assert(executed == 1);
    assert(g_rec.count == 1);
    assert(g_rec.last_multi_idx_ptr == (const void *) (max_buf + 32u));
    assert(g_rec.last_multi_idx_count == max_draws);
    assert(g_rec.last_multi_idx_inst == 1u);
    assert(g_rec.last_multi_idx_first_inst == 7u);
    assert(g_rec.last_multi_idx_has_vo == 0);
    for (uint32_t i = 0u; i < max_draws; i++) {
        assert(g_rec.last_multi_idx_infos[i].firstIndex == i * 6u);
        assert(g_rec.last_multi_idx_infos[i].indexCount == 6u + (i & 3u));
        assert(g_rec.last_multi_idx_infos[i].vertexOffset == (int32_t) i - 128);
    }

    /* 2. Odd 255-draw batch (32 + align8(255 * 12) = 3096B) followed by a 1-draw batch + DRAW */
    reset_rec();
    memset(max_buf, 0, sizeof(max_buf));
    uint32_t off = 0u;
    const uint32_t odd_draws = 255u;
    const uint32_t odd_pkt_bytes = 32u + (((odd_draws * 12u) + 7u) & ~7u);
    assert(odd_pkt_bytes == 3096u);
    put_u16(max_buf + off + 0u, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    put_u32(max_buf + off + 4u, odd_pkt_bytes);
    put_u32(max_buf + off + 8u, odd_draws);
    put_u32(max_buf + off + 12u, 2u);
    put_u32(max_buf + off + 16u, 3u);
    put_u32(max_buf + off + 20u, 1u);
    put_i32(max_buf + off + 24u, -777);
    put_u32(max_buf + off + 28u, 0u);
    for (uint32_t i = 0u; i < odd_draws; i++) {
        BorealiumVkMultiDrawIndexedInfoEXT entry = { i * 12u, 12u, (int32_t) i };
        memcpy(max_buf + off + 32u + (i * sizeof(entry)), &entry, sizeof(entry));
    }
    off += odd_pkt_bytes;

    const uint32_t second_pkt_off = off;
    const uint32_t second_pkt_bytes = 32u + 16u; /* 1 draw (12B) padded to 16B */
    put_u16(max_buf + off + 0u, BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    put_u32(max_buf + off + 4u, second_pkt_bytes);
    put_u32(max_buf + off + 8u, 1u);
    put_u32(max_buf + off + 12u, 1u);
    put_u32(max_buf + off + 16u, 9u);
    put_u32(max_buf + off + 20u, 1u);
    put_i32(max_buf + off + 24u, 42);
    put_u32(max_buf + off + 28u, 0u);
    BorealiumVkMultiDrawIndexedInfoEXT tail_entry = { 900u, 36u, -12 };
    memcpy(max_buf + off + 32u, &tail_entry, sizeof(tail_entry));
    off += second_pkt_bytes;

    put_u16(max_buf + off + 0u, BOREALIUM_CMD_DRAW);
    put_u32(max_buf + off + 4u, 24u);
    put_u32(max_buf + off + 8u, 6u);
    put_u32(max_buf + off + 12u, 1u);
    put_u32(max_buf + off + 16u, 0u);
    put_u32(max_buf + off + 20u, 0u);
    off += 24u;

    executed = borealium_vk_cmd_stream_execute(fake_cb, &d, max_buf, off);
    assert(executed == 3);
    assert(g_rec.count == 3);
    assert(g_rec.opcodes[0] == BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    assert(g_rec.opcodes[1] == BOREALIUM_CMD_DRAW_MULTI_INDEXED_EXT);
    assert(g_rec.opcodes[2] == BOREALIUM_CMD_DRAW);
    assert(g_rec.last_multi_idx_ptr == (const void *) (max_buf + second_pkt_off + 32u));
    assert(g_rec.last_multi_idx_count == 1u);
    assert(g_rec.last_multi_idx_has_vo == 1 && g_rec.last_multi_idx_vo == 42);
    assert(g_rec.last_multi_idx_infos[0].firstIndex == 900u);
    assert(g_rec.last_multi_idx_infos[0].indexCount == 36u);
    assert(g_rec.last_multi_idx_infos[0].vertexOffset == -12);
    assert(g_rec.last_draw[0] == 6u);
}

int main(void) {
    test_all_15_packets();
    test_validation_rejects_atomically();
    test_contrasting_alternating_push_descriptor_and_draw_stress();
    test_draw_indexed_batch();
    test_zero_copy_multi_draw_indexed_batches();
    printf("test_vk_cmd_stream: ALL PASSED\n");
    return 0;
}
