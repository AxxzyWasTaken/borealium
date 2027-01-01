package org.aurora.borealium.vk2;

/**
 * Duck-interface implemented by {@code VulkanRenderPipeline} via Mixin to store
 * the narrowed push-constant {@code VkShaderStageFlags} mask computed at pipeline
 * layout creation so {@code VulkanRenderPass.pushConstants()} uses the exact same mask.
 */
public interface VulkanRenderPipelineVk2Access {
    int vk2$pushConstantStageFlags();

    void vk2$setPushConstantStageFlags(int stageFlags);

    long vk2$tileLocalOitWithDepthPipeline();

    void vk2$setTileLocalOitWithDepthPipeline(long pipeline);

    /**
     * Variant for a mirrored pass on the swapchain image: swapchain color format and inverted
     * {@code frontFace}. Returns {@code 0} if there is none.
     */
    long vk2$directPipeline(boolean hasDepth);

    /** {@link SpirvScreenSpaceScanner} flags of the fragment shader. */
    int vk2$directShaderFlags();

    void vk2$setDirectPipelines(long withDepth, long withoutDepth, int format, int shaderFlags);

    /** Debug name from {@code BackendRenderPipeline.CreateInfo#name()} for opt-in telemetry. */
    default String vk2$debugName() {
        return null;
    }

    default void vk2$setDebugName(String name) {
    }

    /**
     * Collision-free Vulkan §14.2.2 set-0 pipeline-layout compatibility key from
     * {@link CommandBufferStateCache#computeSet0CompatKey}, or {@code 0L} to require exact
     * {@code VkPipelineLayout} handle equality.
     */
    default long vk2$set0LayoutCompatKey() {
        return 0L;
    }

    default void vk2$setSet0LayoutCompatKey(long compatKey) {
    }
}
