package org.aurora.borealium.mixin.renderopt;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.renderer.SkyRenderer;
import org.aurora.borealium.renderopt.EmptyWorldPassSkips;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Visually-lossless early-out on {@link SkyRenderer} for invisible daytime stars
 * ({@code starBrightness <= 0.0f}) and invisible sunrise/sunset halos
 * ({@code sunriseColor.w() <= 0.001f}).
 */
@Mixin(value = SkyRenderer.class, remap = false)
public abstract class SkyRendererSkipMixin {

    @Inject(
            method = "renderStars(Lcom/mojang/renderpearl/api/commands/RenderPass;FLcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipInvisibleStars(
            RenderPass renderPass,
            float starBrightness,
            PoseStack poseStack,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipStars(starBrightness)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "renderSunriseAndSunset(Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/blaze3d/vertex/PoseStack;FLorg/joml/Vector4fc;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipInvisibleSunriseAndSunset(
            RenderPass renderPass,
            PoseStack poseStack,
            float sunAngle,
            Vector4fc sunriseColor,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipSunrise(sunriseColor)) {
            ci.cancel();
        }
    }
}
