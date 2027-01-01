package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.renderer.GameRenderer;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures Borealium's offscreen HUD render target is invalidated and reallocated cleanly on
 * window resize and disposed with zero VRAM leaks on {@link GameRenderer#close()}.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code gnetum} or
 * {@code exordium} is installed.</p>
 */
@Mixin(value = GameRenderer.class, remap = false)
public abstract class GameRendererHudResizeMixin {
    @Inject(method = "resize", at = @At("HEAD"), require = 0)
    private void borealium$onGameRendererResize(int width, int height, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().onResize(width, height);
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void borealium$onGameRendererClose(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().disposeGpuResources();
    }
}
