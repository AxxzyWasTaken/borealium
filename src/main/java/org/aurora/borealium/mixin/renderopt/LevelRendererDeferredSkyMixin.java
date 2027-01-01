package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.aurora.borealium.renderopt.DeferredSkyController;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Target #5 mixin on {@link LevelRenderer} (priority 900, strictly ahead of
 * {@link LevelRendererOitOptMixin}'s priority 1000 so deferred sky always runs AFTER solid +
 * cutout terrain and solid features, and strictly BEFORE Fast Path A/B clouds, classic
 * transparency, Wavelet OIT, and weather).
 */
@Mixin(value = LevelRenderer.class, priority = 900, remap = false)
public abstract class LevelRendererDeferredSkyMixin {

    @Shadow
    @Final
    private GameRenderer gameRenderer;

    @WrapOperation(
            method = "lambda$addSkyPass$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/SkyRenderer;render(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lnet/minecraft/client/renderer/state/level/SkyRenderState;)V"),
            require = 0)
    private void renderopt$deferOverworldSky(
            SkyRenderer skyRenderer,
            GpuBufferSlice fogBuffer,
            SkyRenderState skyState,
            Operation<Void> original) {
        if (DeferredSkyController.canDefer(skyRenderer, this.gameRenderer, skyState)) {
            DeferredSkyController.defer(skyRenderer, fogBuffer, skyState, original);
            return;
        }
        original.call(skyRenderer, fogBuffer, skyState);
        if (!DeferredSkyController.isPolydiumSkyProbed()) {
            DeferredSkyController.probePolydiumAfterSkyPass(this.gameRenderer, skyState);
        }
    }

    @Inject(method = "executeSolid", at = @At("TAIL"), require = 0)
    private void renderopt$drawDeferredSkyAfterOpaqueTerrain(
            ChunkSectionsToRender chunks,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            RenderPass mainPass,
            CallbackInfo ci) {
        if (DeferredSkyController.hasDeferred() && this.gameRenderer != null) {
            DeferredSkyController.drawDeferredInMainPass(mainPass, this.gameRenderer.mainRenderTarget());
        }
    }

    @Inject(method = "lambda$addMainPass$0", at = @At("TAIL"), require = 0)
    private void renderopt$clearStaleDeferredSky(
            GpuBufferSlice fogBuffer,
            boolean useImprovedTransparency,
            ChunkSectionsToRender chunks,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            boolean hasAlwaysOnTop,
            boolean hasOutline,
            CallbackInfo ci) {
        DeferredSkyController.clearPending();
    }
}
