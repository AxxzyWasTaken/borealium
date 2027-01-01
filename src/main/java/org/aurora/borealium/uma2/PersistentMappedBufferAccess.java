package org.aurora.borealium.uma2;

/**
 * Duck interface implemented on {@code VulkanGpuBuffer$Direct} to expose persistently mapped
 * VMA host pointers and allocated Vulkan memory type index.
 */
public interface PersistentMappedBufferAccess {
    long borealium$persistentMappedPtr();

    int borealium$memoryTypeIndex();

    default boolean borealium$hasPersistentMapping() {
        return borealium$persistentMappedPtr() != 0L;
    }
}
