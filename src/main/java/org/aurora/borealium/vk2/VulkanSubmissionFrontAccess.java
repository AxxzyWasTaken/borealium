package org.aurora.borealium.vk2;

import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Duck-interface implemented by {@code VulkanQueue$Submission} via Mixin to prepend an on-demand
 * transient staging command buffer to stage 0 so staging copies always execute ahead of any draw
 * or copy command buffers already queued in the current submission.
 */
public interface VulkanSubmissionFrontAccess {
    boolean vk2$executeFirst(VkCommandBuffer cb);
}
