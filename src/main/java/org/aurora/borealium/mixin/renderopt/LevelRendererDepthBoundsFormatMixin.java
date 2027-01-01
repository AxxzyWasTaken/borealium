package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.ResourceDescriptor;
import com.mojang.blaze3d.resource.ResourceHandle;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import org.aurora.borealium.renderopt.OitDepthBoundsFormatOpt;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Rewrites {@code depth_bounds_culled} from {@code RGBA32_FLOAT} to {@code RG32_FLOAT} when
 * enabled and supported by the active Vulkan physical device, and selects matching
 * {@code RG32_FLOAT} pipeline variants for {@code BLIT_DEPTH_BOUNDS} and
 * {@code OIT_DEPTH_BOUNDS_CULL} inside {@code LevelRenderer.executeDepthBoundsCull()}.
 */
@Mixin(value = LevelRenderer.class, remap = false)
public abstract class LevelRendererDepthBoundsFormatMixin {

    @Shadow
    @Final
    private LevelTargetBundle targets;

    @WrapOperation(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;createInternal(Ljava/lang/String;Lcom/mojang/blaze3d/resource/ResourceDescriptor;)Lcom/mojang/blaze3d/resource/ResourceHandle;"),
            require = 0)
    private <T> ResourceHandle<T> renderopt$maybeShrinkDepthBoundsCulled(
            FrameGraphBuilder builder,
            String name,
            ResourceDescriptor<T> descriptor,
            Operation<ResourceHandle<T>> original) {
        ResourceDescriptor<T> resolved =
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor(name, descriptor);
        return original.call(builder, name, resolved);
    }

    @WrapOperation(
            method = "executeDepthBoundsCull",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;getCompiledPipeline(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;"),
            require = 0)
    private CompiledRenderPipeline renderopt$selectDepthBoundsCullPipeline(
            RenderPipeline pipeline,
            Operation<CompiledRenderPipeline> original) {
        RenderTarget culled = this.targets != null && this.targets.depthBoundsCulled != null
                ? this.targets.depthBoundsCulled.get()
                : null;
        boolean useRg32f = OitDepthBoundsFormatOpt.isTargetRg32f(culled);
        RenderPipeline resolved =
                OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(pipeline, useRg32f);
        return original.call(resolved);
    }
}
