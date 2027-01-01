package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.renderopt.EmptyWorldPassSkips;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Visually-lossless early-out on {@link WeatherEffectRenderer} during clear weather
 * ({@code rainColumns.isEmpty() && snowColumns.isEmpty()}).
 */
@Mixin(value = WeatherEffectRenderer.class, remap = false)
public abstract class WeatherEffectRendererSkipMixin {

    @Inject(
            method = "prepare(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipClearWeatherPrepare(
            Vec3 cameraPos,
            WeatherRenderState state,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipWeather(state, false)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipClearWeatherClassic(
            WeatherRenderState state,
            RenderPass renderPass,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipWeather(state, true)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "renderOit(Lnet/minecraft/client/renderer/oit/OitStage;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipClearWeatherOit(
            OitStage stage,
            WeatherRenderState state,
            RenderPass renderPass,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipWeather(state, true)) {
            ci.cancel();
        }
    }
}
