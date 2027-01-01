package org.aurora.borealium.mixin.p2beopt;

import net.minecraft.world.level.block.entity.BlockEntity;
import org.aurora.borealium.beopt.BlockEntityCacheAccess;
import org.aurora.borealium.beopt.StaticBlockEntityCacheEntry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Attaches an O(1) static render-state cache slot directly to {@link BlockEntity} so cached
 * closed-lid/resting render states avoid map lookups and are automatically GC'd on chunk unload.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} whenever {@code obe},
 * {@code betterblockentities}, {@code bbe}, {@code enhancedblockentities}, {@code ebe},
 * {@code ebe-reloaded}, or {@code fastchest} is loaded.</p>
 */
@Mixin(value = BlockEntity.class, remap = false)
public abstract class BlockEntityCacheSlotMixin implements BlockEntityCacheAccess {

    @Unique
    private StaticBlockEntityCacheEntry borealium$staticBeCache;

    @Override
    public StaticBlockEntityCacheEntry borealium$getStaticBeCache() {
        return this.borealium$staticBeCache;
    }

    @Override
    public void borealium$setStaticBeCache(StaticBlockEntityCacheEntry entry) {
        this.borealium$staticBeCache = entry;
    }
}
