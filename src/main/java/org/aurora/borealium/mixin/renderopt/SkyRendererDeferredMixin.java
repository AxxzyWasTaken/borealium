package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.SkyRenderer;
import org.aurora.borealium.renderopt.DeferredSkyController;
import org.aurora.borealium.renderopt.SkyRendererTargetAccess;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * Target #5 mixin on {@link SkyRenderer}:
 * <ul>
 *   <li>Exposes {@code SkyRenderer.renderTarget} via {@link SkyRendererTargetAccess}.</li>
 *   <li>Reuses the already-open {@code mainPass} when executing deferred Overworld sky inside
 *       {@code LevelRenderer.executeSolid()} (eliminating a separate sky render pass and
 *       preserving 100% {@code DirectSwapchain} compatibility).</li>
 *   <li>Swaps {@code SKY}, {@code SUNRISE_SUNSET}, {@code STARS}, and {@code CELESTIAL} to their
 *       Reverse-Z far-plane Early-Z variants during deferred sky draws.</li>
 * </ul>
 */
@Mixin(value = SkyRenderer.class, remap = false)
public abstract class SkyRendererDeferredMixin implements SkyRendererTargetAccess {

    @Shadow
    @Final
    private RenderTarget renderTarget;

    @Override
    public RenderTarget renderopt$getSkyRenderTarget() {
        return this.renderTarget;
    }

    @WrapOperation(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;"),
            require = 0)
    private RenderPass renderopt$reuseMainPassForDeferredSky(
            CommandEncoder encoder,
            Supplier<String> label,
            GpuTextureView colorView,
            Optional<Vector4fc> clearColor,
            GpuTextureView depthView,
            OptionalDouble clearDepth,
            Operation<RenderPass> original) {
        RenderPass hosted = DeferredSkyController.hostPassIfMatching(colorView, depthView);
        if (hosted != null) {
            return hosted;
        }
        return original.call(encoder, label, colorView, clearColor, depthView, clearDepth);
    }

    @WrapOperation(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/RenderPass;close()V"),
            require = 0)
    private void renderopt$keepHostedMainPassOpen(RenderPass pass, Operation<Void> original) {
        if (DeferredSkyController.isHostingMainPass()) {
            return;
        }
        original.call(pass);
    }

    @WrapOperation(
            method = {
                "renderSkyDisc",
                "renderDarkDisc",
                "renderSunriseAndSunset",
                "renderStars",
                "drawCelestialBody"
            },
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;getCompiledPipeline(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;"),
            require = 0)
    private CompiledRenderPipeline renderopt$useFarPlaneSkyPipeline(
            RenderPipeline pipeline,
            Operation<CompiledRenderPipeline> original) {
        return original.call(DeferredSkyController.mapPipelineForDeferredSky(pipeline));
    }
}
