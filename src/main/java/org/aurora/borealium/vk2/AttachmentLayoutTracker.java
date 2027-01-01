package org.aurora.borealium.vk2;

import java.util.Arrays;

/**
 * Per-command-buffer Vulkan image layout tracker for single-mip, single-layer, non-stencil
 * color and depth render targets.
 *
 * <p>RenderPearl initializes every texture to {@code VK_IMAGE_LAYOUT_GENERAL} and keeps it
 * there permanently. On Mesa Honeykrisp (Apple AGX TBDR), {@code VK_IMAGE_LAYOUT_GENERAL}
 * disables fast deferred clear absorption ({@code HK_DEFERRED_CLEAR_LOAD_AND_FILL}) and fails
 * {@code hk_pass_merge_layout_excludes_descriptors()} whenever a real pass split occurs.</p>
 *
 * <p>Whenever a single-mip, single-layer, non-stencil attachment enters a render pass with
 * full-image coverage and {@code LOAD_OP_CLEAR} or {@code LOAD_OP_DONT_CARE}, this tracker
 * promotes it via {@code VK_IMAGE_LAYOUT_UNDEFINED -> COLOR_ATTACHMENT_OPTIMAL} (or
 * {@code DEPTH_STENCIL_ATTACHMENT_OPTIMAL}) and keeps it in that optimal layout across
 * subsequent {@code LOAD_OP_LOAD} passes within the same command buffer. Any sampled read,
 * texture transfer, standalone clear, swapchain blit, compute dispatch, or
 * {@code endCommandBuffer()} transitions the image cleanly back to
 * {@code VK_IMAGE_LAYOUT_GENERAL}, preserving RenderPearl's global layout invariant across
 * command-buffer and submission boundaries.</p>
 */
public final class AttachmentLayoutTracker {
    public static final int VK_IMAGE_LAYOUT_UNDEFINED = 0;
    public static final int VK_IMAGE_LAYOUT_GENERAL = 1;
    public static final int VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL = 2;
    public static final int VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL = 3;

    public static final int VK_IMAGE_ASPECT_COLOR_BIT = 0x0000_0001;
    public static final int VK_IMAGE_ASPECT_DEPTH_BIT = 0x0000_0002;

    private static final int INITIAL_CAPACITY = 32;

    private long[] images = new long[INITIAL_CAPACITY];
    private int[] layouts = new int[INITIAL_CAPACITY];
    private int[] aspectMasks = new int[INITIAL_CAPACITY];
    private int[] mipLevels = new int[INITIAL_CAPACITY];
    private int[] layerCounts = new int[INITIAL_CAPACITY];
    private boolean[] discardedAcrossCb = new boolean[INITIAL_CAPACITY];
    private int count = 0;

    // Zero-allocation scratch output populated by decideLayoutForAttachment / releaseToGeneral
    private boolean lastNeedsTransition = false;
    private boolean lastFromAcquiredUndefined = false;
    private int lastOldLayout = VK_IMAGE_LAYOUT_GENERAL;
    private int lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
    private int lastAspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    private int lastMipLevels = 1;
    private int lastLayerCount = 1;

    public AttachmentLayoutTracker() {
    }

    public boolean isEmpty() {
        return count == 0;
    }

    public int trackedCount() {
        return count;
    }

    public boolean lastNeedsTransition() {
        return lastNeedsTransition;
    }

    public boolean lastFromAcquiredUndefined() {
        return lastFromAcquiredUndefined;
    }

    public int lastOldLayout() {
        return lastOldLayout;
    }

    public int lastNewLayout() {
        return lastNewLayout;
    }

    public int lastAspectMask() {
        return lastAspectMask;
    }

    public int lastMipLevels() {
        return lastMipLevels;
    }

    public int lastLayerCount() {
        return lastLayerCount;
    }

    public long imageAt(int index) {
        return images[index];
    }

    public int layoutAt(int index) {
        return layouts[index];
    }

    public int aspectMaskAt(int index) {
        return aspectMasks[index];
    }

    public int mipLevelsAt(int index) {
        return mipLevels[index];
    }

    public int layerCountAt(int index) {
        return layerCounts[index];
    }

    public boolean isDiscardedAcrossCb(int index) {
        return discardedAcrossCb[index];
    }

    public boolean isDiscardedAcrossCbImage(long vkImage) {
        int idx = indexOf(vkImage);
        return idx >= 0 && discardedAcrossCb[idx];
    }

    public boolean isPendingUndefinedAt(int index) {
        return index >= 0 && index < count && layouts[index] == VK_IMAGE_LAYOUT_UNDEFINED;
    }

