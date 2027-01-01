package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.renderer.WorldBorderRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.renderopt.EmptyWorldPassSkips;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Visually-lossless early-out on {@link WorldBorderRenderer} when {@code state.alpha <= 0.0}
 * or when all four border faces lie outside {@code viewDistance}.
 */
@Mixin(value = WorldBorderRenderer.class, remap = false)
public abstract class WorldBorderRendererSkipMixin {

    @Inject(
            method = "prepare(Lnet/minecraft/client/renderer/state/level/WorldBorderRenderState;Lnet/minecraft/world/phys/Vec3;DD)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipInvisibleWorldBorderPrepare(
            WorldBorderRenderState state,
            Vec3 cameraPos,
            double viewDistance,
            double depthFar,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipWorldBorderPrepare(state)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/level/WorldBorderRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/world/phys/Vec3;D)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipInvisibleWorldBorderClassic(
            WorldBorderRenderState state,
            RenderPass renderPass,
            Vec3 cameraPos,
            double viewDistance,
            CallbackInfo ci) {
        if (cameraPos != null
                && EmptyWorldPassSkips.shouldSkipWorldBorderRender(
                        state, cameraPos.x, cameraPos.z, viewDistance)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "renderOit(Lnet/minecraft/client/renderer/state/level/WorldBorderRenderState;Lnet/minecraft/world/phys/Vec3;DLnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipInvisibleWorldBorderOit(
            WorldBorderRenderState state,
            Vec3 cameraPos,
            double viewDistance,
            OitStage stage,
            RenderPass renderPass,
            CallbackInfo ci) {
        if (cameraPos != null
                && EmptyWorldPassSkips.shouldSkipWorldBorderRender(
                        state, cameraPos.x, cameraPos.z, viewDistance)) {
            ci.cancel();
        }
    }
}
