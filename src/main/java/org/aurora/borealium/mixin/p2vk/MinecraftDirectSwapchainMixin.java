package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.TracyFrameCapture;
import com.mojang.blaze3d.platform.Window;
import com.mojang.renderpearl.api.device.GpuSurface;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.aurora.borealium.vk2.DirectSwapchainFrame;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Arms direct-to-swapchain rendering for the frame that {@code renderFrame()} is about to draw.
 * Other callers of {@code GameRenderer.render()}, such as panorama screenshots, stay offscreen.
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftDirectSwapchainMixin {
    @Shadow
    @Final
    private GpuSurface windowSurface;

    @Shadow
    @Final
    private Window window;

    @Shadow
    @Final
    private TracyFrameCapture tracyFrameCapture;

    @Shadow
    private boolean surfaceIsInvalid;

    @Shadow
    private boolean windowSurfaceNeedsReconfiguring;

    @WrapOperation(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render()V"
            ),
            require = 1
    )
    private void borealium$renderDirectToSwapchain(GameRenderer renderer, Operation<Void> original) {
        DirectSwapchainFrame.begin(
                renderer,
                this.windowSurface,
                this.window,
                !this.surfaceIsInvalid && !this.windowSurfaceNeedsReconfiguring,
                this.tracyFrameCapture != null);
        original.call(renderer);
        DirectSwapchainFrame.afterRender(renderer);
    }
}
