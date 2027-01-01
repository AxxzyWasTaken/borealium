package org.aurora.borealium.mixin.renderopt;

import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import org.aurora.borealium.renderopt.CutoutMeshScanAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Carries the worker-thread {@code CUTOUT} vertex-alpha scan result directly on Sodium's
 * {@link BuiltSectionMeshParts} so {@code RenderRegionManager.uploadResults} commits per-section
 * non-greedy cleanliness into {@code CutoutGreedyTracker} with zero extra buffer scans.
 */
@Mixin(value = BuiltSectionMeshParts.class, remap = false)
public abstract class BuiltSectionMeshPartsCutoutMixin implements CutoutMeshScanAccess {
    @Unique
    private byte renderopt$cutoutScanState;

    @Override
    public byte borealium$getCutoutScanState() {
        return this.renderopt$cutoutScanState;
    }

    @Override
    public void borealium$setCutoutScanState(byte state) {
        this.renderopt$cutoutScanState = state;
    }
}
