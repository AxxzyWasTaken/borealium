package org.aurora.borealium.itemframe;

import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight lifetime counters for Borealium's Item Frame &amp; Map-Art fast path.
 * Updated on the render thread only when telemetry is enabled or during diagnostics/tests.
 */
public final class ItemFrameFastPathStats {
    public static final AtomicLong FULL_FRAMES_CULLED = new AtomicLong();
    public static final AtomicLong BACKING_BOARDS_CULLED = new AtomicLong();
    public static final AtomicLong MAP_FACES_CULLED = new AtomicLong();
    public static final AtomicLong MAP_STATE_CACHE_HITS = new AtomicLong();
    public static final AtomicLong MAP_STATE_CACHE_MISSES = new AtomicLong();
    public static final AtomicLong MAP_ATLAS_TILES_UPLOADED = new AtomicLong();
    public static final AtomicLong FRAME_MODEL_CACHE_HITS = new AtomicLong();

    private ItemFrameFastPathStats() {}

    public static void recordFullFrameCulled(boolean hasMap) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
            BorealiumMetrics.INSTANCE.entitiesCulled.incrementAndGet();
        }
        FULL_FRAMES_CULLED.incrementAndGet();
        if (hasMap) {
            MAP_FACES_CULLED.incrementAndGet();
        }
    }

    public static void recordBackingBoardCulled() {
        BACKING_BOARDS_CULLED.incrementAndGet();
    }

    public static void recordMapFaceCulled() {
        MAP_FACES_CULLED.incrementAndGet();
    }

    public static void recordMapCacheHit() {
        MAP_STATE_CACHE_HITS.incrementAndGet();
    }

    public static void recordMapCacheMiss() {
        MAP_STATE_CACHE_MISSES.incrementAndGet();
    }

    public static void recordAtlasTileUploaded() {
        MAP_ATLAS_TILES_UPLOADED.incrementAndGet();
    }

    public static void recordFrameModelCacheHit() {
        FRAME_MODEL_CACHE_HITS.incrementAndGet();
    }

    public static void resetForTesting() {
        FULL_FRAMES_CULLED.set(0);
        BACKING_BOARDS_CULLED.set(0);
        MAP_FACES_CULLED.set(0);
        MAP_STATE_CACHE_HITS.set(0);
        MAP_STATE_CACHE_MISSES.set(0);
        MAP_ATLAS_TILES_UPLOADED.set(0);
        FRAME_MODEL_CACHE_HITS.set(0);
    }
}
