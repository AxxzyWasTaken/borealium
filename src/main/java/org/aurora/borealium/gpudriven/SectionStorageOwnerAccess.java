package org.aurora.borealium.gpudriven;

import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;

/**
 * Duck interface implemented on Sodium's {@code SectionRenderDataStorage} associating each
 * non-translucent storage instance with its owning {@link RenderRegion} and pass index
 * ({@code 0 = SOLID}, {@code 1 = CUTOUT}) for O(1) incremental GPU metadata updates.
 */
public interface SectionStorageOwnerAccess {
    void gpudriven$setOwner(RenderRegion region, int passIndex);

    RenderRegion gpudriven$region();

    int gpudriven$passIndex();
}
