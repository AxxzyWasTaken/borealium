package org.aurora.borealium.mixin.t2;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.SplitRegionIterator;
import org.aurora.borealium.shader.TerrainFadeTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.Iterator;

/**
 * Track 2 V3 TBDR HSR {@code NO_FADE} Solid/Cutout terrain split for {@link DefaultChunkRenderer}.
 *
 * <p>When {@code sgvulkanite} is loaded, its Bayer-dither fade injects a {@code discard} into the
 * solid terrain fragment shader, forcing Honeykrisp to classify ALL solid terrain as
 * {@code AGX_PASS_TYPE_PUNCH_THROUGH} and disabling Apple TBDR Hardware Hidden Surface Removal
 * (HSR). This mixin partitions visible {@link ChunkRenderList} regions into:
 * <ol>
 *   <li><b>Settled regions</b> (every visible section has {@code chunkFade == -1} or completed its
 *       fade-in) — drawn FIRST with a discard-free {@code BOREALIUM_FADE_NONE} companion pipeline,
 *       restoring full {@code AGX_PASS_TYPE_OPAQUE} TBDR HSR.</li>
 *   <li><b>Actively fading regions</b> (any visible section fading in, fading out, or awaiting fade)
 *       — drawn SECOND with Sodium's active {@code BOREALIUM_FADE_BAYER} pipeline (at most one
 *       mid-pass {@code renderPass.setPipeline(...)} transition per pass; ZERO switches in steady
 *       state).</li>
 * </ol>
 *
 * <p>Zero per-frame allocations in steady state, compatible with both Sodium 0.9.4+ and 0.9.2, and
 * automatically disabled when {@code !BorealiumServices.isActive()}, when Iris or Vitrail has an
 * active shader pack, or for translucent/OIT passes.
 */
@Mixin(value = DefaultChunkRenderer.class, remap = false, priority = 1050)
public abstract class DefaultChunkRendererNoFadeMixin extends ShaderChunkRenderer {

    @Unique
    private boolean borealium$splitEligible;

    @Unique
    private TerrainRenderPass borealium$splitPass;

    @Unique
    private RenderPass borealium$splitRenderPass;

    @Unique
    private RenderPipeline borealium$initialPipeline;

    @Unique
    private ChunkRenderList[] borealium$settledBuf = new ChunkRenderList[64];

    @Unique
    private ChunkRenderList[] borealium$fadingBuf = new ChunkRenderList[64];

    @Unique
    private final SplitRegionIterator borealium$splitIter = new SplitRegionIterator();

    protected DefaultChunkRendererNoFadeMixin(ChunkVertexType vertexType) {
        super(vertexType);
    }

    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void borealium$prepareNoFadeSplit(
        ChunkRenderMatrices matrices,
        ChunkRenderListIterable renderLists,
        TerrainRenderPass pass,
        CameraTransform camera,
        FogParameters fogParameters,
        boolean useTranslucentSorting,
        RenderPass renderPass,
        GpuSampler blockSampler,
        GpuBufferSlice globalsUniform,
        GpuBuffer sectionTimeBuffer,
        OitStage oitStage,
        CallbackInfo ci
    ) {
        this.borealium$initialPipeline = null;
        this.borealium$splitPass = pass;
        this.borealium$splitRenderPass = renderPass;
        this.borealium$splitEligible = oitStage == null
            && pass != null
            && !pass.isTranslucent()
            && !pass.supportsFragmentDiscard()
            && renderPass != null
            && BorealiumShaderOptimizer.isNoFadeSplitActive();
    }

