package org.aurora.borealium.mixin.gpudriven;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.renderopt.PushConstantScratch;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.Iterator;

/**
 * Runs at {@code priority = 850} (ahead of {@code DefaultChunkRendererP2HiZMixin} at 900,
 * {@code DefaultChunkRendererOptMixin} at 950, {@code t7/DefaultChunkRendererMixin} at 1000,
 * {@code DefaultChunkRendererNoFadeMixin} at 1050, and {@code DefaultChunkRendererFastPrepMixin}
 * at 1100).
 *
 * <p>When GPU-driven compute culling is active for the frame, skips 100% of CPU section iteration
 * and indirect-batch building for {@code SOLID} and {@code CUTOUT} while letting Sodium's
 * {@code TRANSLUCENT} prepare/render execute untouched, then submits each frustum-visible active
 * region via {@code vkCmdDrawIndexedIndirectCount}.</p>
 */
@Mixin(value = DefaultChunkRenderer.class, remap = false, priority = 850)
public abstract class DefaultChunkRendererGpuDrivenMixin extends ShaderChunkRenderer {
    @Shadow
    @Final
    private SharedQuadIndexBuffer sharedIndexBuffer;

    @Shadow
    @Final
    private boolean[] shouldDraw;

    @Unique
    private final PushConstantScratch gpudriven$pushScratch = new PushConstantScratch();

    protected DefaultChunkRendererGpuDrivenMixin(ChunkVertexType vertexType) {
        super(vertexType);
    }

    @Inject(method = "prepare", at = @At("HEAD"), require = 0)
    private void gpudriven$prepareHead(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci
    ) {
        GpuDrivenTerrainController.beginFramePrepare(
                renderLists,
                camera,
                this.sharedIndexBuffer,
                this.shouldDraw
        );
    }

    @Redirect(
            method = "prepare",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/lists/ChunkRenderListIterable;iterator(Z)Ljava/util/Iterator;"
            ),
            require = 0
    )
    private Iterator<ChunkRenderList> gpudriven$skipCpuOpaquePrepare(
            ChunkRenderListIterable instance,
            boolean reverseOrder
    ) {
        if (!reverseOrder && GpuDrivenTerrainController.isFrameActive()) {
            return Collections.emptyIterator();
        }
        return instance.iterator(reverseOrder);
    }

    @Inject(method = "prepare", at = @At("TAIL"), require = 0)
    private void gpudriven$restoreOpaqueShouldDraw(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci
    ) {
        if (!GpuDrivenTerrainController.isFrameActive()) {
            return;
        }
        int solidIdx = DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.SOLID);
        int cutoutIdx = DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.CUTOUT);
        if (solidIdx >= 0 && solidIdx < this.shouldDraw.length) {
            this.shouldDraw[solidIdx] = GpuDrivenTerrainController.shouldDrawSolid();
        }
        if (cutoutIdx >= 0 && cutoutIdx < this.shouldDraw.length) {
            this.shouldDraw[cutoutIdx] = GpuDrivenTerrainController.shouldDrawCutout();
        }
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
    private void gpudriven$renderIndirectCountPass(
            ChunkRenderMatrices matrices,
            ChunkRenderListIterable renderLists,
            TerrainRenderPass pass,
            CameraTransform camera,
            FogParameters fogParameters,
            boolean useTranslucentSorting,
            RenderPass renderPass,
            GpuSampler blockAtlasSampler,
            GpuBufferSlice globalsUniform,
            GpuBuffer sectionTimeInfo,
            OitStage oitStage,
            CallbackInfo ci
    ) {
        if (pass == null
                || pass.isTranslucent()
                || oitStage != null
                || !GpuDrivenTerrainController.isFrameActive()) {
            return;
        }
        int passIndex = DefaultTerrainRenderPasses.getPassIndex(pass);
        if (passIndex < 0 || passIndex >= this.shouldDraw.length) {
            return;
        }
        if (!this.shouldDraw[passIndex]) {
            ci.cancel();
            return;
        }

        super.begin(pass, oitStage);
        boolean rendered;
        try {
            rendered = GpuDrivenTerrainController.renderPass(
                    pass,
                    camera,
                    renderPass,
                    blockAtlasSampler,
                    globalsUniform,
                    sectionTimeInfo,
                    this.activeProgram,
                    this.sharedIndexBuffer,
                    this.gpudriven$pushScratch
            );
        } finally {
            super.end();
        }
        if (rendered) {
            ci.cancel();
        }
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void gpudriven$onDelete(CallbackInfo ci) {
        this.gpudriven$pushScratch.free();
    }
}
