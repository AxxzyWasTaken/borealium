package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.renderopt.OitDepthBoundsFormatOpt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Selects cached {@code RG32_FLOAT} variants of {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS},
 * {@code OIT_CLOUDS.depthBoundsPipeline()}, and {@code OIT_FLAT_CLOUDS.depthBoundsPipeline()}
 * during {@code CloudRenderer.renderOit()} when the bound {@code depth_bounds_culled} attachment
 * uses {@code RG32_FLOAT}.
 */
@Mixin(value = CloudRenderer.class, remap = false)
public abstract class CloudRendererDepthBoundsFormatMixin {

    @WrapOperation(
            method = "renderOit",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/oit/OitPipelineSet;getPipeline(Lnet/minecraft/client/renderer/oit/OitStage;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;"),
            require = 0)
    private RenderPipeline renderopt$selectCloudDepthBoundsPipeline(
            OitPipelineSet pipelineSet,
            OitStage stage,
            Operation<RenderPipeline> original,
            @Local(argsOnly = true) OitRenderPassProvider.Parameters parameters) {
        RenderPipeline base = original.call(pipelineSet, stage);
        if (stage != OitStage.DEPTH_BOUNDS) {
            return base;
        }
        boolean useRg32f = OitDepthBoundsFormatOpt.isParametersDepthBoundsRg32f(parameters);
        return OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(base, useRg32f);
    }

    @WrapOperation(
            method = "renderOit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;getCompiledPipeline(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;"),
            require = 0)
    private CompiledRenderPipeline renderopt$selectBlitDepthDuringDepthBoundsPipeline(
            RenderPipeline pipeline,
            Operation<CompiledRenderPipeline> original,
            @Local(argsOnly = true) OitRenderPassProvider.Parameters parameters) {
        boolean useRg32f = OitDepthBoundsFormatOpt.isParametersDepthBoundsRg32f(parameters);
        RenderPipeline resolved =
                OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(pipeline, useRg32f);
        return original.call(resolved);
    }
}
