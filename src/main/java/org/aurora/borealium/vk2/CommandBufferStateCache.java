package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;

import java.util.Arrays;
import java.util.List;

/**
 * Per-{@code VkCommandBuffer} cross-pass dynamic state, pipeline, vertex/index buffer,
 * and set-0 push descriptor deduplication cache.
 *
 * <p>RenderPearl creates a new {@code VulkanRenderPass} object for every logical pass and
 * re-emits {@code vkCmdSetViewport}, {@code vkCmdSetScissor}, {@code vkCmdBindPipeline},
 * {@code vkCmdBindVertexBuffers}, {@code vkCmdBindIndexBuffer}, and full
 * {@code vkCmdPushDescriptorSet} calls on every pass boundary. Because Vulkan dynamic rendering
 * preserves all bound graphics pipeline, dynamic state, vertex/index buffer, and push descriptor
 * bindings across pass boundaries within a single {@code VkCommandBuffer}, caching them at the
 * command-buffer level eliminates redundant driver/JNI/stream work across both merged and split
 * render passes.</p>
 *
 * <p>Automatically resets whenever the active {@code VkCommandBuffer} handle changes, on
 * {@code endCommandBuffer()}, on external raw-CB invalidation (e.g., {@code sgvulkanite}), or
 * when toggled off at runtime.</p>
 */
public final class CommandBufferStateCache {
    public static final int MAX_VERTEX_SLOTS = 16;
    public static final int MAX_DESCRIPTOR_BINDINGS = 64;

    private static final byte DESC_KIND_NONE = 0;
    private static final byte DESC_KIND_UNIFORM_BUFFER = 1;
    private static final byte DESC_KIND_COMBINED_IMAGE_SAMPLER = 2;
    private static final byte DESC_KIND_UNIFORM_TEXEL_BUFFER = 3;

    private long currentCbAddr = 0L;

    // Single-viewport state (firstViewport == 0, count == 1)
    private boolean viewportValid = false;
    private int vpXBits;
    private int vpYBits;
    private int vpWBits;
    private int vpHBits;
    private int vpMinDBits;
    private int vpMaxDBits;

    // Single-scissor state (firstScissor == 0, count == 1)
    private boolean scissorValid = false;
    private int scX;
    private int scY;
    private int scW;
    private int scH;

    // Graphics pipeline state
    private long boundGraphicsPipeline = 0L;

    // Vertex buffer bindings (slots 0..15)
    private int vbValidMask = 0;
    private final long[] vbHandles = new long[MAX_VERTEX_SLOTS];
    private final long[] vbOffsets = new long[MAX_VERTEX_SLOTS];

    // Index buffer binding
    private boolean ibValid = false;
    private long ibHandle = 0L;
    private long ibOffset = 0L;
    private int ibType = -1;

    // Set-0 push descriptor state (bindings 0..63)
    private long descLayout = 0L;
    private long descCompatKey = 0L;
    private long descValidMask = 0L;
    private final byte[] descKind = new byte[MAX_DESCRIPTOR_BINDINGS];
    private final long[] descA = new long[MAX_DESCRIPTOR_BINDINGS];
    private final long[] descB = new long[MAX_DESCRIPTOR_BINDINGS];
    private final long[] descC = new long[MAX_DESCRIPTOR_BINDINGS];

    public CommandBufferStateCache() {
    }

    public long currentCbAddr() {
        return currentCbAddr;
    }

    private void syncCommandBuffer(long cbAddr) {
        if (cbAddr != this.currentCbAddr) {
            invalidateAll();
            this.currentCbAddr = cbAddr;
        }
    }

    public void invalidateAll() {
        currentCbAddr = 0L;
        viewportValid = false;
        scissorValid = false;
        boundGraphicsPipeline = 0L;
        vbValidMask = 0;
        ibValid = false;
        ibHandle = 0L;
        ibOffset = 0L;
        ibType = -1;
        invalidateDescriptors();
    }

    public void invalidateViewport() {
        viewportValid = false;
    }

    public void invalidateScissor() {
        scissorValid = false;
    }

    public void invalidateVertexBuffers() {
        vbValidMask = 0;
    }

    public void invalidateDescriptors() {
        descLayout = 0L;
        descCompatKey = 0L;
        descValidMask = 0L;
        Arrays.fill(descKind, DESC_KIND_NONE);
    }

