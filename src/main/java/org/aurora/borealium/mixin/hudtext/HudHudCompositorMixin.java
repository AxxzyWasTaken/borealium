package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.network.chat.Component;
import org.aurora.borealium.hudtext.GuiRenderStateSplitAccess;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the stratum boundary between live scene-dependent HUD overlays
 * ({@code extractCameraOverlays} + {@code extractCrosshair}) and the cacheable offscreen HUD
 * strata ({@code extractHotbarAndDecorations} onward), and triggers instant invalidation on
 * HUD visibility/title/actionbar changes.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code gnetum} or
 * {@code exordium} is installed.</p>
 */
@Mixin(value = Hud.class, remap = false)
public abstract class HudHudCompositorMixin {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/Hud;extractHotbarAndDecorations(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V"
            ),
            require = 0
    )
    private void borealium$markHudSplitStratum(
            GuiGraphicsExtractor extractor,
            DeltaTracker deltaTracker,
            CallbackInfo ci
    ) {
        if (this.minecraft != null
                && this.minecraft.gameRenderer != null
                && this.minecraft.gameRenderer.gameRenderState() != null
                && this.minecraft.gameRenderer.gameRenderState().guiRenderState instanceof GuiRenderStateSplitAccess split) {
            OffscreenHudCompositor.getInstance().markHudSplitStratum(split.borealium$currentStratumIndex());
        }
    }

    @Inject(method = "toggle", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnHudToggle(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Hud.toggle");
    }

    @Inject(method = "setOverlayMessage", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnOverlayMessage(Component message, boolean animateColor, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Hud.setOverlayMessage");
    }

    @Inject(method = "setTitle", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnTitle(Component title, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Hud.setTitle");
    }

    @Inject(method = "setSubtitle", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnSubtitle(Component subtitle, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Hud.setSubtitle");
    }

    @Inject(method = "resetTitleTimes", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnResetTitleTimes(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Hud.resetTitleTimes");
    }
}
