package org.aurora.borealium.batch;

import org.aurora.borealium.api.BorealiumServices;

/**
 * UMA-aware pre-sizing and smooth growth policy for Sodium's {@code VKIndirectContext}
 * indirect command ring buffer.
 *
 * <p>Sodium's default {@code VKIndirectContext.INITIAL_SIZE} is 512,000 bytes (~25,600 indirect
 * commands, unaligned), which triggers repeated Vulkan {@code MappableRingBuffer} destroy/recreate
 * stalls on Honeykrisp as render distance or visible section count grows. Pre-sizing to a generous
 * 16 KiB-aligned Apple Silicon page multiple (2 MiB default, scaling smoothly with configured UMA
 * headroom) and growing with 50%+ headroom eliminates per-frame ring reallocation hiccups.
 */
public final class IndirectRingSizing {
    /** Apple Silicon hardware VM page size (16 KiB). */
    public static final int PAGE_ALIGN_BYTES = 16 * 1024;

    /** {@code sizeof(VkDrawIndexedIndirectCommand)} in Vulkan. */
    public static final int VK_INDIRECT_COMMAND_BYTES = 20;

    /** Sodium's original unaligned initial indirect ring size. */
    public static final int SODIUM_DEFAULT_INITIAL_BYTES = 512_000;

    /** Default pre-sized indirect ring buffer per slot (2 MiB = 104,857 indirect commands). */
    public static final int DEFAULT_INITIAL_RING_BYTES = 2 * 1024 * 1024;

    /** Upper cap for automatic initial pre-sizing (8 MiB per slot). */
    public static final int MAX_INITIAL_RING_BYTES = 8 * 1024 * 1024;

    /** Minimum headroom added on top of requiredBytes when growing the ring. */
    public static final int MIN_GROWTH_HEADROOM_BYTES = 512 * 1024;

    /** Hard ceiling for ring growth (256 MiB, well below signed 32-bit int overflow). */
    public static final int MAX_RING_BYTES = 256 * 1024 * 1024;

    private IndirectRingSizing() {}

    /**
     * Computes the initial indirect command ring size in bytes based on the active Borealium
     * configuration. Returns {@link #SODIUM_DEFAULT_INITIAL_BYTES} if Borealium or Track 7
     * indirect batch optimization is disabled.
     */
    public static int initialRingBytes() {
        if (!BorealiumServices.isActive() || !BorealiumServices.config().indirectBatchConsolidation()) {
            return SODIUM_DEFAULT_INITIAL_BYTES;
        }
        return initialRingBytesForStagingMiB(BorealiumServices.config().stagingRingMiB());
    }

    /**
     * Pure sizing calculation: scales smoothly from 2 MiB (at &lt;= 64 MiB staging ring) up to
     * 8 MiB (at 256+ MiB staging ring), aligned up to Apple Silicon's 16 KiB page boundary.
     */
    public static int initialRingBytesForStagingMiB(int stagingRingMiB) {
        long scaled = Math.max(0L, (long) stagingRingMiB) * (1024L * 1024L) / 32L;
        long clamped = Math.max(DEFAULT_INITIAL_RING_BYTES, Math.min(scaled, MAX_INITIAL_RING_BYTES));
        return alignUpPage(clamped);
    }

    /**
     * Exact-fit check avoiding Sodium's spurious reallocation when {@code newOffset == currentSize}.
     */
    public static boolean needsReallocation(long newOffset, int currentSize) {
        return newOffset > (long) currentSize;
    }

    /**
     * Computes the next ring buffer size in bytes when {@code requiredBytes > currentSize}.
     * Guarantees:
     * <ul>
     *   <li>Result is strictly greater than {@code currentSize} and at least {@code requiredBytes}.</li>
     *   <li>Includes at least 2x previous size AND at least 50% (min 512 KiB) headroom over
     *       {@code requiredBytes} so back-to-back calls do not trigger cascading reallocations.</li>
     *   <li>Aligned to 16 KiB Apple Silicon page boundaries and safe from 32-bit int overflow.</li>
     * </ul>
     */
    public static int computeGrowthBytes(long requiredBytes, int currentSize) {
        long safeCurrent = Math.max(0L, (long) currentSize);
        long safeRequired = Math.max(requiredBytes, safeCurrent + PAGE_ALIGN_BYTES);
        long headroom = Math.max(safeRequired >>> 1, MIN_GROWTH_HEADROOM_BYTES);
        long withHeadroom = safeRequired + headroom;
        long doubled = safeCurrent * 2L;
        long target = Math.max(doubled, withHeadroom);

        if (target > MAX_RING_BYTES) {
            // Only exceed MAX_RING_BYTES if the caller genuinely demands more than 256 MiB
            long fallback = Math.max(MAX_RING_BYTES, safeRequired);
            long maxAligned = Integer.MAX_VALUE - (PAGE_ALIGN_BYTES - 1);
            if (fallback >= maxAligned) {
                return (int) maxAligned;
            }
            return alignUpPage(fallback);
        }

        return alignUpPage(target);
    }

    public static int alignUpPage(long bytes) {
        if (bytes <= PAGE_ALIGN_BYTES) {
            return PAGE_ALIGN_BYTES;
        }
        long mask = PAGE_ALIGN_BYTES - 1L;
        long aligned = (bytes + mask) & ~mask;
        long maxAligned = Integer.MAX_VALUE - mask;
        return (int) Math.min(aligned, maxAligned);
    }
}
