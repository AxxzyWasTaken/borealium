package org.aurora.borealium.mixin.gpudriven;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import org.aurora.borealium.gpudriven.ChunkRenderListGpuDrivenAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Exposes Sodium's 256-bit {@code sectionsWithGeometryMap} bitmask per visible region to
 * Borealium's GPU-driven compute culler so Phase 1 strictly respects Sodium's BFS graph and
 * cylindrical fog occlusion with zero per-section CPU iteration.
 */
@Mixin(value = ChunkRenderList.class, remap = false)
public abstract class ChunkRenderListGpuDrivenMixin implements ChunkRenderListGpuDrivenAccess {
    @Shadow
    @Final
    private long[] sectionsWithGeometryMap;

    @Override
    public long[] gpudriven$sectionsWithGeometryMap() {
        return this.sectionsWithGeometryMap;
    }
}
