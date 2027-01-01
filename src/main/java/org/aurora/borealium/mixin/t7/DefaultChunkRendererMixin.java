package org.aurora.borealium.mixin.t7;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.batch.CoalescedBatchState;
import org.aurora.borealium.batch.IndirectDrawCoalescer;
import org.aurora.borealium.batch.RegionRenderFastPath;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.renderopt.CutoutSectionSplitSupport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * RenderPearl Vulkan indirect draw-batch consolidator and zero-allocation fast-path for Sodium's
 * {@link DefaultChunkRenderer}:
 * <ul>
 *   <li>Coalesces contiguous shared-index draw spans across facing slices and adjacent sections
 *       within each non-translucent {@code RenderRegion} via {@link IndirectDrawCoalescer} using a
 *       {@code <= 35 B} inlined HEAD guard so {@code CallbackInfo} is scalar-replaced by C2.</li>
 *   <li>Uses zero-boxing {@code @Redirect} hooks in {@code prepare()} and {@code render()} to
 *       elide redundant vertex/index buffer binds and track per-frame draw counts without varargs
 *       {@code Object[]} or primitive boxing.</li>
 * </ul>
 */
@Mixin(value = DefaultChunkRenderer.class, remap = false)
public abstract class DefaultChunkRendererMixin extends ShaderChunkRenderer {

    @Unique
    private static IndirectDrawCoalescer borealium$activeCoalescer;

    @Unique
    private static MultiDrawBatch borealium$activeBatch;

    @Unique
    private boolean borealium$prepTrackingActive;

    @Unique
    private int borealium$frameDrawsBefore;

    @Unique
    private int borealium$frameDrawsAfter;

    @Unique
    private int borealium$prepSampleCounter;

    @Unique
    private long borealium$prepSampleStartNs;

    @Unique
    private boolean borealium$renderElideActive;

    @Unique
    private GpuBuffer borealium$lastVertexBuffer;

    @Unique
    private long borealium$lastVertexOffset = -1L;

    @Unique
    private long borealium$lastVertexLength = -1L;

    @Unique
    private GpuBuffer borealium$lastIndexBuffer;

    protected DefaultChunkRendererMixin(ChunkVertexType vertexType) {
        super(vertexType);
    }

    /**
     * Wraps {@code DefaultChunkRenderer.fillCommandBuffer} without cancelling at HEAD so
     * companion occlusion filters (e.g. Polydium {@code MixinOcclusionSectionFilter} on
     * {@code sectionsWithGeometryIterator}) and non-destructive Hi-Z slice-mask filters
     * ({@code DefaultChunkRendererP2HiZMixin} / {@code t6/DefaultChunkRendererMixin}) all run
     * naturally before {@link IndirectDrawCoalescer} coalesces surviving shared-index draws.
     */
    @WrapMethod(method = "fillCommandBuffer", require = 0)
    private static void borealium$wrapFillCommandBuffer(
        MultiDrawBatch batch,
        RenderRegion region,
        SectionRenderDataStorage storage,
        ChunkRenderList renderList,
        CameraTransform camera,
        TerrainRenderPass pass,
        boolean useBlockFaceCulling,
        boolean isTranslucentSorted,
        Operation<Void> original
    ) {
        boolean eligibleOpaque = batch != null
                && batch.size == 0
                && pass != null
                && !pass.isTranslucent()
                && !isTranslucentSorted;

        IndirectDrawCoalescer coalescer = null;
        boolean canCoalesce = false;
        if (eligibleOpaque && (BorealiumServices.featureBits & BorealiumServices.BIT_INDIRECT_BATCH) != 0) {
            coalescer = IndirectDrawCoalescer.threadLocal();
            canCoalesce = !coalescer.isBatchActive();
        }

        boolean splitCutout = eligibleOpaque
                && pass.supportsFragmentDiscard()
                && CutoutSectionSplitSupport.beginFillForCutout(batch, region, storage, renderList, canCoalesce);

        if (!canCoalesce) {
            if (!splitCutout) {
                original.call(batch, region, storage, renderList, camera, pass, useBlockFaceCulling, isTranslucentSorted);
                return;
            }
            try {
                original.call(batch, region, storage, renderList, camera, pass, useBlockFaceCulling, isTranslucentSorted);
            } finally {
                CutoutSectionSplitSupport.endFillForCutout();
            }
            return;
        }

        coalescer.beginBatch(batch, true);
        IndirectDrawCoalescer prevCoalescer = borealium$activeCoalescer;
        MultiDrawBatch prevBatch = borealium$activeBatch;
        borealium$activeCoalescer = coalescer;
        borealium$activeBatch = batch;
        try {
            original.call(batch, region, storage, renderList, camera, pass, useBlockFaceCulling, isTranslucentSorted);
        } finally {
            borealium$activeBatch = prevBatch;
            borealium$activeCoalescer = prevCoalescer;
            coalescer.finishBatch();
            ((CoalescedBatchState) batch).borealium$setUncoalescedDrawCount(coalescer.lastInputCount());
            if (splitCutout) {
                CutoutSectionSplitSupport.endFillForCutout();
            }
        }
    }

