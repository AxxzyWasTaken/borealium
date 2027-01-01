package org.aurora.borealium.mixin.p2vk;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Screenshot;
import org.aurora.borealium.vk2.DirectSwapchainScreenshots;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

@Mixin(value = Screenshot.class, remap = false)
public abstract class ScreenshotDirectSwapchainMixin {
    @Inject(
            method = "takeScreenshot(Lcom/mojang/blaze3d/pipeline/RenderTarget;ILjava/util/function/Consumer;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1
    )
    private static void borealium$waitForOffscreenFrame(
            RenderTarget target, int downscaleFactor, Consumer<NativeImage> callback, CallbackInfo ci) {
        if (DirectSwapchainScreenshots.defer(target, downscaleFactor, callback)) {
            ci.cancel();
        }
    }
}
