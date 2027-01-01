package org.aurora.borealium.vk2;

/**
 * Duck-interface implemented by {@code VulkanDevice} via Mixin to expose
 * Honeykrisp/Apple Silicon GPU identification, mesh-shader state, and the
 * per-device texel-buffer {@code VkBufferView} cache.
 */
public interface VulkanDeviceVk2Access {
    int vk2$vendorId();

    boolean vk2$meshShaderEnabled();

    TexelBufferViewCache vk2$bufferViewCache();

    void vk2$invalidateBufferViews(long vkBuffer);

    TileLocalOitRuntime vk2$tileLocalOitRuntime();

    default long vk2$minUniformBufferOffsetAlignment() {
        return DirectUmaUploads.MIN_SLOT_ALIGNMENT;
    }

    default long vk2$minTexelBufferOffsetAlignment() {
        return DirectUmaUploads.MIN_SLOT_ALIGNMENT;
    }
}