    public boolean shouldSetViewport(
            long cbAddr,
            float x,
            float y,
            float width,
            float height,
            float minDepth,
            float maxDepth) {
        if (cbAddr == 0L || !VulkanFastPathConfig.isCrossPassStateCacheEnabled()) {
            invalidateAll();
            return true;
        }
        syncCommandBuffer(cbAddr);
        int xb = Float.floatToRawIntBits(x);
        int yb = Float.floatToRawIntBits(y);
        int wb = Float.floatToRawIntBits(width);
        int hb = Float.floatToRawIntBits(height);
        int minb = Float.floatToRawIntBits(minDepth);
        int maxb = Float.floatToRawIntBits(maxDepth);
        if (viewportValid
                && vpXBits == xb
                && vpYBits == yb
                && vpWBits == wb
                && vpHBits == hb
                && vpMinDBits == minb
                && vpMaxDBits == maxb) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_CB_STATE_ELIDED.incrementAndGet();
            }
            return false;
        }
        viewportValid = true;
        vpXBits = xb;
        vpYBits = yb;
        vpWBits = wb;
        vpHBits = hb;
        vpMinDBits = minb;
        vpMaxDBits = maxb;
        return true;
    }

    public boolean shouldSetScissor(long cbAddr, int x, int y, int width, int height) {
        if (cbAddr == 0L || !VulkanFastPathConfig.isCrossPassStateCacheEnabled()) {
            invalidateAll();
            return true;
        }
        syncCommandBuffer(cbAddr);
        if (scissorValid && scX == x && scY == y && scW == width && scH == height) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_CB_STATE_ELIDED.incrementAndGet();
            }
            return false;
        }
        scissorValid = true;
        scX = x;
        scY = y;
        scW = width;
        scH = height;
        return true;
    }

    public boolean shouldBindGraphicsPipeline(long cbAddr, long pipelineHandle) {
        if (cbAddr == 0L || pipelineHandle == 0L || !VulkanFastPathConfig.isCrossPassStateCacheEnabled()) {
            invalidateAll();
            return true;
        }
        syncCommandBuffer(cbAddr);
        if (boundGraphicsPipeline == pipelineHandle) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_CB_STATE_ELIDED.incrementAndGet();
            }
            return false;
        }
        boundGraphicsPipeline = pipelineHandle;
        return true;
    }

    public boolean shouldBindVertexBuffer(long cbAddr, int slot, long buffer, long offset) {
        if (cbAddr == 0L || !VulkanFastPathConfig.isCrossPassStateCacheEnabled()) {
            invalidateAll();
            return true;
        }
        syncCommandBuffer(cbAddr);
        if (slot < 0 || slot >= MAX_VERTEX_SLOTS) {
            return true;
        }
        int bit = 1 << slot;
        if ((vbValidMask & bit) != 0 && vbHandles[slot] == buffer && vbOffsets[slot] == offset) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_CB_STATE_ELIDED.incrementAndGet();
            }
            return false;
        }
        vbValidMask |= bit;
        vbHandles[slot] = buffer;
        vbOffsets[slot] = offset;
        return true;
    }

    public boolean shouldBindIndexBuffer(long cbAddr, long buffer, long offset, int indexType) {
        if (cbAddr == 0L || !VulkanFastPathConfig.isCrossPassStateCacheEnabled()) {
            invalidateAll();
            return true;
        }
        syncCommandBuffer(cbAddr);
        if (ibValid && ibHandle == buffer && ibOffset == offset && ibType == indexType) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_CB_STATE_ELIDED.incrementAndGet();
            }
            return false;
        }
        ibValid = true;
        ibHandle = buffer;
        ibOffset = offset;
        ibType = indexType;
        return true;
    }

    /**
     * Computes a collision-free Vulkan §14.2.2 set-0 pipeline-layout compatibility key for
     * RenderPearl graphics pipelines, or {@code 0L} if any parameter falls outside the exact
     * 64-bit encoding (in which case descriptor diffing conservatively falls back to exact
     * {@code VkPipelineLayout} handle equality).
     *
     * <p>Two RenderPearl pipeline layouts are compatibly defined for set 0 iff they have
     * identically defined push-constant ranges ({@code pushConstantsSize == 0} or matching
     * {@code size} + {@code stageFlags} with {@code offset == 0}) and identically defined
     * set-0 push-descriptor bindings (same count and ordered {@link UniformType} sequence).</p>
     */
    public static long computeSet0CompatKey(
            List<BindGroupLayout.UniformDescription> uniforms,
            int pushConstantsSize,
            int pushConstantStageFlags) {
        if (uniforms == null) {
            return 0L;
        }
        int count = uniforms.size();
        if (count <= 0 || count > 16 || pushConstantsSize < 0 || pushConstantsSize > 255) {
            return 0L;
        }
        int stageCode;
        if (pushConstantsSize == 0) {
            stageCode = 0;
        } else if (pushConstantStageFlags == HoneykrispGpuDetector.VK_SHADER_STAGE_ALL) {
            stageCode = 0x100;
        } else if (pushConstantStageFlags != 0 && (pushConstantStageFlags & ~0xFF) == 0) {
            stageCode = pushConstantStageFlags & 0xFF;
        } else {
            return 0L;
        }

        long key = (1L << 63)
                | ((long) count)
                | (((long) pushConstantsSize) << 5)
                | (((long) stageCode) << 13);
        for (int i = 0; i < count; i++) {
            BindGroupLayout.UniformDescription desc = uniforms.get(i);
            if (desc == null || desc.type() == null) {
                return 0L;
            }
            long typeCode;
            UniformType type = desc.type();
            if (type == UniformType.UNIFORM_BUFFER) {
                typeCode = 1L;
            } else if (type == UniformType.COMBINED_IMAGE_SAMPLER) {
                typeCode = 2L;
            } else if (type == UniformType.TEXEL_BUFFER) {
                typeCode = 3L;
            } else {
                return 0L;
            }
            key |= (typeCode << (22 + (i << 1)));
        }
        return key;
    }

    /**
     * Prepares descriptor-diffing for {@code (cbAddr, pipelineLayout)}. Whenever the
     * {@code VkPipelineLayout} handle changes, conservatively clears cached set-0 descriptor
     * entries so descriptor compatibility is never assumed across distinct layouts.
     */
    public void prepareDescriptorDiff(long cbAddr, long pipelineLayout) {
        prepareDescriptorDiff(cbAddr, pipelineLayout, 0L);
    }

    /**
     * Prepares descriptor-diffing for {@code (cbAddr, pipelineLayout)} with an optional
     * collision-free Vulkan §14.2.2 set-0 compatibility key ({@link #computeSet0CompatKey}).
     * Preserves cached set-0 bindings across distinct {@code VkPipelineLayout} handles ONLY
     * when {@code layoutCompatKey != 0L} and matches the previously active key.
     */
    public void prepareDescriptorDiff(long cbAddr, long pipelineLayout, long layoutCompatKey) {
        syncCommandBuffer(cbAddr);
        if (pipelineLayout == 0L) {
            this.descLayout = 0L;
            this.descCompatKey = 0L;
            this.descValidMask = 0L;
            return;
        }
        if (pipelineLayout == this.descLayout) {
            return;
        }
        if (layoutCompatKey != 0L && layoutCompatKey == this.descCompatKey) {
            this.descLayout = pipelineLayout;
            return;
        }
        this.descLayout = pipelineLayout;
        this.descCompatKey = layoutCompatKey;
        this.descValidMask = 0L;
    }

    public boolean isUniformBufferChanged(int binding, long vkBuffer, long offset, long range) {
        if (binding < 0 || binding >= MAX_DESCRIPTOR_BINDINGS) {
            return true;
        }
        long bit = 1L << binding;
        return (descValidMask & bit) == 0L
                || descKind[binding] != DESC_KIND_UNIFORM_BUFFER
                || descA[binding] != vkBuffer
                || descB[binding] != offset
                || descC[binding] != range;
    }

    public boolean isSamplerChanged(int binding, long vkSampler, long vkImageView, int imageLayout) {
        if (binding < 0 || binding >= MAX_DESCRIPTOR_BINDINGS) {
            return true;
        }
        long bit = 1L << binding;
        return (descValidMask & bit) == 0L
                || descKind[binding] != DESC_KIND_COMBINED_IMAGE_SAMPLER
                || descA[binding] != vkSampler
                || descB[binding] != vkImageView
                || descC[binding] != imageLayout;
    }

    public boolean isTexelBufferChanged(int binding, long vkBufferView) {
        if (binding < 0 || binding >= MAX_DESCRIPTOR_BINDINGS || vkBufferView == 0L) {
            return true;
        }
        long bit = 1L << binding;
        return (descValidMask & bit) == 0L
                || descKind[binding] != DESC_KIND_UNIFORM_TEXEL_BUFFER
                || descA[binding] != vkBufferView;
    }

    public void recordUniformBuffer(int binding, long vkBuffer, long offset, long range) {
        if (binding < 0 || binding >= MAX_DESCRIPTOR_BINDINGS) {
            return;
        }
        descValidMask |= (1L << binding);
        descKind[binding] = DESC_KIND_UNIFORM_BUFFER;
        descA[binding] = vkBuffer;
        descB[binding] = offset;
        descC[binding] = range;
    }

    public void recordSampler(int binding, long vkSampler, long vkImageView, int imageLayout) {
        if (binding < 0 || binding >= MAX_DESCRIPTOR_BINDINGS) {
            return;
        }
        descValidMask |= (1L << binding);
        descKind[binding] = DESC_KIND_COMBINED_IMAGE_SAMPLER;
        descA[binding] = vkSampler;
        descB[binding] = vkImageView;
        descC[binding] = imageLayout;
    }

    public void recordTexelBuffer(int binding, long vkBufferView) {
        if (binding < 0 || binding >= MAX_DESCRIPTOR_BINDINGS || vkBufferView == 0L) {
            return;
        }
        descValidMask |= (1L << binding);
        descKind[binding] = DESC_KIND_UNIFORM_TEXEL_BUFFER;
        descA[binding] = vkBufferView;
        descB[binding] = 0L;
        descC[binding] = 0L;
    }
}
