package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuSurface;
import net.minecraft.client.Minecraft;
import org.aurora.borealium.vk2.PresentOrderCoordinator;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.aurora.borealium.vk2.VulkanQueueSync;
import org.aurora.borealium.vk2.WaylandPresentPolicy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * Reorders {@code windowSurface.present()} ahead of
 * {@code VulkanCommandEncoder.awaitSubmitCompletion(currentSubmitIndex - 2)} and
 * pool/queue rotation during {@code Minecraft.renderFrame()}, selects uncapped Wayland
 * present modes ({@code IMMEDIATE > MAILBOX}) when VSync is OFF, and drains any async present
 * at frame tail before SDL event pumping / resize handling can touch the {@code wl_surface}.
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftPresentOrderMixin {
    @Shadow
    private GpuSurface windowSurface;

    @WrapOperation(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/device/GpuSurface$PresentMode;getSupportedVsyncMode(Ljava/util/Collection;Z)Lcom/mojang/renderpearl/api/device/GpuSurface$PresentMode;"
            ),
            require = 1
    )
    private GpuSurface.PresentMode borealium$selectUncappedWaylandPresentMode(
            Collection<GpuSurface.PresentMode> supportedModes,
            boolean enableVsync,
            Operation<GpuSurface.PresentMode> original) {
        if (VulkanFastPathConfig.isUncappedWaylandPresentEnabled() && !enableVsync) {
            return WaylandPresentPolicy.selectPresentMode(supportedModes, false);
        }
        return original.call(supportedModes, enableVsync);
    }

    @Inject(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V"
            ),
            require = 0
    )
    private void borealium$armPresentBeforeWait(boolean advanceGameTime, CallbackInfo ci) {
        if (this.windowSurface != null && this.windowSurface.isAcquired()) {
            PresentOrderCoordinator.INSTANCE.beginPresentWindow();
        }
    }

    @Inject(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V",
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private void borealium$completePostSubmitAfterPresent(boolean advanceGameTime, CallbackInfo ci) {
        PresentOrderCoordinator.INSTANCE.completePendingPostSubmit();
    }

    @Inject(method = "renderFrame", at = @At("RETURN"), require = 1)
    private void borealium$completePostSubmitFailsafe(boolean advanceGameTime, CallbackInfo ci) {
        PresentOrderCoordinator.INSTANCE.completePendingPostSubmit();
        // Ensure any in-flight async Wayland present (which overlapped with completePendingPostSubmit)
        // completes before SDL pollEvents() or window resize/scale updates mutate the wl_surface.
        VulkanQueueSync.drainAllPendingPresents();
    }
}
