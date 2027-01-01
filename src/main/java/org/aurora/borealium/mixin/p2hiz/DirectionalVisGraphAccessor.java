package org.aurora.borealium.mixin.p2hiz;

import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.DirectionalVisGraph;
import net.caffeinemc.mods.sodium.client.util.collections.BitArray;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes Sodium's {@link DirectionalVisGraph} solid-only {@link BitArray} and filled-voxel count
 * (populated strictly from {@code BlockState.isSolidRender()}) so Phase 2 Wave 2E extracts
 * conservative inscribed solid boxes with zero overhead inside the 4,096-voxel meshing loop.
 */
@Mixin(value = DirectionalVisGraph.class, remap = false)
public interface DirectionalVisGraphAccessor {
    @Accessor("blocks")
    BitArray borealium$getBlocks();

    @Accessor("filled")
    int borealium$getFilled();
}
