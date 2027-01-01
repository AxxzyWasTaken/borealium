package org.aurora.borealium.sched2;

/**
 * Duck interface mixed into Sodium's {@code NativeBuffer$BufferReference} to guarantee strict
 * at-most-once atomic deallocation across ChunkBuilder worker threads and the Render Thread
 * reclaim loop on weak-memory ARM64 CPUs.
 */
public interface AtomicBufferReference {
    /**
     * Atomically claims exclusive deallocation ownership for the underlying native memory.
     *
     * @return {@code true} for the single winning caller that must invoke
     *         {@code MemoryUtil.nmemFree}, {@code false} if already claimed.
     */
    boolean borealium$claimDeallocation();

    /**
     * Returns {@code true} if deallocation has already been claimed (volatile acquire read).
     */
    boolean borealium$isDeallocated();
}
