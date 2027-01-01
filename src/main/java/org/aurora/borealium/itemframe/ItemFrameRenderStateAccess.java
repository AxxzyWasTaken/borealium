package org.aurora.borealium.itemframe;

/**
 * Duck interface implemented on {@code net.minecraft.client.renderer.entity.state.ItemFrameRenderState}
 * to carry the cached static frame model and solid-backing-wall flag from {@code extractRenderState}
 * to {@code submit} with zero per-frame allocations.
 */
public interface ItemFrameRenderStateAccess {
    ItemFrameModelCache.CachedFrameModel borealium$getCachedFrameModel();

    void borealium$setCachedFrameModel(ItemFrameModelCache.CachedFrameModel model);

    boolean borealium$isBackingBlockSolid();

    void borealium$setBackingBlockSolid(boolean solid);
}
