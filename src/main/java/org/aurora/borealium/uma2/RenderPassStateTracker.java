package org.aurora.borealium.uma2;

import java.util.Arrays;

/**
 * Per-render-pass Vulkan dynamic state and descriptor tracker for redundant command elision.
 *
 * <p>Tracks pipeline, pipeline layout, up to 16 vertex buffer bindings, index buffer + type,
 * scissor rect, and up to 64 descriptor bindings. Supports full invalidation on pass begin/end
 * and whenever external command-buffer hooks (such as sgvulkanite) mutate raw Vulkan state.
 */
public final class RenderPassStateTracker {
    public static final int MAX_VERTEX_SLOTS = 16;
    public static final int MAX_TRACKED_BINDINGS = 64;

    private static final byte DESC_UNSET = 0;
    private static final byte DESC_BUFFER = 1;
    private static final byte DESC_SAMPLER = 2;
    private static final byte DESC_TEXEL = 3;

    private long boundPipeline;
    private long boundPipelineLayout;

    private final long[] boundVertexBuffers = new long[MAX_VERTEX_SLOTS];
    private final long[] boundVertexOffsets = new long[MAX_VERTEX_SLOTS];

    private long boundIndexBuffer;
    private int boundIndexType = -1;

    private boolean scissorValid;
    private int scissorX;
    private int scissorY;
    private int scissorW;
    private int scissorH;

    private final byte[] descKind = new byte[MAX_TRACKED_BINDINGS];
    private final long[] descA = new long[MAX_TRACKED_BINDINGS];
    private final long[] descB = new long[MAX_TRACKED_BINDINGS];
    private final long[] descC = new long[MAX_TRACKED_BINDINGS];
    private long dirtyBindingMask;
    private long texelDirtyMask;
    private boolean overflowDirty;

    private long elidedPipelineBinds;
    private long elidedVertexBinds;
    private long elidedIndexBinds;
    private long elidedScissorSets;
    private long elidedDescriptorUpdates;
    private long elidedDescriptorPushes;

    /**
     * Initializes tracker state at render pass begin, matching Vulkan's initial scissor = renderArea.
     */
    public void beginPass(int areaX, int areaY, int areaW, int areaH) {
        invalidateAll();
        this.scissorValid = true;
        this.scissorX = areaX;
        this.scissorY = areaY;
        this.scissorW = areaW;
        this.scissorH = areaH;
    }

    /**
     * Invalidates all cached GPU command-buffer state (called on pass end or external CB hook).
     */
    public void invalidateAll() {
        this.boundPipeline = 0L;
        this.boundPipelineLayout = 0L;
        Arrays.fill(this.boundVertexBuffers, 0L);
        Arrays.fill(this.boundVertexOffsets, -1L);
        this.boundIndexBuffer = 0L;
        this.boundIndexType = -1;
        this.scissorValid = false;
        invalidateDescriptors();
    }

    public void invalidateDescriptors() {
        Arrays.fill(this.descKind, DESC_UNSET);
        this.dirtyBindingMask = ~0L;
        this.texelDirtyMask = 0L;
        this.overflowDirty = false;
    }

    /**
     * Returns {@code true} if {@code vkCmdBindPipeline} must be issued, {@code false} if elided.
     */
    public boolean shouldBindPipeline(long vkPipeline, long pipelineLayout) {
        if (vkPipeline != 0L && this.boundPipeline == vkPipeline && this.boundPipelineLayout == pipelineLayout) {
            elidedPipelineBinds++;
            return false;
        }
        this.boundPipeline = vkPipeline;
        if (this.boundPipelineLayout != pipelineLayout) {
            this.boundPipelineLayout = pipelineLayout;
            invalidateDescriptors();
        }
        return true;
    }

    /**
     * Returns {@code true} if {@code vkCmdBindVertexBuffers} must be issued, {@code false} if elided.
     */
    public boolean shouldBindVertexBuffer(int slot, long vkBuffer, long offset) {
        if (slot < 0 || slot >= MAX_VERTEX_SLOTS) {
            return true;
        }
        if (vkBuffer != 0L && this.boundVertexBuffers[slot] == vkBuffer && this.boundVertexOffsets[slot] == offset) {
            elidedVertexBinds++;
            return false;
        }
        this.boundVertexBuffers[slot] = vkBuffer;
        this.boundVertexOffsets[slot] = offset;
        return true;
    }

    /**
     * Returns {@code true} if {@code vkCmdBindIndexBuffer} must be issued, {@code false} if elided.
     */
    public boolean shouldBindIndexBuffer(long vkBuffer, int vkIndexType) {
        if (vkBuffer != 0L && this.boundIndexBuffer == vkBuffer && this.boundIndexType == vkIndexType) {
            elidedIndexBinds++;
            return false;
        }
        this.boundIndexBuffer = vkBuffer;
        this.boundIndexType = vkIndexType;
        return true;
    }

