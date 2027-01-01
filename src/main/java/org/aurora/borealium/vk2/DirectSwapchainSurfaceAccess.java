package org.aurora.borealium.vk2;

/** Implemented by {@code VulkanGpuSurface}: what direct-to-swapchain rendering needs to know. */
public interface DirectSwapchainSurfaceAccess {
    /** The live swapchain was created with color attachment and transfer source usage. */
    boolean vk2$directUsageSupported();

    int vk2$swapchainWidth();

    int vk2$swapchainHeight();

    /** Handle of the acquired swapchain image, or {@code 0} when none is acquired. */
    long vk2$acquiredImage();

    /** Color attachment view of the acquired image (created once per image), or {@code 0} on failure. */
    long vk2$acquiredImageView();

    long vk2$acquiredWaitSemaphore();
}
