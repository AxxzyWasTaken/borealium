package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.screens.Overlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drives Borealium's event-driven offscreen HUD cache from {@link Gui#extractRenderState}
 * and triggers instant invalidation whenever a screen or overlay opens/closes.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code gnetum} or
 * {@code exordium} is installed.</p>
 */
@Mixin(value = Gui.class, remap = false)
public abstract class GuiHudCompositorMixin {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    public Hud hud;

    @Shadow
    @Final
    private GuiRenderState guiRenderState;

    @Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$maybeReuseCachedHudExtract(
            DeltaTracker deltaTracker,
            boolean renderLevel,
            boolean isGameLoadFinished,
            CallbackInfo ci
    ) {
        OffscreenHudCompositor compositor = OffscreenHudCompositor.getInstance();
        OffscreenHudCompositor.FrameMode mode = compositor.beginGuiExtract(
                this.minecraft, renderLevel, isGameLoadFinished);

        if (mode != OffscreenHudCompositor.FrameMode.COMPOSITE_CACHED) {
            return;
        }

        // Fast cache-hit path: extract ONLY live scene-dependent base elements (camera overlays
        // and INVERT-blended crosshair + live attack indicator), skipping heavy hotbar/F3/chat/
        // scoreboard/item extraction. Merged 16x16 cached HUD tiles are appended in GuiRenderer.render().
        this.guiRenderState.reset();
        this.guiRenderState.isHudHidden = this.hud.isHidden();
        if (!this.hud.isHidden()) {
            int mouseX = (int) this.minecraft.mouseHandler.getScaledXPos(this.minecraft.getWindow());
            int mouseY = (int) this.minecraft.mouseHandler.getScaledYPos(this.minecraft.getWindow());
            GuiGraphicsExtractor extractor = new GuiGraphicsExtractor(
                    this.minecraft, this.guiRenderState, mouseX, mouseY);
            HudExtractInvoker invoker = (HudExtractInvoker) (Object) this.hud;
            invoker.borealium$extractCameraOverlays(extractor, deltaTracker);
            invoker.borealium$extractCrosshair(extractor, deltaTracker);
        }
        ci.cancel();
    }

    @Inject(method = "setScreen", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnScreenChange(Screen screen, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Gui.setScreen");
    }

    @Inject(method = "setOverlay", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnOverlayChange(Overlay overlay, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("Gui.setOverlay");
    }
}
