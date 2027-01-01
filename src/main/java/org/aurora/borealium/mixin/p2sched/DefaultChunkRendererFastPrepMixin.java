package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.batch.CoalescedBatchState;
import org.aurora.borealium.batch.IndirectDrawCoalescer;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.renderopt.CutoutSplitRegionAccess;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.CutoutGreedyTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.Iterator;

/**
 * Steady-camera and empty-list fast path for {@link DefaultChunkRenderer#prepare}.
 *
 * <p>Preserves full Vulkan indirect-buffer soundness: on non-empty steady frames, every cached
 * {@link MultiDrawBatch} is verified as still filled and non-empty and still has
 * {@link MultiDrawBatch#prepare(DrawContext)} invoked so {@code VKIndirectContext}'s rotated
 * per-frame ring buffer receives the draw commands, while eliminating all per-frame iterator
 * allocations and {@code RenderRegion} map lookups.
 */
@Mixin(value = DefaultChunkRenderer.class, remap = false, priority = 1100)
public abstract class DefaultChunkRendererFastPrepMixin {

    @Shadow
    @Final
    private boolean[] shouldDraw;

    @Shadow
    @Final
    private DrawContext drawContext;

    @Unique
    private ChunkRenderListIterable borealium$lastRenderLists;

    @Unique
    private long borealium$lastBatchEpoch = Long.MIN_VALUE;

    @Unique
    private long borealium$lastCutoutEpoch = Long.MIN_VALUE;

    @Unique
    private boolean borealium$lastSplitCutout;

    @Unique
    private int borealium$lastCamIntX;

    @Unique
    private int borealium$lastCamIntY;

    @Unique
    private int borealium$lastCamIntZ;

    @Unique
    private boolean borealium$lastTranslucentSorting;

    @Unique
    private boolean borealium$lastBlockFaceCulling;

    @Unique
    private boolean borealium$snapshotReady;

    @Unique
    private boolean[] borealium$cachedShouldDraw;

    @Unique
    private MultiDrawBatch[] borealium$cachedBatches = new MultiDrawBatch[0];

    @Unique
    private int borealium$cachedBatchCount;

    @Unique
    private int borealium$cachedDrawsBefore;

    @Unique
    private int borealium$cachedDrawsAfter;

    @Unique
    private boolean borealium$fastPathHit;

