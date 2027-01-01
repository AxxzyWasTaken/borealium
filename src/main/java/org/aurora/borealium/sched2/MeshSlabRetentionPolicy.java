package org.aurora.borealium.sched2;

/**
 * Pure, unit-testable slab-retention and idle-shrink policy for Sodium's
 * {@code ChunkMeshBufferBuilder}.
 *
 * <p>Eliminates Sodium's per-chunk {@code 21x MemoryUtil.nmemRealloc(2.5 MiB)} calls in
 * {@code start()} (which cross glibc's {@code M_MMAP_THRESHOLD} and broadcast {@code mremap}
 * TLB shootdowns onto the Render Thread's P0 core) while bounding peak native memory on
 * dense megabase chunks and avoiding {@code 0 -> 1 -> 0} allocation oscillation.
 */
public final class MeshSlabRetentionPolicy {
    /** Initial lazy vertex capacity (4096 * 20 B = 80 KiB < 128 KiB glibc M_MMAP_THRESHOLD). */
    public static final int INITIAL_LAZY_VERTICES = 4096;

    /** Maximum slab capacity retained across chunks (65536 * 20 B = 1.25 MiB per builder). */
    public static final int MAX_RETAINED_VERTICES = 65536;

    /** Idle shrink target once a builder remains lightly used for {@link #IDLE_SHRINK_BUILDS} builds. */
    public static final int IDLE_TARGET_VERTICES = 16384;

    /** Low-usage vertex threshold for counting toward idle shrink. */
    public static final int LOW_USAGE_THRESHOLD_VERTICES = 4096;

    /** Consecutive low-usage builds before shrinking a retained slab > {@link #IDLE_TARGET_VERTICES}. */
    public static final int IDLE_SHRINK_BUILDS = 256;

    public enum Action {
        /** Buffer not allocated yet: defer allocation until first {@code push()}. */
        LAZY_SKIP,
        /** Retain existing slab buffer in-place with zero {@code nmemRealloc} calls. */
        RETAIN,
        /** Shrink oversized or long-idle slab buffer to {@link Decision#targetVertices()}. */
        SHRINK
    }

    public record Decision(Action action, int targetVertices, int nextLowUsageStreak) {}

    private MeshSlabRetentionPolicy() {}

    /**
     * Decides how {@code ChunkMeshBufferBuilder.start()} should manage its native slab buffer.
     *
     * @param hasBuffer       whether the native buffer is currently allocated
     * @param currentCapacity current allocated capacity in vertices
     * @param lastUsedVertices vertex count written during the previous chunk build
     * @param lowUsageStreak  consecutive prior builds with {@code lastUsedVertices <= LOW_USAGE_THRESHOLD_VERTICES}
     */
    public static Decision decideOnStart(
            boolean hasBuffer,
            int currentCapacity,
            int lastUsedVertices,
            int lowUsageStreak
    ) {
        if (!hasBuffer || currentCapacity <= 0) {
            return new Decision(Action.LAZY_SKIP, 0, 0);
        }

        // Immediately trim freak dense-chunk spikes above MAX_RETAINED_VERTICES back to the high-water cap.
        if (currentCapacity > MAX_RETAINED_VERTICES) {
            return new Decision(Action.SHRINK, MAX_RETAINED_VERTICES, 0);
        }

        int nextStreak;
        if (lastUsedVertices <= LOW_USAGE_THRESHOLD_VERTICES) {
            nextStreak = Math.min(IDLE_SHRINK_BUILDS, Math.max(0, lowUsageStreak) + 1);
        } else {
            nextStreak = 0;
        }

        // Hysteresis shrink only after sustained idle/low usage, never oscillating on alternating chunks.
        if (currentCapacity > IDLE_TARGET_VERTICES && nextStreak >= IDLE_SHRINK_BUILDS) {
            return new Decision(Action.SHRINK, IDLE_TARGET_VERTICES, 0);
        }

        return new Decision(Action.RETAIN, currentCapacity, nextStreak);
    }

    /**
     * Computes the target vertex capacity when {@code grow(needed)} is triggered on a lazily
     * unallocated or full builder.
     */
    public static int computeGrowCapacity(boolean hasBuffer, int currentCapacity, int vertexCount, int needed) {
        int minRequired = Math.max(0, vertexCount) + Math.max(4, needed);
        if (!hasBuffer || currentCapacity <= 0) {
            int cap = INITIAL_LAZY_VERTICES;
            while (cap < minRequired && cap > 0 && cap < (Integer.MAX_VALUE >>> 1)) {
                cap <<= 1;
            }
            return Math.max(cap, minRequired);
        }
        long doubled = (long) currentCapacity * 2L;
        long target = Math.max(doubled, (long) minRequired);
        return (int) Math.min(Integer.MAX_VALUE - 16, target);
    }
}
