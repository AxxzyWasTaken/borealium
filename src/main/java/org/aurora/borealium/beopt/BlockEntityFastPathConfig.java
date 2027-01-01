package org.aurora.borealium.beopt;

import org.aurora.borealium.api.BorealiumServices;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Runtime configuration, invalidation epoch, and telemetry counters for Borealium's standalone
 * Block Entity Fast Path (Chests, Shulker Boxes, and Bells).
 *
 * <p>All {@code p2beopt.*} mixins automatically stand down in {@code BorealiumMixinPlugin}
 * whenever an external block-entity meshing mod ({@code obe}, {@code betterblockentities},
 * {@code bbe}, {@code enhancedblockentities}, {@code ebe}, {@code ebe-reloaded}, or
 * {@code fastchest}) is loaded. Users can also opt out explicitly via
 * {@code -Dborealium.blockEntityFastPath=false}.</p>
 */
public final class BlockEntityFastPathConfig {
    public static final String PROP_BLOCK_ENTITY_FAST_PATH = "borealium.blockEntityFastPath";

    private static volatile boolean enabled = parseBool(PROP_BLOCK_ENTITY_FAST_PATH, true);
    private static final AtomicInteger EPOCH = new AtomicInteger(1);

    private static final LongAdder chestStateCacheHits = new LongAdder();
    private static final LongAdder chestStateCacheMisses = new LongAdder();
    private static final LongAdder shulkerStateCacheHits = new LongAdder();
    private static final LongAdder shulkerStateCacheMisses = new LongAdder();
    private static final LongAdder bellStateCacheHits = new LongAdder();
    private static final LongAdder bellStateCacheMisses = new LongAdder();
    private static final LongAdder submitCacheHits = new LongAdder();
    private static final LongAdder submitCacheMisses = new LongAdder();
    private static final LongAdder distanceFastCulled = new LongAdder();

    private BlockEntityFastPathConfig() {}

    public static boolean isEnabled() {
        return enabled && BorealiumServices.isActive();
    }

    public static int currentEpoch() {
        return EPOCH.get();
    }

    /**
     * Bumps the global cache epoch (called on resource reload / renderer rebuild), invalidating
     * all cached static {@code BlockEntityRenderState} entries and cached sprite/RenderType pairs.
     */
    public static int invalidateAll() {
        BlockEntitySubmitCache.clearAll();
        return EPOCH.incrementAndGet();
    }

    // --- Telemetry ---

    public static void recordChestStateHit() { chestStateCacheHits.increment(); }
    public static void recordChestStateMiss() { chestStateCacheMisses.increment(); }
    public static void recordShulkerStateHit() { shulkerStateCacheHits.increment(); }
    public static void recordShulkerStateMiss() { shulkerStateCacheMisses.increment(); }
    public static void recordBellStateHit() { bellStateCacheHits.increment(); }
    public static void recordBellStateMiss() { bellStateCacheMisses.increment(); }
    public static void recordSubmitCacheHit() { submitCacheHits.increment(); }
    public static void recordSubmitCacheMiss() { submitCacheMisses.increment(); }
    public static void recordDistanceFastCulled() { distanceFastCulled.increment(); }

    public static long chestStateCacheHits() { return chestStateCacheHits.sum(); }
    public static long chestStateCacheMisses() { return chestStateCacheMisses.sum(); }
    public static long shulkerStateCacheHits() { return shulkerStateCacheHits.sum(); }
    public static long shulkerStateCacheMisses() { return shulkerStateCacheMisses.sum(); }
    public static long bellStateCacheHits() { return bellStateCacheHits.sum(); }
    public static long bellStateCacheMisses() { return bellStateCacheMisses.sum(); }
    public static long submitCacheHits() { return submitCacheHits.sum(); }
    public static long submitCacheMisses() { return submitCacheMisses.sum(); }
    public static long distanceFastCulled() { return distanceFastCulled.sum(); }

    // --- Test hooks ---

    public static void setEnabledForTesting(boolean value) {
        enabled = value;
    }

    public static void resetDefaultsForTesting() {
        enabled = parseBool(PROP_BLOCK_ENTITY_FAST_PATH, true);
    }

    public static void resetCountersForTesting() {
        chestStateCacheHits.reset();
        chestStateCacheMisses.reset();
        shulkerStateCacheHits.reset();
        shulkerStateCacheMisses.reset();
        bellStateCacheHits.reset();
        bellStateCacheMisses.reset();
        submitCacheHits.reset();
        submitCacheMisses.reset();
        distanceFastCulled.reset();
    }

    private static boolean parseBool(String key, boolean defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw.trim());
    }
}
