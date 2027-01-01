package org.aurora.borealium.gpudriven;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Duck interface implemented on {@code VulkanCommandEncoder} providing safe, zero-reflection
 * access to the active command buffer, owning {@link VulkanDevice}, timeline submit state,
 * active render-pass depth texture, and dynamic-rendering suspend/resume for mid-frame
 * opaque-only Hi-Z build + Phase 2 indirect compute culling.
 */
public interface VulkanCommandEncoderGpuDrivenAccess {
    VulkanDevice gpudriven$device();

    long gpudriven$submitSemaphore();

    long gpudriven$currentSubmitIndex();

    long gpudriven$completedSubmitIndex();

    long gpudriven$lastSubmittedIndex();

    boolean gpudriven$isInRenderPass();

    VkCommandBuffer gpudriven$commandBuffer();

    VulkanGpuTexture gpudriven$activeDepthTexture();

    boolean gpudriven$suspendDynamicRendering();

    void gpudriven$resumeDynamicRendering();
}
