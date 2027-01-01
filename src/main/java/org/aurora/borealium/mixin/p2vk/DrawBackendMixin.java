package org.aurora.borealium.mixin.p2vk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend;
import org.aurora.borealium.vk2.DirectTerrainDraws;
import org.aurora.borealium.vk2.HoneykrispGpuDetector;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Steers Sodium's Vulkan draw backend from {@code VK_MULTIDRAW} to {@code VK_INDIRECT}
 * on Apple Silicon / Mesa Honeykrisp GPUs when {@code multiDrawIndirect} is supported,
 * unlocking Honeykrisp's G17P GPU indirect coalescer, preamble hoisting, and tight
 * template emitter.
 */
@Mixin(value = DrawBackend.class, remap = false)
public abstract class DrawBackendMixin {
    @Inject(method = "chooseBackend", at = @At("RETURN"), cancellable = true, require = 0)
    private static void borealium$preferIndirectOnHoneykrisp(CallbackInfoReturnable<DrawBackend> cir) {
        if (cir.getReturnValue() != DrawBackend.VK_MULTIDRAW) {
            return;
        }
        if (DirectTerrainDraws.isConfigured()) {
            // Direct terrain draws bypass indirect buffers entirely; stay on VK_MULTIDRAW
            // so Sodium does not allocate an unused 512 KiB indirect ring buffer.
            return;
        }
        GpuDevice device = RenderSystem.getDevice();
        if (device == null) {
            return;
        }
        DeviceInfo info = device.getDeviceInfo();
        if (info == null || info.features() == null) {
            return;
        }
        boolean preferIndirect = HoneykrispGpuDetector.shouldPreferVkIndirect(
                true,
                info.features().multiDrawIndirect(),
                HoneykrispGpuDetector.getActiveDeviceVendorId(),
                info.name(),
                info.vendorName(),
                info.driverInfo());
        if (preferIndirect) {
            VulkanFastPathConfig.recordHoneykrispIndirectSelected();
            cir.setReturnValue(DrawBackend.VK_INDIRECT);
        }
    }
}
