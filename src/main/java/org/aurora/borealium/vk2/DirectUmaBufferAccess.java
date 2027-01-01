package org.aurora.borealium.vk2;

/**
 * Duck-interface implemented by {@code VulkanGpuBuffer$Direct} via Mixin to attach and destroy
 * a per-buffer {@link DirectUmaSlotRing} for zero-copy UMA {@code writeToBuffer} uploads.
 */
public interface DirectUmaBufferAccess {
    DirectUmaSlotRing vk2$directUmaRing();

    void vk2$setDirectUmaRing(DirectUmaSlotRing ring);

    boolean vk2$directUmaAllocFailed();

    void vk2$markDirectUmaAllocFailed();

    default boolean vk2$isBaseBufferInitialized() {
        return false;
    }

    default void vk2$markBaseBufferInitialized() {
    }
}
