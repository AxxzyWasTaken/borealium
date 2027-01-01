package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Maintains lightweight monotonic invalidation epochs in {@link RenderBatchEpoch} whenever a
 * {@link RenderRegion} clears cached indirect draw batches, mutates animated sprite state, or
 * is deleted.
 *
 * <p>Epochs increment unconditionally (plain render-thread {@code long} increment, &lt; 2 ns) so
 * live feature toggles can never leave stale cached batch snapshots pointing at freed
 * {@code pCommands} allocations.
 */
@Mixin(value = RenderRegion.class, remap = false)
public abstract class RenderRegionBatchEpochMixin {

    @Inject(method = "clearAllCachedBatches", at = @At("HEAD"), require = 0)
    private void borealium$onClearAllCachedBatches(CallbackInfo ci) {
        RenderBatchEpoch.bumpBatchEpoch();
    }

    @Inject(method = "clearCachedBatchFor", at = @At("HEAD"), require = 0)
    private void borealium$onClearCachedBatchFor(TerrainRenderPass pass, CallbackInfo ci) {
        RenderBatchEpoch.bumpBatchEpoch();
    }

    @Inject(method = "setSectionRenderState", at = @At("TAIL"), require = 0)
    private void borealium$onSetSectionRenderState(int sectionIndex, BuiltSectionInfo info, CallbackInfo ci) {
        RenderBatchEpoch.bumpSpriteEpoch();
    }

    @Inject(method = "clearSectionRenderState", at = @At("TAIL"), require = 0)
    private void borealium$onClearSectionRenderState(int sectionIndex, CallbackInfo ci) {
        RenderBatchEpoch.bumpSpriteEpoch();
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$onDelete(CallbackInfo ci) {
        RenderBatchEpoch.bumpAll();
    }
}