    /**
     * Returns {@code true} if {@code vkCmdSetScissor} must be issued, {@code false} if elided.
     */
    public boolean shouldSetScissor(int x, int y, int w, int h) {
        if (this.scissorValid && this.scissorX == x && this.scissorY == y && this.scissorW == w && this.scissorH == h) {
            elidedScissorSets++;
            return false;
        }
        this.scissorValid = true;
        this.scissorX = x;
        this.scissorY = y;
        this.scissorW = w;
        this.scissorH = h;
        return true;
    }

    /**
     * Records a uniform/storage buffer descriptor binding. Returns {@code true} if state changed.
     */
    public boolean updateBufferBinding(int binding, long vkBuffer, long offset, long length) {
        if (binding < 0 || binding >= MAX_TRACKED_BINDINGS) {
            overflowDirty = true;
            return true;
        }
        long bit = 1L << binding;
        if (descKind[binding] == DESC_BUFFER
                && descA[binding] == vkBuffer
                && descB[binding] == offset
                && descC[binding] == length
                && (dirtyBindingMask & bit) == 0L) {
            elidedDescriptorUpdates++;
            return false;
        }
        descKind[binding] = DESC_BUFFER;
        descA[binding] = vkBuffer;
        descB[binding] = offset;
        descC[binding] = length;
        dirtyBindingMask |= bit;
        texelDirtyMask &= ~bit;
        return true;
    }

    /**
     * Records a combined image sampler descriptor binding. Returns {@code true} if state changed.
     */
    public boolean updateSamplerBinding(int binding, long vkImageView, long vkSampler) {
        if (binding < 0 || binding >= MAX_TRACKED_BINDINGS) {
            overflowDirty = true;
            return true;
        }
        long bit = 1L << binding;
        if (descKind[binding] == DESC_SAMPLER
                && descA[binding] == vkImageView
                && descB[binding] == vkSampler
                && (dirtyBindingMask & bit) == 0L) {
            elidedDescriptorUpdates++;
            return false;
        }
        descKind[binding] = DESC_SAMPLER;
        descA[binding] = vkImageView;
        descB[binding] = vkSampler;
        descC[binding] = 0L;
        dirtyBindingMask |= bit;
        texelDirtyMask &= ~bit;
        return true;
    }

    /**
     * Records a texel buffer descriptor binding. Always marks texelDirtyMask so texel-view caching hooks run.
     */
    public boolean updateTexelBinding(int binding, long vkBuffer, long offset, long length) {
        if (binding < 0 || binding >= MAX_TRACKED_BINDINGS) {
            overflowDirty = true;
            return true;
        }
        long bit = 1L << binding;
        if (descKind[binding] == DESC_TEXEL
                && descA[binding] == vkBuffer
                && descB[binding] == offset
                && descC[binding] == length
                && (dirtyBindingMask & bit) == 0L) {
            elidedDescriptorUpdates++;
            return false;
        }
        descKind[binding] = DESC_TEXEL;
        descA[binding] = vkBuffer;
        descB[binding] = offset;
        descC[binding] = length;
        dirtyBindingMask |= bit;
        texelDirtyMask |= bit;
        return true;
    }

    /**
     * Returns whether any descriptor in {@code activeBindingCount} bindings is currently dirty.
     */
    public boolean hasDirtyDescriptors(int activeBindingCount) {
        if (overflowDirty || activeBindingCount > MAX_TRACKED_BINDINGS) {
            return true;
        }
        long validMask = activeBindingCount >= 64 ? ~0L : ((1L << activeBindingCount) - 1L);
        boolean dirty = (dirtyBindingMask & validMask) != 0L;
        if (!dirty) {
            elidedDescriptorPushes++;
        }
        return dirty;
    }

    public boolean hasDirtyTexelDescriptors(int activeBindingCount) {
        if (overflowDirty || activeBindingCount > MAX_TRACKED_BINDINGS) {
            return true;
        }
        long validMask = activeBindingCount >= 64 ? ~0L : ((1L << activeBindingCount) - 1L);
        return (texelDirtyMask & validMask) != 0L;
    }

    public long dirtyBindingMask(int activeBindingCount) {
        if (activeBindingCount >= 64) {
            return dirtyBindingMask;
        }
        return dirtyBindingMask & ((1L << activeBindingCount) - 1L);
    }

    public void markDescriptorsPushed() {
        this.dirtyBindingMask = 0L;
        this.texelDirtyMask = 0L;
        this.overflowDirty = false;
    }

    public long boundPipeline() { return boundPipeline; }
    public long boundPipelineLayout() { return boundPipelineLayout; }
    public long boundIndexBuffer() { return boundIndexBuffer; }
    public int boundIndexType() { return boundIndexType; }
    public boolean isScissorValid() { return scissorValid; }
    public long elidedPipelineBinds() { return elidedPipelineBinds; }
    public long elidedVertexBinds() { return elidedVertexBinds; }
    public long elidedIndexBinds() { return elidedIndexBinds; }
    public long elidedScissorSets() { return elidedScissorSets; }
    public long elidedDescriptorUpdates() { return elidedDescriptorUpdates; }
    public long elidedDescriptorPushes() { return elidedDescriptorPushes; }
}