    public boolean isPendingUndefined(long vkImage) {
        int idx = indexOf(vkImage);
        return idx >= 0 && layouts[idx] == VK_IMAGE_LAYOUT_UNDEFINED;
    }

    /**
     * Records a freshly acquired single-mip, single-layer swapchain image whose current Vulkan
     * layout is {@code VK_IMAGE_LAYOUT_UNDEFINED} (synchronized by the acquire semaphore at
     * {@code VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT}).
     *
     * <p>Deferring the initial transition lets the first render pass fuse
     * {@code UNDEFINED -> COLOR_ATTACHMENT_OPTIMAL} (or {@code UNDEFINED -> GENERAL} on fallback)
     * directly into its pass-start barrier batch, eliminating the redundant intermediate
     * {@code UNDEFINED -> GENERAL} barrier on every direct-swapchain frame.</p>
     */
    public void markAcquiredUndefined(long vkImage) {
        if (vkImage == 0L) {
            return;
        }
        int idx = indexOf(vkImage);
        if (idx >= 0) {
            layouts[idx] = VK_IMAGE_LAYOUT_UNDEFINED;
            aspectMasks[idx] = VK_IMAGE_ASPECT_COLOR_BIT;
            mipLevels[idx] = 1;
            layerCounts[idx] = 1;
            discardedAcrossCb[idx] = false;
            return;
        }
        ensureCapacity(count + 1);
        images[count] = vkImage;
        layouts[count] = VK_IMAGE_LAYOUT_UNDEFINED;
        aspectMasks[count] = VK_IMAGE_ASPECT_COLOR_BIT;
        mipLevels[count] = 1;
        layerCounts[count] = 1;
        discardedAcrossCb[count] = false;
        count++;
    }

    private int indexOf(long vkImage) {
        if (vkImage == 0L) {
            return -1;
        }
        for (int i = 0; i < count; i++) {
            if (images[i] == vkImage) {
                return i;
            }
        }
        return -1;
    }

    private void ensureCapacity(int needed) {
        if (needed <= images.length) {
            return;
        }
        int newCap = Math.max(needed, images.length * 2);
        images = Arrays.copyOf(images, newCap);
        layouts = Arrays.copyOf(layouts, newCap);
        aspectMasks = Arrays.copyOf(aspectMasks, newCap);
        mipLevels = Arrays.copyOf(mipLevels, newCap);
        layerCounts = Arrays.copyOf(layerCounts, newCap);
        discardedAcrossCb = Arrays.copyOf(discardedAcrossCb, newCap);
    }

    /**
     * Returns the current Vulkan layout for {@code vkImage} ({@code COLOR_ATTACHMENT_OPTIMAL},
     * {@code DEPTH_STENCIL_ATTACHMENT_OPTIMAL}, or pending-acquire {@code UNDEFINED} if tracked,
     * else {@code GENERAL}).
     */
    public int currentLayout(long vkImage) {
        int idx = indexOf(vkImage);
        return idx >= 0 ? layouts[idx] : VK_IMAGE_LAYOUT_GENERAL;
    }

    public boolean isOptimal(long vkImage) {
        int idx = indexOf(vkImage);
        return idx >= 0 && layouts[idx] != VK_IMAGE_LAYOUT_UNDEFINED;
    }

    /**
     * Returns {@code true} iff {@code vkImage} is currently tracked in a non-{@code GENERAL}
     * layout (either an optimal attachment layout or a deferred-acquire {@code UNDEFINED} state)
     * and therefore requires a transition to {@code GENERAL} before sampled/transfer/compute use.
     */
    public boolean needsGeneralRelease(long vkImage) {
        return indexOf(vkImage) >= 0;
    }

