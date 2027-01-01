package org.aurora.borealium.vk2;

import java.util.Arrays;

/**
 * Pure-Java state machine for dynamic rendering pass suspension and continuation
 * (TBDR render-pass coalescing).
 *
 * <p>Instead of ending dynamic rendering at every {@code VulkanCommandEncoder.submitRenderPass()}
 * boundary and relying on driver-side pass merge (which Honeykrisp refuses on
 * {@code VK_IMAGE_LAYOUT_GENERAL}, {@code vkCmdDrawIndexedIndirect}, or intervening copy streams),
 * eligible passes remain physically open on the active {@code VkCommandBuffer} until either:
 * <ul>
 *   <li>The next {@code createRenderPass()} targets identical attachments and {@code renderArea}
 *       with no color clear (optional depth clear is executed in-pass via
 *       {@code vkCmdClearAttachments}), continuing the same on-chip TBDR tile pass with zero
 *       tile-SRAM flush/reload; or</li>
 *   <li>Any incompatible pass, non-pass command ({@code writeToBuffer}, texture copy/clear,
 *       compute, swapchain blit, timestamp), or {@code endCommandBuffer()} arrives, which cleanly
 *       ends the suspended dynamic render pass first.</li>
 * </ul>
 */
public final class RenderPassCoalescer {
    private boolean suspended = false;
    private boolean endingSuspended = false;
    private boolean openPassContinued = false;

    private long cbAddr = 0L;
    private long[] colorViews = new long[8];
    private long[] colorImages = new long[8];
    private int colorCount = 0;
    private long depthView = 0L;
    private long depthImage = 0L;
    private boolean depthStoreDontCare = false;
    private boolean depthStoreDontCareCoalesceable = false;

    private int areaX = 0;
    private int areaY = 0;
    private int areaWidth = 0;
    private int areaHeight = 0;
    private int outputWidth = 0;
    private int outputHeight = 0;

    private Object suspendedLabel = null;

    public RenderPassCoalescer() {
    }

    public boolean hasSuspendedPass() {
        return suspended;
    }

    public boolean isEndingSuspendedPass() {
        return endingSuspended;
    }

    /**
     * Returns {@code true} when the currently open hardware dynamic render pass has already
     * absorbed at least one prior logical {@code submitRenderPass()} boundary without an
     * intervening {@code vkCmdEndRendering}.
     */
    public boolean isOpenPassContinued() {
        return openPassContinued;
    }

    public void clearOpenPassContinued() {
        openPassContinued = false;
    }

    public long cbAddr() {
        return cbAddr;
    }

    public long[] colorImages() {
        return colorImages;
    }

    public int colorCount() {
        return colorCount;
    }

    public long depthView() {
        return depthView;
    }

    public long depthImage() {
        return depthImage;
    }

    public boolean depthStoreDontCare() {
        return depthStoreDontCare;
    }

    public boolean depthStoreDontCareCoalesceable() {
        return depthStoreDontCareCoalesceable;
    }

    public int areaX() {
        return areaX;
    }

    public int areaY() {
        return areaY;
    }

    public int areaWidth() {
        return areaWidth;
    }

    public int areaHeight() {
        return areaHeight;
    }

    public int outputWidth() {
        return outputWidth;
    }

    public int outputHeight() {
        return outputHeight;
    }

    public Object suspendedLabel() {
        return suspendedLabel;
    }

    private void ensureCapacity(int count) {
        if (count <= colorViews.length) {
            return;
        }
        int newCap = Math.max(count, colorViews.length * 2);
        colorViews = Arrays.copyOf(colorViews, newCap);
        colorImages = Arrays.copyOf(colorImages, newCap);
    }

    /**
     * Suspends the currently open hardware dynamic render pass at {@code submitRenderPass()}.
     */
    public void suspend(
            long cbAddr,
            long[] colorViews,
            long[] colorImages,
            int colorCount,
            long depthView,
            long depthImage,
            int areaX,
            int areaY,
            int areaWidth,
            int areaHeight,
            int outputWidth,
            int outputHeight,
            Object label) {
        suspend(
                cbAddr,
                colorViews,
                colorImages,
                colorCount,
                depthView,
                depthImage,
                false,
                false,
                areaX,
                areaY,
                areaWidth,
                areaHeight,
                outputWidth,
                outputHeight,
                label);
    }

    /**
     * Suspends the currently open hardware dynamic render pass at {@code submitRenderPass()},
     * preserving ephemeral depth {@code STORE_OP_DONT_CARE} state across logical continuations.
     */
    public void suspend(
            long cbAddr,
            long[] colorViews,
            long[] colorImages,
            int colorCount,
            long depthView,
            long depthImage,
            boolean depthStoreDontCare,
            boolean depthStoreDontCareCoalesceable,
            int areaX,
            int areaY,
            int areaWidth,
            int areaHeight,
            int outputWidth,
            int outputHeight,
            Object label) {
        ensureCapacity(colorCount);
        this.cbAddr = cbAddr;
        this.colorCount = colorCount;
        for (int i = 0; i < colorCount; i++) {
            this.colorViews[i] = colorViews != null ? colorViews[i] : 0L;
            this.colorImages[i] = colorImages != null ? colorImages[i] : 0L;
        }
        this.depthView = depthView;
        this.depthImage = depthImage;
        this.depthStoreDontCare = depthStoreDontCare;
        this.depthStoreDontCareCoalesceable = depthStoreDontCareCoalesceable;
        this.areaX = areaX;
        this.areaY = areaY;
        this.areaWidth = areaWidth;
        this.areaHeight = areaHeight;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.suspendedLabel = label;
        this.suspended = true;
        this.endingSuspended = false;
    }

