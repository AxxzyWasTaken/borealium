package org.aurora.borealium.cull;

/**
 * Duck-typed tracker mixed into Sodium's {@code ChunkRenderList} to avoid clearing
 * cached {@code MultiDrawBatch} instances when the post-cull sorted section sequence is unchanged.
 */
public interface ChunkRenderListOrderTracker {
    long borealium$getLastOrderSig();
    void borealium$setLastOrderSig(long sig);

    boolean borealium$wasClearedInPrepare();
    void borealium$setClearedInPrepare(boolean cleared);
}
