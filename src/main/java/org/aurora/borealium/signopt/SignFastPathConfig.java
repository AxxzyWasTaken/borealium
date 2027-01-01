package org.aurora.borealium.signopt;

import org.aurora.borealium.api.BorealiumServices;

import java.util.concurrent.atomic.LongAdder;

/**
 * Runtime configuration and telemetry counters for Borealium's Sign Text Back-Face/Distance
 * Culling and 4-Tap Glowing Outline fast path.
 *
 * <p>Opt-out properties:</p>
 * <ul>
 *   <li>{@code -Dborealium.signFastPath=false} disables all sign text culling, caching, and
 *       outline optimizations (default {@code true}).</li>
 *   <li>{@code -Dborealium.signFastOutline=false} restores vanilla 8-tap glowing sign outlines
 *       while keeping back-face, empty-sign, and distance culling active (default {@code true}).</li>
 *   <li>{@code -Dborealium.signTextMaxDistance=<blocks>} sets max sign text render distance
 *       in blocks (default {@code 64.0}, clamped {@code [8.0, 256.0]}; bypassed while scoping).</li>
 * </ul>
 */
public final class SignFastPathConfig {
    public static final String PROP_SIGN_FAST_PATH = "borealium.signFastPath";
    public static final String PROP_SIGN_FAST_OUTLINE = "borealium.signFastOutline";
    public static final String PROP_SIGN_TEXT_MAX_DISTANCE = "borealium.signTextMaxDistance";

    public static final double DEFAULT_MAX_TEXT_DISTANCE = 64.0;
    public static final double MIN_MAX_TEXT_DISTANCE = 8.0;
    public static final double MAX_MAX_TEXT_DISTANCE = 256.0;

    private static volatile boolean enabled = parseBool(PROP_SIGN_FAST_PATH, true);
    private static volatile boolean fastOutline = parseBool(PROP_SIGN_FAST_OUTLINE, true);
    private static volatile double maxTextDistance = parseDistance(PROP_SIGN_TEXT_MAX_DISTANCE, DEFAULT_MAX_TEXT_DISTANCE);

    private static final LongAdder frontFacesCulled = new LongAdder();
    private static final LongAdder backFacesCulled = new LongAdder();
    private static final LongAdder emptyFacesSkipped = new LongAdder();
    private static final LongAdder emptyLinesSkipped = new LongAdder();
    private static final LongAdder distanceCulled = new LongAdder();
    private static final LongAdder fastOutlinesBuilt = new LongAdder();
    private static final LongAdder lineCacheHits = new LongAdder();
    private static final LongAdder lineCacheMisses = new LongAdder();

    private SignFastPathConfig() {}

    public static boolean isEnabled() {
        return enabled && BorealiumServices.isActive();
    }

    public static boolean isFastOutlineEnabled() {
        return enabled && fastOutline && BorealiumServices.isActive();
    }

    public static double maxTextDistance() {
        return maxTextDistance;
    }

    public static double maxTextDistanceSqr() {
        double d = maxTextDistance;
        return d * d;
    }

    // --- Telemetry recorders ---

    public static void recordFrontFaceCulled() { frontFacesCulled.increment(); }
    public static void recordBackFaceCulled() { backFacesCulled.increment(); }
    public static void recordEmptyFaceSkipped() { emptyFacesSkipped.increment(); }
    public static void recordEmptyLineSkipped() { emptyLinesSkipped.increment(); }
    public static void recordDistanceCulled() { distanceCulled.increment(); }
    public static void recordFastOutlineBuilt() { fastOutlinesBuilt.increment(); }
    public static void recordLineCacheHit() { lineCacheHits.increment(); }
    public static void recordLineCacheMiss() { lineCacheMisses.increment(); }

    public static long frontFacesCulled() { return frontFacesCulled.sum(); }
    public static long backFacesCulled() { return backFacesCulled.sum(); }
    public static long emptyFacesSkipped() { return emptyFacesSkipped.sum(); }
    public static long emptyLinesSkipped() { return emptyLinesSkipped.sum(); }
    public static long distanceCulled() { return distanceCulled.sum(); }
    public static long fastOutlinesBuilt() { return fastOutlinesBuilt.sum(); }
    public static long lineCacheHits() { return lineCacheHits.sum(); }
    public static long lineCacheMisses() { return lineCacheMisses.sum(); }

    // --- Test / runtime override hooks ---

    public static void setEnabledForTesting(boolean value) {
        enabled = value;
    }

    public static void setFastOutlineForTesting(boolean value) {
        fastOutline = value;
    }

    public static void setMaxTextDistanceForTesting(double blocks) {
        maxTextDistance = clampDistance(blocks);
    }

    public static void resetDefaultsForTesting() {
        enabled = parseBool(PROP_SIGN_FAST_PATH, true);
        fastOutline = parseBool(PROP_SIGN_FAST_OUTLINE, true);
        maxTextDistance = parseDistance(PROP_SIGN_TEXT_MAX_DISTANCE, DEFAULT_MAX_TEXT_DISTANCE);
    }

    public static void resetCountersForTesting() {
        frontFacesCulled.reset();
        backFacesCulled.reset();
        emptyFacesSkipped.reset();
        emptyLinesSkipped.reset();
        distanceCulled.reset();
        fastOutlinesBuilt.reset();
        lineCacheHits.reset();
        lineCacheMisses.reset();
    }

    private static boolean parseBool(String key, boolean defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static double parseDistance(String key, double defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            double parsed = Double.parseDouble(raw.trim());
            return Double.isFinite(parsed) ? clampDistance(parsed) : defaultValue;
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static double clampDistance(double blocks) {
        if (blocks < MIN_MAX_TEXT_DISTANCE) {
            return MIN_MAX_TEXT_DISTANCE;
        }
        if (blocks > MAX_MAX_TEXT_DISTANCE) {
            return MAX_MAX_TEXT_DISTANCE;
        }
        return blocks;
    }
}
