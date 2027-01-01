package org.aurora.borealium.gpudriven;

/**
 * Duck interface implemented on RenderPearl's {@code VulkanGpuTexture} assigning a monotonic
 * generation token to every texture instance so cached external depth {@code VkImageView}s can
 * never alias a recycled {@code VkImage} handle after resize or close.
 */
public interface VulkanTextureGenAccess {
    long gpudriven$textureGen();
}