    @Inject(method = "prepare", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$fastPrepareHead(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci
    ) {
        this.borealium$fastPathHit = false;
        if (GpuDrivenTerrainController.isFrameActive()) {
            this.borealium$snapshotReady = false;
            return;
        }
        int bits = BorealiumServices.featureBits;
        if ((bits & BorealiumServices.BIT_P2_SCHED) == 0) {
            this.borealium$snapshotReady = false;
            return;
        }

        if (renderLists == null || renderLists == SortedRenderLists.empty()) {
            Arrays.fill(this.shouldDraw, false);
            if ((bits & (BorealiumServices.BIT_INDIRECT_BATCH | BorealiumServices.BIT_F3_TELEMETRY))
                    == (BorealiumServices.BIT_INDIRECT_BATCH | BorealiumServices.BIT_F3_TELEMETRY)) {
                IndirectDrawCoalescer.setFrameMetrics(0, 0);
            }
            this.borealium$fastPathHit = true;
            ci.cancel();
            return;
        }

        if (!this.borealium$snapshotReady || camera == null) {
            return;
        }

        long epoch = RenderBatchEpoch.batchEpoch();
        long cutoutEpoch = CutoutGreedyTracker.epoch();
        boolean splitCutout = RenderOptConfig.isEnabled() && BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive();
        boolean useBlockFaceCulling = SodiumClientMod.options().performance.useBlockFaceCulling;

        if (renderLists != this.borealium$lastRenderLists
                || epoch != this.borealium$lastBatchEpoch
                || cutoutEpoch != this.borealium$lastCutoutEpoch
                || splitCutout != this.borealium$lastSplitCutout
                || camera.intX != this.borealium$lastCamIntX
                || camera.intY != this.borealium$lastCamIntY
                || camera.intZ != this.borealium$lastCamIntZ
                || useTranslucentSorting != this.borealium$lastTranslucentSorting
                || useBlockFaceCulling != this.borealium$lastBlockFaceCulling) {
            this.borealium$snapshotReady = false;
            return;
        }

        // Pre-validate every cached batch before committing to the fast path
        MultiDrawBatch[] batches = this.borealium$cachedBatches;
        int count = this.borealium$cachedBatchCount;
        for (int i = 0; i < count; i++) {
            MultiDrawBatch b = batches[i];
            if (b == null || !b.isFilled || b.isEmpty()) {
                this.borealium$snapshotReady = false;
                return;
            }
        }

        System.arraycopy(this.borealium$cachedShouldDraw, 0, this.shouldDraw, 0, this.shouldDraw.length);
        DrawContext ctx = this.drawContext;
        for (int i = 0; i < count; i++) {
            batches[i].prepare(ctx);
        }

        if ((bits & (BorealiumServices.BIT_INDIRECT_BATCH | BorealiumServices.BIT_F3_TELEMETRY))
                == (BorealiumServices.BIT_INDIRECT_BATCH | BorealiumServices.BIT_F3_TELEMETRY)) {
            IndirectDrawCoalescer.setFrameMetrics(this.borealium$cachedDrawsBefore, this.borealium$cachedDrawsAfter);
        }
        this.borealium$fastPathHit = true;
        ci.cancel();
    }

    @Inject(method = "prepare", at = @At("RETURN"), require = 0)
    private void borealium$captureSteadySnapshot(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci
    ) {
        if (this.borealium$fastPathHit || GpuDrivenTerrainController.isFrameActive() || (BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) == 0 || renderLists == null || camera == null) {
            return;
        }

        long epoch = RenderBatchEpoch.batchEpoch();
        long cutoutEpoch = CutoutGreedyTracker.epoch();
        boolean splitCutout = RenderOptConfig.isEnabled() && BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive();
        boolean useBlockFaceCulling = SodiumClientMod.options().performance.useBlockFaceCulling;

        boolean sameAsPreviousMiss = renderLists == this.borealium$lastRenderLists
                && epoch == this.borealium$lastBatchEpoch
                && cutoutEpoch == this.borealium$lastCutoutEpoch
                && splitCutout == this.borealium$lastSplitCutout
                && camera.intX == this.borealium$lastCamIntX
                && camera.intY == this.borealium$lastCamIntY
                && camera.intZ == this.borealium$lastCamIntZ
                && useTranslucentSorting == this.borealium$lastTranslucentSorting
                && useBlockFaceCulling == this.borealium$lastBlockFaceCulling;

        if (!sameAsPreviousMiss) {
            // Only build a flat snapshot after 2 consecutive identical frames (zero overhead while moving)
            this.borealium$lastRenderLists = renderLists;
            this.borealium$lastBatchEpoch = epoch;
            this.borealium$lastCutoutEpoch = cutoutEpoch;
            this.borealium$lastSplitCutout = splitCutout;
            this.borealium$lastCamIntX = camera.intX;
            this.borealium$lastCamIntY = camera.intY;
            this.borealium$lastCamIntZ = camera.intZ;
            this.borealium$lastTranslucentSorting = useTranslucentSorting;
            this.borealium$lastBlockFaceCulling = useBlockFaceCulling;
            this.borealium$snapshotReady = false;
            return;
        }

        if (this.borealium$cachedShouldDraw == null || this.borealium$cachedShouldDraw.length != this.shouldDraw.length) {
            this.borealium$cachedShouldDraw = new boolean[this.shouldDraw.length];
        }
        System.arraycopy(this.shouldDraw, 0, this.borealium$cachedShouldDraw, 0, this.shouldDraw.length);

        int count = 0;
        int drawsBefore = 0;
        int drawsAfter = 0;
        boolean trackCoalescing = (BorealiumServices.featureBits & BorealiumServices.BIT_INDIRECT_BATCH) != 0;

        TerrainRenderPass[] passes = DefaultTerrainRenderPasses.ALL;
        for (int p = 0; p < passes.length; p++) {
            TerrainRenderPass pass = passes[p];
            boolean isCutoutPass = !pass.isTranslucent() && pass.supportsFragmentDiscard();
            Iterator<ChunkRenderList> it = renderLists.iterator(pass.isTranslucent());
            while (it.hasNext()) {
                ChunkRenderList list = it.next();
                RenderRegion region = list.getRegion();
                if (region.getStorage(pass) == null || region.getResources() == null) {
                    continue;
                }
                MultiDrawBatch batch = region.getCachedBatch(pass);
                if (batch != null && batch.isFilled && !batch.isEmpty()) {
                    if (count >= this.borealium$cachedBatches.length) {
                        int newLen = Math.max(16, this.borealium$cachedBatches.length * 2);
                        this.borealium$cachedBatches = Arrays.copyOf(this.borealium$cachedBatches, newLen);
                    }
                    this.borealium$cachedBatches[count++] = batch;
                    if (trackCoalescing) {
                        int after = batch.size;
                        int before = ((CoalescedBatchState) batch).borealium$getUncoalescedDrawCount();
                        if (before < after) {
                            before = after;
                        }
                        drawsBefore += before;
                        drawsAfter += after;
                    }
                }
                if (isCutoutPass
                        && region instanceof CutoutSplitRegionAccess splitAccess
                        && splitAccess.renderopt$isCutoutSplitActive()) {
                    MultiDrawBatch slimBatch = splitAccess.renderopt$getSlimCutoutBatch();
                    if (slimBatch != null && slimBatch.isFilled && !slimBatch.isEmpty()) {
                        if (count >= this.borealium$cachedBatches.length) {
                            int newLen = Math.max(16, this.borealium$cachedBatches.length * 2);
                            this.borealium$cachedBatches = Arrays.copyOf(this.borealium$cachedBatches, newLen);
                        }
                        this.borealium$cachedBatches[count++] = slimBatch;
                        if (trackCoalescing) {
                            int after = slimBatch.size;
                            int before = ((CoalescedBatchState) slimBatch).borealium$getUncoalescedDrawCount();
                            if (before < after) {
                                before = after;
                            }
                            drawsBefore += before;
                            drawsAfter += after;
                        }
                    }
                }
            }
        }

        // Clear any stale tail slots so old batches can be GC'd
        for (int i = count; i < this.borealium$cachedBatchCount; i++) {
            this.borealium$cachedBatches[i] = null;
        }
        this.borealium$cachedBatchCount = count;
        this.borealium$cachedDrawsBefore = drawsBefore;
        this.borealium$cachedDrawsAfter = drawsAfter;
        this.borealium$snapshotReady = true;
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$clearSnapshotOnDelete(CallbackInfo ci) {
        this.borealium$snapshotReady = false;
        this.borealium$lastRenderLists = null;
        if (this.borealium$cachedBatches != null) {
            Arrays.fill(this.borealium$cachedBatches, null);
        }
        this.borealium$cachedBatchCount = 0;
    }
}
