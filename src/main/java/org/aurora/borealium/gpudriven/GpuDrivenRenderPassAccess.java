package org.aurora.borealium.gpudriven;

/**
 * Duck interface bridging RenderPearl's {@code FrontendRenderPass} and {@code VulkanRenderPass}
 * to core Vulkan 1.2 {@code vkCmdDrawIndexedIndirectCount} (via {@code VulkanCoreDispatch}),
 * plus dynamic viewport/scissor restoration and state-tracker invalidation after mid-pass
 * dynamic rendering suspend/resume.
 */
public interface GpuDrivenRenderPassAccess {
    void borealium$drawIndexedIndirectCount(
            long indirectBuffer,
            long indirectOffset,
            long countBuffer,
            long countOffset,
            int maxDrawCount,
            int stride
    );

    default void borealium$restoreViewportScissorAndInvalidate() {}
}
