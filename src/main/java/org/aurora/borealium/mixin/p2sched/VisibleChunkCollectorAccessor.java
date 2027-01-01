package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.VisibleChunkCollector;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@code VisibleChunkCollector.regions} so inline leaf tight-AABB culling can preserve
 * sections containing culled block entities without reflection.
 */
@Mixin(value = VisibleChunkCollector.class, remap = false)
public interface VisibleChunkCollectorAccessor {

    @Accessor("regions")
    RenderRegionManager borealium$getRegions();
}
