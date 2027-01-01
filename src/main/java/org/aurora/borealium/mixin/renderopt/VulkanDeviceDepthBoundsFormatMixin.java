package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.aurora.borealium.renderopt.OitDepthBoundsFormatOpt;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Probes {@code VK_FORMAT_R32G32_SFLOAT} optimal-tiling capabilities on the active Vulkan
 * physical device during {@code VulkanDevice.<init>} (before {@code physicalDevice.close()})
 * and clears cached probe state on {@code VulkanDevice.close()}.
 *
 * <p>Placed in {@code renderopt} so it remains active in both Standalone and Polydium stacks.</p>
 */
@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceDepthBoundsFormatMixin {

    @Inject(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;close()V"),
            require = 0)
    private void renderopt$probeDepthBoundsCulledRg32fSupport(
            VulkanInstance instance,
            VulkanPhysicalDevice physicalDevice,
            FeatureSet features,
            VkDevice vkDevice,
            long vma,
            CheckpointExtension checkpointExtension,
            CallbackInfo ci) {
        OitDepthBoundsFormatOpt.probePhysicalDevice(
                physicalDevice != null ? physicalDevice.vkPhysicalDevice() : null);
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void renderopt$resetDepthBoundsCulledRg32fSupport(CallbackInfo ci) {
        OitDepthBoundsFormatOpt.onDeviceClosed();
    }
}