    @WrapOperation(
        method = "fillCommandBuffer",
        at = @At(
            value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/DefaultChunkRenderer;addSharedIndexedDrawCommands(Lnet/caffeinemc/mods/sodium/client/gpu/device/batch/MultiDrawBatch;JI)V"
        ),
        require = 0
    )
    private static void borealium$coalesceSharedIndexedDraws(
        MultiDrawBatch batch,
        long pMeshData,
        int slices,
        Operation<Void> original,
        @Local(index = 12) int sectionIndex
    ) {
        if (CutoutSectionSplitSupport.isSplitActiveFor(batch)
                && CutoutSectionSplitSupport.isActiveSectionClean(sectionIndex)) {
            if (CutoutSectionSplitSupport.submitSlimIfCoalescing(pMeshData, slices)) {
                return;
            }
            original.call(CutoutSectionSplitSupport.activeSlimBatch(), pMeshData, slices);
            return;
        }
        if (borealium$activeBatch == batch) {
            borealium$activeCoalescer.submitSectionSlices(pMeshData, slices);
            return;
        }
        original.call(batch, pMeshData, slices);
    }

    @Inject(method = "prepare", at = @At("HEAD"))
    private void borealium$prepareHead(
        ChunkRenderListIterable renderLists,
        CameraTransform camera,
        boolean useTranslucentSorting,
        CallbackInfo ci
    ) {
        int bits = BorealiumServices.featureBits;
        boolean active = (bits & (BorealiumServices.BIT_INDIRECT_BATCH | BorealiumServices.BIT_F3_TELEMETRY))
                == (BorealiumServices.BIT_INDIRECT_BATCH | BorealiumServices.BIT_F3_TELEMETRY);
        this.borealium$prepTrackingActive = active;
        if (!active) {
            this.borealium$prepSampleStartNs = 0L;
            return;
        }
        this.borealium$frameDrawsBefore = 0;
        this.borealium$frameDrawsAfter = 0;
        this.borealium$prepSampleStartNs = ((++this.borealium$prepSampleCounter & 63) == 0)
            ? System.nanoTime()
            : 0L;
    }

    @Redirect(
        method = "prepare",
        at = @At(
            value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/gpu/device/batch/MultiDrawBatch;prepare(Lnet/caffeinemc/mods/sodium/client/gpu/device/context/DrawContext;)V"
        ),
        require = 0
    )
    private void borealium$countPreparedBatch(MultiDrawBatch batch, DrawContext context) {
        if (this.borealium$prepTrackingActive) {
            int after = batch.size;
            int before = ((CoalescedBatchState) batch).borealium$getUncoalescedDrawCount();
            if (before < after) {
                before = after;
            }
            this.borealium$frameDrawsBefore += before;
            this.borealium$frameDrawsAfter += after;
        }
        batch.prepare(context);
    }

    @Inject(method = "prepare", at = @At("RETURN"))
    private void borealium$prepareReturn(
        ChunkRenderListIterable renderLists,
        CameraTransform camera,
        boolean useTranslucentSorting,
        CallbackInfo ci
    ) {
        if (!this.borealium$prepTrackingActive) {
            return;
        }
        IndirectDrawCoalescer.setFrameMetrics(this.borealium$frameDrawsBefore, this.borealium$frameDrawsAfter);
        long startNs = this.borealium$prepSampleStartNs;
        if (startNs != 0L) {
            BorealiumMetrics.INSTANCE.lastDrawPrepTimeNs.set(System.nanoTime() - startNs);
            this.borealium$prepSampleStartNs = 0L;
        }
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void borealium$renderHead(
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
        this.borealium$renderElideActive =
            (BorealiumServices.featureBits & BorealiumServices.BIT_INDIRECT_BATCH) != 0
            && !ModCompatMatrix.isPolydiumLegacyVulkanActiveSafe();
        this.borealium$lastVertexBuffer = null;
        this.borealium$lastVertexOffset = -1L;
        this.borealium$lastVertexLength = -1L;
        this.borealium$lastIndexBuffer = null;
    }

    @Redirect(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;setVertexBuffer(ILcom/mojang/renderpearl/api/buffers/GpuBufferSlice;)V"
        ),
        require = 0
    )
    private void borealium$elideRedundantVertexBind(RenderPass renderPass, int slot, GpuBufferSlice slice) {
        if (this.borealium$renderElideActive && slot == 0 && slice != null) {
            GpuBuffer buf = slice.buffer();
            long off = slice.offset();
            long len = slice.length();
            if (buf == this.borealium$lastVertexBuffer
                && off == this.borealium$lastVertexOffset
                && len == this.borealium$lastVertexLength) {
                return;
            }
            this.borealium$lastVertexBuffer = buf;
            this.borealium$lastVertexOffset = off;
            this.borealium$lastVertexLength = len;
        }
        renderPass.setVertexBuffer(slot, slice);
    }

    @Redirect(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;setIndexBuffer(Lcom/mojang/renderpearl/api/buffers/GpuBuffer;Lcom/mojang/renderpearl/api/pipeline/IndexType;)V"
        ),
        require = 0
    )
    private void borealium$elideRedundantIndexBind(RenderPass renderPass, GpuBuffer buffer, IndexType indexType) {
        if (this.borealium$renderElideActive && indexType == IndexType.INT && buffer != null) {
            if (!RegionRenderFastPath.needsBufferBind(buffer, this.borealium$lastIndexBuffer)) {
                return;
            }
            this.borealium$lastIndexBuffer = buffer;
        }
        renderPass.setIndexBuffer(buffer, indexType);
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void borealium$renderReturn(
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
        this.borealium$renderElideActive = false;
        this.borealium$lastVertexBuffer = null;
        this.borealium$lastIndexBuffer = null;
    }
}
