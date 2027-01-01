package org.aurora.borealium.mixin.gpudriven;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.gpudriven.VulkanTextureGenAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tags each {@link VulkanGpuTexture} with a monotonic generation ID and notifies Borealium's
 * native GPU-driven Hi-Z cache before the backing {@code VkImage} is closed or destroyed,
 * preventing {@code VkImageView} handle aliasing and use-after-free across framebuffer resizes.
 */
@Mixin(value = VulkanGpuTexture.class, remap = false)
public abstract class VulkanGpuTextureGpuDrivenMixin implements VulkanTextureGenAccess {
    @Shadow
    @Final
    private long vkImage;

    @Unique
    private final long gpudriven$gen = GpuDrivenTerrainController.nextTextureGen();

    @Override
    public long gpudriven$textureGen() {
        return this.gpudriven$gen;
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void gpudriven$onTextureClose(CallbackInfo ci) {
        GpuDrivenTerrainController.onVulkanTextureClosed(this.vkImage, this.gpudriven$gen);
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void gpudriven$onTextureDestroy(CallbackInfo ci) {
        GpuDrivenTerrainController.onVulkanTextureDestroyed(this.vkImage, this.gpudriven$gen);
    }
}
