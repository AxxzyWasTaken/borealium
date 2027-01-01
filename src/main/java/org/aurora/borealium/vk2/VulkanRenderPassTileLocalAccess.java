package org.aurora.borealium.vk2;

/**
 * Duck-interface implemented by {@code VulkanRenderPass} via Mixin to track active
 * tile-local OIT accumulate mode, redirect {@code vkCmdBindPipeline} to the 2-attachment
 * {@code tileLocalOitWithDepthPipeline}, and catch forbidden non-local self-attachment reads.
 */
public interface VulkanRenderPassTileLocalAccess {
    void vk2$enterTileLocalOitMode(long mainColorImage, long transientAccumImage);

    boolean vk2$isTileLocalOitMode();

    void vk2$markTileLocalOitPipelineMissing();

    default void vk2$recycleUniformList() {
    }

    /** Bound pipeline debug name for opt-in {@code -Dborealium.benchTelemetry=true} diagnostics. */
    default String vk2$debugPipelineName() {
        return null;
    }

    /** Render-pass debug label for opt-in {@code -Dborealium.benchTelemetry=true} diagnostics. */
    default String vk2$debugPassLabel() {
        return null;
    }
}