    /**
     * Fast check used by GUI depth elision: returns {@code true} iff a single-color suspended
     * pass is currently open with the exact {@code (colorView, depthView)} handles, meaning
     * keeping {@code depthView} attached (without clearing it) lets the GUI pass merge into
     * the open pass instead of splitting and flushing/reloading the full color buffer.
     */
    public boolean matchesSuspendedSingleColorWithDepth(long colorViewHandle, long depthViewHandle) {
        return suspended
                && !endingSuspended
                && colorViewHandle != 0L
                && depthViewHandle != 0L
                && colorCount == 1
                && colorViews[0] == colorViewHandle
                && depthView == depthViewHandle;
    }

    /**
     * Evaluates whether a new {@code createRenderPass()} call can continue the currently
     * suspended hardware dynamic render pass without calling {@code vkCmdEndRendering} /
     * {@code vkCmdBeginRendering}.
     */
    public boolean canContinue(
            long currentCbAddr,
            long[] newColorViews,
            int newColorCount,
            boolean anyColorClearOrDeferred,
            long newDepthView,
            int newAreaX,
            int newAreaY,
            int newAreaWidth,
            int newAreaHeight,
            int newOutWidth,
            int newOutHeight,
            boolean hasPendingTransfers,
            boolean depthOverrideOrDisallowedClear) {
        if (!suspended || endingSuspended || !VulkanFastPathConfig.isRenderPassCoalescingEnabled()) {
            return false;
        }
        if (currentCbAddr == 0L || currentCbAddr != this.cbAddr) {
            return false;
        }
        if (anyColorClearOrDeferred || hasPendingTransfers || depthOverrideOrDisallowedClear) {
            return false;
        }
        if (newAreaX != this.areaX
                || newAreaY != this.areaY
                || newAreaWidth != this.areaWidth
                || newAreaHeight != this.areaHeight
                || newOutWidth != this.outputWidth
                || newOutHeight != this.outputHeight) {
            return false;
        }
        if (newColorCount != this.colorCount || newDepthView != this.depthView) {
            return false;
        }
        for (int i = 0; i < newColorCount; i++) {
            long view = newColorViews != null ? newColorViews[i] : 0L;
            if (view != this.colorViews[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} when continuing a suspended dynamic render pass must flush buffered
     * off-heap FFM commands before issuing raw Vulkan calls ({@code vkCmdClearAttachments},
     * debug group markers, or GPU checkpoints). When all three are {@code false}, buffered FFM
     * commands remain in the stream across the coalesced pass boundary so consecutive sub-passes
     * batch into a single Panama FFM flush.
     */
    public static boolean needsFlushOnContinuation(
            boolean explicitDepthClear,
            boolean debugGroupsEnabled,
            boolean checkpointsEnabled) {
        return explicitDepthClear || debugGroupsEnabled || checkpointsEnabled;
    }

    /**
     * Transitions the suspended pass back to active (continued) state and returns the previous
     * pass's debug/checkpoint label so the caller can close the prior logical debug group.
     */
    public Object consumeContinuation() {
        Object prevLabel = this.suspendedLabel;
        this.suspendedLabel = null;
        this.suspended = false;
        this.endingSuspended = false;
        this.openPassContinued = true;
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_RENDER_PASSES_MERGED.incrementAndGet();
        }
        return prevLabel;
    }

    /**
     * Enters the re-entrancy-guarded suspended-pass close sequence.
     *
     * @return {@code true} if the caller now owns closing the suspended pass; {@code false} if
     *         no pass is suspended or another frame on the call stack is already closing it.
     */
    public boolean beginEndingSuspended() {
        if (!suspended || endingSuspended) {
            return false;
        }
        endingSuspended = true;
        return true;
    }

    /**
     * Completes the suspended-pass close sequence and resets all suspended state.
     */
    public void finishEndingSuspended() {
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_RENDER_PASSES_SPLIT.incrementAndGet();
        }
        reset();
    }

    /**
     * Unconditionally clears all suspended/continued tracking state (used on encoder destroy
     * or hard reset).
     */
    public void reset() {
        suspended = false;
        endingSuspended = false;
        openPassContinued = false;
        cbAddr = 0L;
        Arrays.fill(colorViews, 0, colorCount, 0L);
        Arrays.fill(colorImages, 0, colorCount, 0L);
        colorCount = 0;
        depthView = 0L;
        depthImage = 0L;
        depthStoreDontCare = false;
        depthStoreDontCareCoalesceable = false;
        areaX = 0;
        areaY = 0;
        areaWidth = 0;
        areaHeight = 0;
        outputWidth = 0;
        outputHeight = 0;
        suspendedLabel = null;
    }
}
