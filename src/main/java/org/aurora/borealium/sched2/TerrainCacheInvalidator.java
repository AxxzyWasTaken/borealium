package org.aurora.borealium.sched2;

/**
 * Duck interface implemented by Sodium's {@code SodiumWorldRenderer} via Mixin so
 * benchmark leg transitions can clear all loaded {@code RenderRegion} cached batches
 * without reflection or direct mixin references.
 */
public interface TerrainCacheInvalidator {
    void borealium$clearAllCachedBatches();

    /**
     * @return {@code true} when Sodium's active {@code RenderSectionManager} has no pending
     *     cull, rebuild, worker, or upload work (or no level is currently loaded).
     */
    default boolean borealium$isMeshRebuildIdle() {
        return true;
    }
}
