package org.aurora.borealium.mixin.p2vk;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import org.aurora.borealium.vk2.DirectUmaBufferAccess;
import org.aurora.borealium.vk2.DirectUmaSlotRing;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.aurora.borealium.vk2.VulkanDeviceVk2Access;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Invalidates and destroys any cached texel-buffer {@code VkBufferView} handles
 * and any attached {@link DirectUmaSlotRing} belonging to a {@code VulkanGpuBuffer$Direct}
 * immediately before {@code vmaDestroyBuffer} frees the underlying {@code VkBuffer}.
 *
 * <p>Because {@code destroy()} executes via {@code DestructionQueue} only after all
 * in-flight GPU work referencing the buffer has completed, destroying the cached
 * views and ring buffer here is strictly GPU-safe.
 */
@Mixin(value = VulkanGpuBuffer.Direct.class, remap = false)
public abstract class VulkanGpuBufferDirectVk2Mixin implements DirectUmaBufferAccess {
    @Shadow
    @Final
    protected VulkanDevice device;

    @Unique
    private DirectUmaSlotRing vk2$directUmaRing;

    @Unique
    private boolean vk2$directUmaAllocFailed;

    @Unique
    private boolean vk2$baseBufferInitialized;

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void borealium$invalidateCachedBufferViews(CallbackInfo ci) {
        VulkanDeviceVk2Access access =
                this.device instanceof VulkanDeviceVk2Access devAcc ? devAcc : null;
        if (this.vk2$directUmaRing != null) {
            long vma = this.device != null ? this.device.vma() : 0L;
            DirectUmaUploads.destroyRingAfterEvictingViews(this.vk2$directUmaRing, access, vma);
            this.vk2$directUmaRing = null;
        }
        if (access != null) {
            long handle = ((VulkanGpuBuffer) (Object) this).vkBuffer();
            if (handle != 0L) {
                access.vk2$invalidateBufferViews(handle);
            }
        }
    }

    @Override
    public DirectUmaSlotRing vk2$directUmaRing() {
        return this.vk2$directUmaRing;
    }

    @Override
    public void vk2$setDirectUmaRing(DirectUmaSlotRing ring) {
        this.vk2$directUmaRing = ring;
    }

    @Override
    public boolean vk2$directUmaAllocFailed() {
        return this.vk2$directUmaAllocFailed;
    }

    @Override
    public void vk2$markDirectUmaAllocFailed() {
        this.vk2$directUmaAllocFailed = true;
    }

    @Override
    public boolean vk2$isBaseBufferInitialized() {
        return this.vk2$baseBufferInitialized;
    }

    @Override
    public void vk2$markBaseBufferInitialized() {
        this.vk2$baseBufferInitialized = true;
    }
}
