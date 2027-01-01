package org.aurora.borealium.mixin.p2shader;

import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import net.minecraft.util.Util;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.shader2.Shader2Caps;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fixes RenderPearl's false {@code RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE} trigger on Linux
 * Mesa Honeykrisp ({@code "Apple M4 Max (G16C B1)"} matching {@code Util.isAppleSiliconMac}),
 * restoring AGX3B hardware Early-Z on all OIT translucent draws while keeping macOS MoltenVK
 * untouched, and records resolved Vulkan 1.2 {@code shaderFloat16} support in {@link Shader2Caps}.
 */
@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceShader2Mixin {
    @Shadow
    @Final
    private DeviceInfo deviceInfo;

    @Redirect(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/util/Util;isAppleSiliconMac(Ljava/lang/String;)Z"
        )
    )
    private boolean borealium$suppressFalseExplicitDepthOnHoneykrisp(String deviceName) {
        boolean original = Util.isAppleSiliconMac(deviceName);
        if (!original) {
            return false;
        }
        if (Shader2Caps.shouldSuppressExplicitDepthForDeviceName(deviceName)) {
            return false;
        }
        return true;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void borealium$recordShader2Capabilities(
        VulkanInstance instance,
        VulkanPhysicalDevice physicalDevice,
        FeatureSet enabledFeatures,
        VkDevice vkDevice,
        long vma,
        CheckpointExtension checkpointExtension,
        CallbackInfo ci
    ) {
        Shader2Caps.onVulkanDeviceInitialized(this.deviceInfo, enabledFeatures);
        GpuDrivenCaps.onVulkanDeviceInitialized(vkDevice, enabledFeatures, this.deviceInfo);
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void borealium$shutdownSoftwareHiZOnDeviceClose(CallbackInfo ci) {
        GpuDrivenTerrainController.onDeviceClose((VulkanDevice) (Object) this);
        SoftwareHiZController.shutdown();
    }
}
