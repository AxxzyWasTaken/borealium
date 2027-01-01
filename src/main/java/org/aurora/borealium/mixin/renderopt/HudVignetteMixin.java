package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import org.aurora.borealium.renderopt.HudVignetteSkip;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 7B visually-lossless HUD vignette no-op skip on MC 26.3's {@link Hud}:
 * <ul>
 *   <li>Skips submitting the fullscreen {@code RenderPipelines.VIGNETTE} blended quad in
 *       {@code Hud.extractVignette} whenever the computed color is strictly {@code 0xFF000000}
 *       (a 100% pixel-exact no-op under {@code ZERO, ONE_MINUS_SRC_COLOR} blending). Uses
 *       MixinExtras {@code @WrapOperation} at priority {@code 1100} so it composes cleanly
 *       with Polydium's {@code MixinVignetteSkip} without conflict.</li>
 *   <li>Snaps a strictly decaying sub-LSB {@code vignetteBrightness} tail
 *       ({@code < 0.5f / 255.0f}) cleanly to {@code 0.0f} in
 *       {@code Hud.updateVignetteBrightness} without affecting cave darkening or world-border
 *       warning tints.</li>
 * </ul>
 */
@Mixin(value = Hud.class, remap = false, priority = 1100)
public abstract class HudVignetteMixin {

    @Shadow
    public float vignetteBrightness;

    @Unique
    private float borealium$prevVignetteBrightness;

    @Inject(method = "updateVignetteBrightness", at = @At("HEAD"), require = 0)
    private void borealium$captureVignetteBrightnessBeforeUpdate(Entity entity, CallbackInfo ci) {
        this.borealium$prevVignetteBrightness = this.vignetteBrightness;
    }

    @Inject(method = "updateVignetteBrightness", at = @At("RETURN"), require = 0)
    private void borealium$snapVignetteBrightnessTail(Entity entity, CallbackInfo ci) {
        if (!HudVignetteSkip.isActive()) {
            return;
        }
        float current = this.vignetteBrightness;
        float snapped = HudVignetteSkip.snapDecayingBrightness(
                this.borealium$prevVignetteBrightness,
                current);
        if (snapped != current) {
            this.vignetteBrightness = snapped;
            HudVignetteSkip.recordQuantizationSnap();
        }
    }

    @WrapOperation(
            method = "extractVignette",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blit(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIFFIIIII)V"),
            require = 0)
    private void borealium$skipNoOpVignetteBlit(
            GuiGraphicsExtractor graphics,
            RenderPipeline pipeline,
            Identifier texture,
            int x,
            int y,
            float u,
            float v,
            int width,
            int height,
            int textureWidth,
            int textureHeight,
            int color,
            Operation<Void> original) {
        if (HudVignetteSkip.shouldSkipBlit(pipeline, color)) {
            HudVignetteSkip.recordBlitSkipped();
            return;
        }
        HudVignetteSkip.recordBlitSubmitted();
        original.call(
                graphics,
                pipeline,
                texture,
                x,
                y,
                u,
                v,
                width,
                height,
                textureWidth,
                textureHeight,
                color);
    }
}
