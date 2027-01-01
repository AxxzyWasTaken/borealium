package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.aurora.borealium.uma2.RenderPassStateTracker;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Duck-interface implemented by {@code VulkanCommandEncoder} via Mixin to
 * coordinate deferred clear fusion, ephemeral attachment overrides, scoped
 * Vulkan barriers, and mid-pass visibility guards across mixins.
 */
public interface VulkanCommandEncoderVk2Access {
    boolean vk2$hasDynamicRendering();

    void vk2$hintNextPassDepthLoadDontCare();

    void vk2$hintNextPassDepthStoreDontCare();

    void vk2$clearDepthOpOverrides();

    void vk2$flushPendingClearForImage(long vkImage);

    void vk2$flushBeforeCompute();

    void vk2$flushBeforeSwapchainBlit(long srcImage);

    void vk2$recordBufferRead(long vkBuffer);

    void vk2$recordImageSampled(long vkImage);

    void vk2$ensureSampledImageReadyInsidePass(long vkImage);

    void vk2$resetFastPathTrackers();

    void vk2$armNextPassTileLocalOit(TileLocalOitPassRequest request);

    void vk2$clearPendingTileLocalOitArm();

    boolean vk2$isTileLocalOitPassActive();

    void vk2$markTileLocalOitReadyForComposite();

    void vk2$abortTileLocalOitPass(String reason);

    /**
     * Outcome of the most recent tile-local OIT pass attempt:
     * {@code 0 = NOT_ENTERED} (normal 1-att pass ran),
     * {@code 1 = COMPOSITED} (merged in-tile pass completed),
     * {@code 2 = ABORTED_MID_PASS} (entered tile-local mode then aborted; caller must clear
     * {@code accumulate} and re-run standard {@code ACCUMULATE + OIT_COMPOSITE}).
     */
    int vk2$consumeLastPassTileLocalOitOutcome();

    NativeCommandStreamEncoder vk2$commandStream();

    void vk2$flushCommandStream();

    default void vk2$endSuspendedRenderPass() {
    }

    default boolean vk2$canMergeWithSuspendedPass(GpuTextureView colorView, GpuTextureView depthView) {
        return false;
    }

    default CommandBufferStateCache vk2$stateCache() {
        return null;
    }

    default void vk2$invalidateCommandBufferState() {
    }

    default void vk2$executeTransientFirst(VkCommandBuffer cb) {
    }

    /** The clear fusion and scoped barriers that direct-to-swapchain rendering builds on are live. */
    default boolean vk2$canRenderDirect() {
        return false;
    }

    /** Dynamic rendering, clear fusion, and scoped barriers are live for ephemeral mainDepth. */
    default boolean vk2$canUseEphemeralMainDepth() {
        return false;
    }

    /**
     * Ends the swapchain passes of a direct frame, moves the image to the present layout and signals
     * {@code presentSemaphore}. With {@code 0} the image is left ready to be overwritten by a blit.
     */
    default void vk2$finishDirectFrame(long presentSemaphore) {
    }

    default long vk2$currentSubmitIndex() {
        return 0L;
    }

    default long vk2$completedSubmitIndex() {
        return 0L;
    }

    /**
     * Drops any retained cross-CB discarded {@code mainDepth} layout entry whose handle no longer
     * matches the current frame's live {@code mainDepth} image (e.g. after a window resize).
     */
    default void vk2$pruneDiscardedMainDepth(long liveMainDepthImage) {
    }

    default RenderPassStateTracker vk2$borrowStateTracker() {
        return new RenderPassStateTracker();
    }

    default void vk2$releaseStateTracker(RenderPassStateTracker tracker) {
    }
}
