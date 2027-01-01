package org.aurora.borealium.mixin.p2sched;

import org.aurora.borealium.sched2.AtomicBufferReference;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Adds an atomic deallocation claim flag to Sodium's {@code NativeBuffer$BufferReference} so
 * {@code NativeBuffer.free()} and {@code NativeBuffer.reclaim(boolean)} can never both pass
 * {@code BufferReference.address} to {@code MemoryUtil.nmemFree} on weak-memory ARM64 CPUs.
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.util.NativeBuffer$BufferReference", remap = false)
public abstract class NativeBufferReferenceMixin implements AtomicBufferReference {
    @Unique
    private final AtomicBoolean borealium$deallocated = new AtomicBoolean(false);

    @Override
    public boolean borealium$claimDeallocation() {
        return this.borealium$deallocated.compareAndSet(false, true);
    }

    @Override
    public boolean borealium$isDeallocated() {
        return this.borealium$deallocated.get();
    }
}
