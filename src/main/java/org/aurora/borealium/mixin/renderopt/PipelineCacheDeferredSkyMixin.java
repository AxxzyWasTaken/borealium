package org.aurora.borealium.mixin.renderopt;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import org.aurora.borealium.renderopt.DeferredSkyController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Tracks compiled {@code skyboxify:core/custom_skybox} pipelines in {@link PipelineCache} so
 * {@link DeferredSkyController#remapCompiledPipelineForDeferredSky} can substitute the exact
 * blend-matched Reverse-Z far-plane clone during deferred Overworld sky execution.
 */
@Mixin(value = PipelineCache.class, remap = false)
public abstract class PipelineCacheDeferredSkyMixin {

    @Inject(method = "get", at = @At("RETURN"), require = 0)
    private void renderopt$trackCompiledSkyPipelineOnGet(
            RenderPipeline pipeline,
            CallbackInfoReturnable<CompiledRenderPipeline> cir) {
        DeferredSkyController.registerCompiledSkyPipeline(pipeline, cir.getReturnValue());
    }

    @Inject(method = "insert", at = @At("TAIL"), require = 0)
    private void renderopt$trackCompiledSkyPipelineOnInsert(
            RenderPipeline pipeline,
            CompiledRenderPipeline compiled,
            CallbackInfo ci) {
        DeferredSkyController.registerCompiledSkyPipeline(pipeline, compiled);
    }

    @Inject(method = "clear", at = @At("HEAD"), require = 0)
    private void renderopt$clearTrackedSkyPipelines(CallbackInfo ci) {
        DeferredSkyController.clearCompiledSkyPipelines();
    }
}
