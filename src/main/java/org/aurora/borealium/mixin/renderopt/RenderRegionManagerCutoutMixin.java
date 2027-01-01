package org.aurora.borealium.mixin.renderopt;

import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import org.aurora.borealium.shader.CutoutGreedyTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * Tracks per-section {@code CUTOUT} greedy/alpha cleanliness across Sodium mesh uploads and
 * clears tracker state when the region manager is destroyed.
 *
 * <p>Scans any unscanned {@code CUTOUT} mesh at {@code uploadResults} HEAD (while off-heap
 * {@code NativeBuffer}s are still alive) and commits per-section state at RETURN (after
 * {@code region.getOrAcquireId} has assigned the region ID for newly created regions).</p>
 */
@Mixin(value = RenderRegionManager.class, remap = false)
public abstract class RenderRegionManagerCutoutMixin {

    @Inject(
            method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$prepareCutoutScans(
            RenderRegion region,
            Collection<BuilderTaskOutput> results,
            UniformBufferManager uniformBufferManager,
            CallbackInfo ci) {
        CutoutGreedyTracker.prepareUploadScans(results);
    }

    @Inject(
            method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
            at = @At("RETURN"),
            require = 0)
    private void renderopt$commitCutoutScans(
            RenderRegion region,
            Collection<BuilderTaskOutput> results,
            UniformBufferManager uniformBufferManager,
            CallbackInfo ci) {
        if (region != null) {
            CutoutGreedyTracker.commitUploadedResults(region.getId(), results);
        }
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void renderopt$clearCutoutTrackerOnDelete(CallbackInfo ci) {
        CutoutGreedyTracker.clearAll();
    }
}
