package org.aurora.borealium.mixin.p2sched;

import it.unimi.dsi.fastutil.longs.Long2ReferenceLinkedOpenHashMap;
import net.caffeinemc.mods.sodium.client.world.cloned.ClonedChunkSection;
import net.caffeinemc.mods.sodium.client.world.cloned.ClonedChunkSectionCache;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@code values().removeIf(...)} wrapper and iterator allocation in
 * {@link ClonedChunkSectionCache#cleanup()} on steady frames when the section clone cache is empty.
 */
@Mixin(value = ClonedChunkSectionCache.class, remap = false)
public abstract class ClonedChunkSectionCacheMixin {

    @Shadow
    @Final
    private Long2ReferenceLinkedOpenHashMap<ClonedChunkSection> positionToEntry;

    @Shadow
    private long time;

    @Shadow
    private static long getMonotonicTimeSource() {
        throw new AssertionError();
    }

    @Inject(method = "cleanup", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$skipEmptyCleanup(CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) != 0 && this.positionToEntry.isEmpty()) {
            this.time = getMonotonicTimeSource();
            ci.cancel();
        }
    }
}