    /**
     * Chooses the attachment layout for an upcoming {@code vkCmdBeginRendering}.
     *
     * <p>If the image is already tracked in an optimal layout, returns that layout with
     * {@link #lastNeedsTransition()} == {@code false}. Otherwise, if optimal attachment layouts
     * are enabled and the entire single-mip, single-layer, non-stencil image is being cleared or
     * discarded ({@code loadOpClearOrDontCare && fullImageCoverage}), promotes it via
     * {@code UNDEFINED -> OPTIMAL} and sets {@link #lastNeedsTransition()} == {@code true}.</p>
     */
    public int decideLayoutForAttachment(
            long vkImage,
            boolean isDepth,
            boolean loadOpClearOrDontCare,
            boolean fullImageCoverage,
            int imageMipLevels,
            int imageLayerCount,
            boolean hasStencil) {
        lastNeedsTransition = false;
        lastFromAcquiredUndefined = false;
        if (vkImage == 0L) {
            lastOldLayout = VK_IMAGE_LAYOUT_GENERAL;
            lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
            return VK_IMAGE_LAYOUT_GENERAL;
        }
        int idx = indexOf(vkImage);
        if (idx >= 0) {
            int tracked = layouts[idx];
            if (tracked == VK_IMAGE_LAYOUT_UNDEFINED) {
                int aspect = aspectMasks[idx];
                int mips = mipLevels[idx];
                int layers = layerCounts[idx];
                lastFromAcquiredUndefined = true;
                if (!isDepth
                        && VulkanFastPathConfig.isOptimalAttachmentLayoutsEnabled()
                        && loadOpClearOrDontCare
                        && fullImageCoverage
                        && imageMipLevels == 1
                        && imageLayerCount == 1
                        && !hasStencil) {
                    layouts[idx] = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                    discardedAcrossCb[idx] = false;
                    lastNeedsTransition = true;
                    lastOldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
                    lastNewLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                    lastAspectMask = aspect;
                    lastMipLevels = mips;
                    lastLayerCount = layers;
                    if (VulkanFastPathConfig.statsEnabled) {
                        VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.incrementAndGet();
                    }
                    return VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                }
                // Non-optimal first pass (optimal layouts disabled, partial coverage, or LOAD_OP_LOAD):
                // drop from tracking and emit a single UNDEFINED -> GENERAL transition.
                swapRemove(idx);
                lastNeedsTransition = true;
                lastOldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
                lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
                lastAspectMask = aspect;
                lastMipLevels = mips;
                lastLayerCount = layers;
                return VK_IMAGE_LAYOUT_GENERAL;
            }
            if (discardedAcrossCb[idx]) {
                int aspect = aspectMasks[idx];
                int mips = mipLevels[idx];
                int layers = layerCounts[idx];
                if (VulkanFastPathConfig.isOptimalAttachmentLayoutsEnabled()
                        && loadOpClearOrDontCare
                        && fullImageCoverage
                        && imageMipLevels == 1
                        && imageLayerCount == 1
                        && !hasStencil) {
                    discardedAcrossCb[idx] = false;
                    lastNeedsTransition = true;
                    lastOldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
                    lastNewLayout = tracked;
                    lastAspectMask = aspect;
                    lastMipLevels = mips;
                    lastLayerCount = layers;
                    if (VulkanFastPathConfig.statsEnabled) {
                        VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.incrementAndGet();
                    }
                    return tracked;
                }
                // Fallback path (e.g. optimal layouts disabled, GPU-driven active, partial coverage,
                // or LOAD_OP_LOAD): transition back to GENERAL and drop from optimal tracking so
                // RenderPearl's GENERAL layout invariant stays 100% valid.
                swapRemove(idx);
                lastNeedsTransition = true;
                lastOldLayout = loadOpClearOrDontCare ? VK_IMAGE_LAYOUT_UNDEFINED : tracked;
                lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
                lastAspectMask = aspect;
                lastMipLevels = mips;
                lastLayerCount = layers;
                return VK_IMAGE_LAYOUT_GENERAL;
            }
            lastOldLayout = tracked;
            lastNewLayout = tracked;
            lastAspectMask = aspectMasks[idx];
            lastMipLevels = mipLevels[idx];
            lastLayerCount = layerCounts[idx];
            return tracked;
        }
        if (!VulkanFastPathConfig.isOptimalAttachmentLayoutsEnabled()
                || !loadOpClearOrDontCare
                || !fullImageCoverage
                || imageMipLevels != 1
                || imageLayerCount != 1
                || hasStencil) {
            lastOldLayout = VK_IMAGE_LAYOUT_GENERAL;
            lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
            return VK_IMAGE_LAYOUT_GENERAL;
        }

        int targetLayout = isDepth
                ? VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        int aspect = isDepth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;

        ensureCapacity(count + 1);
        images[count] = vkImage;
        layouts[count] = targetLayout;
        aspectMasks[count] = aspect;
        mipLevels[count] = 1;
        layerCounts[count] = 1;
        discardedAcrossCb[count] = false;
        count++;

        lastNeedsTransition = true;
        lastOldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        lastNewLayout = targetLayout;
        lastAspectMask = aspect;
        lastMipLevels = 1;
        lastLayerCount = 1;
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.incrementAndGet();
        }
        return targetLayout;
    }

    /**
     * Releases a single tracked image back to {@code VK_IMAGE_LAYOUT_GENERAL}.
     *
     * @return {@code true} if the image was in an optimal layout and the caller must emit an
     *         image memory barrier from {@link #lastOldLayout()} to
     *         {@link #VK_IMAGE_LAYOUT_GENERAL}; {@code false} if already in {@code GENERAL}.
     */
    public boolean releaseToGeneral(long vkImage) {
        int idx = indexOf(vkImage);
        if (idx < 0) {
            lastNeedsTransition = false;
            lastFromAcquiredUndefined = false;
            lastOldLayout = VK_IMAGE_LAYOUT_GENERAL;
            lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
            return false;
        }
        lastNeedsTransition = true;
        lastFromAcquiredUndefined = (layouts[idx] == VK_IMAGE_LAYOUT_UNDEFINED);
        lastOldLayout = discardedAcrossCb[idx] ? VK_IMAGE_LAYOUT_UNDEFINED : layouts[idx];
        lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
        lastAspectMask = aspectMasks[idx];
        lastMipLevels = mipLevels[idx];
        lastLayerCount = layerCounts[idx];

        swapRemove(idx);
        return true;
    }

    /**
     * Returns {@code true} if the tracked entry at {@code index} is a discarded ephemeral depth
     * attachment (or already retained as discarded from an earlier CB) whose end-of-CB
     * {@code DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> GENERAL} barrier should be elided.
     */
    public boolean shouldElideOnEndCb(int index, long discardedMainDepthImage, boolean elideEnabled) {
        if (!elideEnabled || index < 0 || index >= count) {
            return false;
        }
        if (discardedAcrossCb[index]) {
            return true;
        }
        return discardedMainDepthImage != 0L
                && images[index] == discardedMainDepthImage
                && layouts[index] == VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
    }

    /**
     * Commits end-of-CB release state: removes every entry that was transitioned to
     * {@code GENERAL} and retains any elided discarded ephemeral depth entry marked with
     * {@code discardedAcrossCb = true} so the next frame transitions cleanly from
     * {@code UNDEFINED} (or back to {@code GENERAL} on any fallback path).
     */
    public void finishEndOfCbRelease(long discardedMainDepthImage, boolean elideEnabled) {
        if (!elideEnabled) {
            clear();
            return;
        }
        for (int i = count - 1; i >= 0; i--) {
            if (shouldElideOnEndCb(i, discardedMainDepthImage, true)) {
                if (!discardedAcrossCb[i] && VulkanFastPathConfig.statsEnabled) {
                    VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.incrementAndGet();
                }
                discardedAcrossCb[i] = true;
            } else {
                swapRemove(i);
            }
        }
        lastNeedsTransition = false;
        lastFromAcquiredUndefined = false;
        lastOldLayout = VK_IMAGE_LAYOUT_GENERAL;
        lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
    }

    /**
     * Removes any cross-CB discarded entry whose image handle no longer matches the live
     * {@code mainDepth} handle (for example after a window resize recreates {@code mainDepth}),
     * preventing barriers from ever referencing a destroyed {@code VkImage}.
     */
    public void pruneDiscardedNotMatching(long liveMainDepthImage) {
        for (int i = count - 1; i >= 0; i--) {
            if (discardedAcrossCb[i] && images[i] != liveMainDepthImage) {
                swapRemove(i);
            }
        }
    }

    /**
     * Removes a tracked image without emitting a barrier (e.g., if discarded).
     */
    public void discardImage(long vkImage) {
        int idx = indexOf(vkImage);
        if (idx < 0) {
            return;
        }
        swapRemove(idx);
    }

    private void swapRemove(int idx) {
        int last = count - 1;
        if (idx != last) {
            images[idx] = images[last];
            layouts[idx] = layouts[last];
            aspectMasks[idx] = aspectMasks[last];
            mipLevels[idx] = mipLevels[last];
            layerCounts[idx] = layerCounts[last];
            discardedAcrossCb[idx] = discardedAcrossCb[last];
        }
        images[last] = 0L;
        discardedAcrossCb[last] = false;
        count = last;
    }

    /**
     * Clears all tracked entries after a batched {@code releaseAllToGeneral} or command-buffer reset.
     */
    public void clear() {
        Arrays.fill(images, 0, count, 0L);
        Arrays.fill(discardedAcrossCb, 0, count, false);
        count = 0;
        lastNeedsTransition = false;
        lastFromAcquiredUndefined = false;
        lastOldLayout = VK_IMAGE_LAYOUT_GENERAL;
        lastNewLayout = VK_IMAGE_LAYOUT_GENERAL;
    }
}
