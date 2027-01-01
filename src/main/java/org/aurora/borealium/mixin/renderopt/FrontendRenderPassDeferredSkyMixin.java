package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import org.aurora.borealium.renderopt.DeferredSkyController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Swaps precompiled {@code skyboxify:core/custom_skybox} pipelines to their Reverse-Z far-plane
 * Early-Z companions when {@link DeferredSkyController#isDrawingDeferredSky()} is active.
 *
 * <p>Uses {@code priority = 900} (strictly ahead of {@code FrontendRenderPassMixin}'s default
 * priority {@code 1000}) so identical-pipeline elision always sees the remapped far-plane
 * pipeline and works identically across both Vulkan and OpenGL backends.</p>
 */
@Mixin(value = FrontendRenderPass.class, priority = 900, remap = false)
public abstract class FrontendRenderPassDeferredSkyMixin {

    @ModifyVariable(
            method = "setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V",
            at = @At("HEAD"),
            argsOnly = true,
            require = 0)
    private CompiledRenderPipeline renderopt$remapDeferredSkyCompiledPipeline(CompiledRenderPipeline pipeline) {
        if (DeferredSkyController.isDrawingDeferredSky()) {
            return DeferredSkyController.remapCompiledPipelineForDeferredSky(pipeline);
        }
        return pipeline;
    }
}
