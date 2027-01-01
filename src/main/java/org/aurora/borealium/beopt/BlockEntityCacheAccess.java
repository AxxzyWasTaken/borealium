package org.aurora.borealium.beopt;

/**
 * Mixin-attached O(1) cache slot on {@link net.minecraft.world.level.block.entity.BlockEntity}
 * for static closed-lid/resting render state reuse. Automatically reclaimed when the block entity
 * is garbage collected on chunk unload.
 */
public interface BlockEntityCacheAccess {
    StaticBlockEntityCacheEntry borealium$getStaticBeCache();

    void borealium$setStaticBeCache(StaticBlockEntityCacheEntry entry);
}
