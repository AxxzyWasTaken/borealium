package org.aurora.borealium.sched2;

/**
 * Atomic deallocation and reclaim guards shared by {@code NativeBufferLockFreeMixin} and unit
 * tests. Prevents cross-thread double-free races between {@code NativeBuffer.free()} and
 * {@code NativeBuffer.reclaim(boolean)} as well as constructor-GC null entries in
 * {@code ACTIVE_BUFFERS}.
 */
public final class NativeBufferDeallocGuard {
    private NativeBufferDeallocGuard() {}

    /**
     * Atomically claims deallocation ownership for {@code ref}.
     *
     * @return {@code true} if the caller won ownership and must proceed with
     *         {@code MemoryUtil.nmemFree}; {@code false} if {@code ref} is {@code null} or was
     *         already claimed by another thread.
     */
    public static boolean tryClaimDeallocation(Object ref) {
        if (ref == null) {
            return false;
        }
        if (ref instanceof AtomicBufferReference atomicRef) {
            return atomicRef.borealium$claimDeallocation();
        }
        return true;
    }

    /**
     * Checks whether {@code NativeBuffer.reclaim(boolean)} should skip {@code buf} without calling
     * {@code deallocate(buf)} or logging a spurious leak warning.
     *
     * @return {@code true} if {@code buf} is {@code null} (constructor GC edge case) or has
     *         already been claimed atomically via {@link AtomicBufferReference}.
     */
    public static boolean isAlreadyDeallocatedOrNull(Object buf) {
        if (buf == null) {
            return true;
        }
        return buf instanceof AtomicBufferReference atomicRef && atomicRef.borealium$isDeallocated();
    }
}
