package org.aurora.borealium.mixin.p2itemframe;

import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import org.aurora.borealium.itemframe.ItemFrameModelCache;
import org.aurora.borealium.itemframe.ItemFrameRenderStateAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds cached static frame model and solid-backing-wall flags directly onto
 * {@link ItemFrameRenderState} with zero per-frame side-table allocations.
 */
@Mixin(ItemFrameRenderState.class)
public abstract class ItemFrameRenderStateMixin implements ItemFrameRenderStateAccess {
    @Unique
    private ItemFrameModelCache.CachedFrameModel borealium$cachedFrameModel;

    @Unique
    private boolean borealium$backingBlockSolid;

    @Override
    public ItemFrameModelCache.CachedFrameModel borealium$getCachedFrameModel() {
        return this.borealium$cachedFrameModel;
    }

    @Override
    public void borealium$setCachedFrameModel(ItemFrameModelCache.CachedFrameModel model) {
        this.borealium$cachedFrameModel = model;
    }

    @Override
    public boolean borealium$isBackingBlockSolid() {
        return this.borealium$backingBlockSolid;
    }

    @Override
    public void borealium$setBackingBlockSolid(boolean solid) {
        this.borealium$backingBlockSolid = solid;
    }
}
