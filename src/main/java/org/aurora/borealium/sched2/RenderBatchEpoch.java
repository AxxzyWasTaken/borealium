package org.aurora.borealium.sched2;

/**
 * Lightweight monotonic invalidation epochs for render-thread steady-camera caches.
 *
 * <p>Render-thread confined plain {@code long} counters (zero atomic RMW barriers).
 *
 * <ul>
 *   <li>{@link #batchEpoch()} increments whenever any {@code RenderRegion} clears cached draw
 *       batches or is deleted, keeping {@code DefaultChunkRenderer.prepare()} fast-path caches
 *       100% coherent.</li>
 *   <li>{@link #spriteEpoch()} increments whenever any {@code RenderRegion} updates or clears a
 *       section's animated sprites or is deleted, invalidating {@link VisibleSpriteCache} even if
 *       the {@code SortedRenderLists} identity stays unchanged.</li>
 * </ul>
 */
public final class RenderBatchEpoch {
    private static long batchEpoch = 1L;
    private static long spriteEpoch = 1L;
    private static long cullEpoch = 1L;

    private RenderBatchEpoch() {}

    public static long batchEpoch() {
        return batchEpoch;
    }

    public static long bumpBatchEpoch() {
        return ++batchEpoch;
    }

    public static long spriteEpoch() {
        return spriteEpoch;
    }

    public static long bumpSpriteEpoch() {
        return ++spriteEpoch;
    }

    public static long cullEpoch() {
        return cullEpoch;
    }

    public static long bumpCullEpoch() {
        return ++cullEpoch;
    }

    public static void bumpAll() {
        ++batchEpoch;
        ++spriteEpoch;
        ++cullEpoch;
    }
}
