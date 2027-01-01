package org.aurora.borealium.mixin.renderopt;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import org.aurora.borealium.renderopt.CutoutSplitRegionAccess;
import org.aurora.borealium.shader.CutoutGreedyTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks per-section {@code CUTOUT} lifecycle invalidation and holds a lazily-allocated secondary
 * {@link MultiDrawBatch} for per-section slim/greedy splitting on mixed {@link RenderRegion}s.
 *
 * <p>Zero extra memory is allocated for {@code SOLID}, {@code TRANSLUCENT}, pure-clean, or
 * pure-greedy regions, and the secondary batch is always cleared/freed alongside Sodium's own
 * cached batches.</p>
 */
@Mixin(value = RenderRegion.class, remap = false)
public abstract class RenderRegionCutoutMixin implements CutoutSplitRegionAccess {

    @Shadow
    public abstract int getId();

    @Unique
    private MultiDrawBatch renderopt$slimCutoutBatch;

    @Unique
    private boolean renderopt$cutoutSplitActive;

    @Unique
    private long renderopt$cutoutSplitEpoch = Long.MIN_VALUE;

    @Override
    public MultiDrawBatch renderopt$getSlimCutoutBatch() {
        return this.renderopt$slimCutoutBatch;
    }

    @Override
    public MultiDrawBatch renderopt$getOrCreateSlimCutoutBatch() {
        MultiDrawBatch batch = this.renderopt$slimCutoutBatch;
        if (batch == null) {
            batch = MultiDrawBatch.newBatch(ModelQuadFacing.COUNT * RenderRegion.REGION_SIZE + 1);
            this.renderopt$slimCutoutBatch = batch;
        }
        return batch;
    }

    @Override
    public boolean renderopt$isCutoutSplitActive() {
        return this.renderopt$cutoutSplitActive;
    }

    @Override
    public void renderopt$setCutoutSplitState(boolean splitActive, long regionEpoch) {
        this.renderopt$cutoutSplitActive = splitActive;
        this.renderopt$cutoutSplitEpoch = regionEpoch;
    }

    @Override
    public long renderopt$getCutoutSplitEpoch() {
        return this.renderopt$cutoutSplitEpoch;
    }

    @Override
    public void renderopt$clearSlimCutoutBatch() {
        MultiDrawBatch batch = this.renderopt$slimCutoutBatch;
        if (batch != null) {
            batch.clear();
        }
        this.renderopt$cutoutSplitActive = false;
        this.renderopt$cutoutSplitEpoch = Long.MIN_VALUE;
    }

    @Inject(method = "clearAllCachedBatches", at = @At("HEAD"), require = 0)
    private void renderopt$onClearAllCachedBatches(CallbackInfo ci) {
        this.renderopt$clearSlimCutoutBatch();
    }

    @Inject(method = "clearCachedBatchFor", at = @At("HEAD"), require = 0)
    private void renderopt$onClearCachedBatchFor(TerrainRenderPass pass, CallbackInfo ci) {
        if (pass == DefaultTerrainRenderPasses.CUTOUT
                || (pass != null && !pass.isTranslucent() && pass.supportsFragmentDiscard())) {
            this.renderopt$clearSlimCutoutBatch();
        }
    }

    @Inject(method = "removeSection", at = @At("HEAD"), require = 0)
    private void renderopt$onRemoveSection(RenderSection section, CallbackInfo ci) {
        int regionId = this.getId();
        if (regionId >= 0 && section != null) {
            CutoutGreedyTracker.recordSectionRemoved(regionId, section.getSectionIndex());
        }
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void renderopt$onRegionDelete(CallbackInfo ci) {
        int regionId = this.getId();
        if (regionId >= 0) {
            CutoutGreedyTracker.recordRegionClear(regionId);
        }
        MultiDrawBatch slim = this.renderopt$slimCutoutBatch;
        if (slim != null) {
            this.renderopt$slimCutoutBatch = null;
            slim.delete();
        }
        this.renderopt$cutoutSplitActive = false;
        this.renderopt$cutoutSplitEpoch = Long.MIN_VALUE;
    }
}