    @Redirect(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/lists/ChunkRenderListIterable;iterator(Z)Ljava/util/Iterator;"
        ),
        require = 0
    )
    private Iterator<ChunkRenderList> borealium$partitionRegionsForNoFade(
        ChunkRenderListIterable renderLists,
        boolean reverseOrder
    ) {
        RenderPipeline basePipeline = this.activeProgram;
        if (!this.borealium$splitEligible || basePipeline == null) {
            return renderLists.iterator(reverseOrder);
        }

        // O(1) steady-state fast path: when zero tracked sections are fading or hidden across all
        // regions, skip per-region partitioning and System.currentTimeMillis() completely and bind
        // the discard-free NO_FADE pipeline directly.
        if (TerrainFadeTracker.areAllRegionsSettled()) {
            RenderPipeline noFadePipeline = BorealiumShaderOptimizer.getOrCreateNoFadePipeline(basePipeline);
            if (noFadePipeline != null) {
                this.borealium$initialPipeline = noFadePipeline;
            }
            return renderLists.iterator(reverseOrder);
        }

        TerrainRenderPass pass = this.borealium$splitPass;
        long nowMs = System.currentTimeMillis();
        float fadePeriodInv = TerrainFadeTracker.getFadePeriodInv();

        ChunkRenderList[] settled = this.borealium$settledBuf;
        ChunkRenderList[] fading = this.borealium$fadingBuf;
        int settledCount = 0;
        int fadingCount = 0;

        Iterator<ChunkRenderList> src = renderLists.iterator(reverseOrder);
        while (src.hasNext()) {
            ChunkRenderList list = src.next();
            RenderRegion region = list.getRegion();
            if (region == null || region.getStorage(pass) == null || region.getResources() == null) {
                continue;
            }
            MultiDrawBatch batch = region.getCachedBatch(pass);
            if (batch == null || !batch.isFilled || batch.isEmpty()) {
                continue;
            }

            int currentTime = (int) (nowMs - region.getCreationTime());
            if (TerrainFadeTracker.isRenderListSettled(region.getId(), list, currentTime, fadePeriodInv)) {
                if (settledCount == settled.length) {
                    settled = Arrays.copyOf(settled, settled.length * 2);
                    this.borealium$settledBuf = settled;
                }
                settled[settledCount++] = list;
            } else {
                if (fadingCount == fading.length) {
                    fading = Arrays.copyOf(fading, fading.length * 2);
                    this.borealium$fadingBuf = fading;
                }
                fading[fadingCount++] = list;
            }
        }

        RenderPipeline noFadePipeline = null;
        if (settledCount > 0) {
            noFadePipeline = BorealiumShaderOptimizer.getOrCreateNoFadePipeline(basePipeline);
        }

        if (noFadePipeline != null) {
            this.borealium$initialPipeline = noFadePipeline;
            this.borealium$splitIter.reset(
                settled,
                settledCount,
                fading,
                fadingCount,
                fadingCount > 0 ? this.borealium$splitRenderPass : null,
                fadingCount > 0 ? basePipeline : null
            );
        } else {
            this.borealium$initialPipeline = null;
            this.borealium$splitIter.reset(settled, settledCount, fading, fadingCount, null, null);
        }
        return this.borealium$splitIter;
    }

    @Redirect(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/RenderSystem;getCompiledPipeline(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;"
        ),
        require = 0
    )
    private CompiledRenderPipeline borealium$selectInitialPipeline(RenderPipeline pipeline) {
        RenderPipeline override = this.borealium$initialPipeline;
        return RenderSystem.getCompiledPipeline(override != null ? override : pipeline);
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void borealium$cleanupNoFadeSplit(
        ChunkRenderMatrices matrices,
        ChunkRenderListIterable renderLists,
        TerrainRenderPass pass,
        CameraTransform camera,
        FogParameters fogParameters,
        boolean useTranslucentSorting,
        RenderPass renderPass,
        GpuSampler blockSampler,
        GpuBufferSlice globalsUniform,
        GpuBuffer sectionTimeBuffer,
        OitStage oitStage,
        CallbackInfo ci
    ) {
        this.borealium$splitEligible = false;
        this.borealium$splitPass = null;
        this.borealium$splitRenderPass = null;
        this.borealium$initialPipeline = null;
        this.borealium$splitIter.clearReferences();
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$releaseNoFadeSplitBuffers(CallbackInfo ci) {
        this.borealium$splitEligible = false;
        this.borealium$splitPass = null;
        this.borealium$splitRenderPass = null;
        this.borealium$initialPipeline = null;
        this.borealium$splitIter.clearReferences();
        if (this.borealium$settledBuf != null) {
            Arrays.fill(this.borealium$settledBuf, null);
        }
        if (this.borealium$fadingBuf != null) {
            Arrays.fill(this.borealium$fadingBuf, null);
        }
    }
}
