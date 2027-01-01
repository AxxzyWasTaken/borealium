package org.aurora.borealium.mixin.p2hiz;

import net.caffeinemc.mods.sodium.client.util.collections.BitArray;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the backing {@code long[64]} solid-only voxel bitmask from Sodium's {@link BitArray}
 * for zero-copy offline inscribed occluder extraction during chunk meshing.
 */
@Mixin(value = BitArray.class, remap = false)
public interface BitArrayAccessor {
    @Accessor("words")
    long[] borealium$getWords();
}
