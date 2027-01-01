package org.aurora.borealium.mixin.p2vk;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuSurface;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainFrontAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Polydium postpones the acquire until after rendering. Once a direct frame has acquired its image
 * during rendering, that late configure-and-acquire has to become a no-op.
 */
@Mixin(value = FrontendGpuSurface.class, remap = false)
public abstract class FrontendGpuSurfaceDirectMixin implements DirectSwapchainFrontAccess {
    @Shadow
    @Final
    private GpuSurfaceBackend backend;

    @Override
    public GpuSurfaceBackend vk2$backend() {
        return this.backend;
    }

    @Inject(method = "acquireNextTexture", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$keepAcquiredImage(CallbackInfo ci) {
        if (DirectSwapchain.ignoresSurfaceCalls()) {
            ci.cancel();
        }
    }

    @Inject(method = "configure", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$postponeConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
        if (DirectSwapchain.ignoresSurfaceCalls()) {
            DirectSwapchain.noteReconfigureSkipped();
            ci.cancel();
        } else {
            DirectSwapchain.noteReconfigured();
        }
    }

    @Inject(method = "isSuboptimal", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$reportPostponedConfigure(CallbackInfoReturnable<Boolean> cir) {
        if (DirectSwapchain.ignoresSurfaceCalls()) {
            cir.setReturnValue(false);
        } else if (DirectSwapchain.isReconfigurePending()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), require = 1)
    private void borealium$endEarlyAcquire(CommandEncoder encoder, GpuTextureView view, CallbackInfo ci) {
        DirectSwapchain.releaseSurface();
    }
}
