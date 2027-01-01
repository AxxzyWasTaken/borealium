package org.aurora.borealium.hudtext;

import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;

/**
 * Runtime configuration and kill-switches for Borealium Wave 4 HUD & Prepared-Text optimizations.
 *
 * <p>All hot-path checks read a single volatile master switch via {@link BorealiumServices#isActive()}
 * plus lightweight cached properties so live toggling ({@code /borealium toggle}) and paired
 * A/B/B/A benchmarks work cleanly.</p>
 */
public final class HudTextConfig {
    public static final int DEFAULT_TEXT_CACHE_MAX_ENTRIES = 2048;
    public static final int MIN_TEXT_CACHE_MAX_ENTRIES = 64;
    public static final int MAX_TEXT_CACHE_MAX_ENTRIES = 16384;

    public static final long DEFAULT_TEXT_CACHE_TTL_MS = 1000L;
    public static final long MIN_TEXT_CACHE_TTL_MS = 100L;
    public static final long MAX_TEXT_CACHE_TTL_MS = 30_000L;

    public static final int DEFAULT_HUD_TARGET_HZ = 120;
    /** Minimum 60 Hz guarantees smooth fades, boss bars, cooldown sweeps, and F3 counters. */
    public static final int MIN_HUD_TARGET_HZ = 60;
    public static final int MAX_HUD_TARGET_HZ = 1000;

    private static volatile boolean textCacheEnabledOverride =
            readBooleanProperty("borealium.hudtext.textCache", true);
    private static volatile boolean hudCompositorEnabledOverride =
            readBooleanProperty("borealium.hudtext.hudCompositor", true);
    private static volatile boolean hudAdaptiveFpsGateEnabled =
            readBooleanProperty("borealium.hudtext.adaptiveFpsGate", true);
    private static volatile int textCacheMaxEntries = clamp(
            readIntProperty("borealium.hudtext.textCacheMaxEntries", DEFAULT_TEXT_CACHE_MAX_ENTRIES),
            MIN_TEXT_CACHE_MAX_ENTRIES,
            MAX_TEXT_CACHE_MAX_ENTRIES);
    private static volatile long textCacheTtlNs = clampLong(
            readLongProperty("borealium.hudtext.textCacheTtlMs", DEFAULT_TEXT_CACHE_TTL_MS),
            MIN_TEXT_CACHE_TTL_MS,
            MAX_TEXT_CACHE_TTL_MS) * 1_000_000L;
    private static volatile int hudTargetHz = clamp(
            readIntProperty("borealium.hudtext.hudTargetHz", DEFAULT_HUD_TARGET_HZ),
            MIN_HUD_TARGET_HZ,
            MAX_HUD_TARGET_HZ);

    private HudTextConfig() {}

    /**
     * Returns {@code true} when Prepared-Text caching is enabled and {@code tekst} is absent.
     * Stays active even when {@code gnetum} or {@code exordium} is installed so text shaping
     * inside Gnetum passes and 3D world signs/nametags still benefits, while yielding to Tekst's
     * {@code TextCache} so text runs are never double-hashed or double-cached.
     */
    public static boolean isPreparedTextCacheEnabled() {
        return BorealiumServices.isActive()
                && textCacheEnabledOverride
                && !ModCompatMatrix.hasTekstSafe();
    }

    /**
     * Returns {@code true} when Borealium's offscreen dirty-tile HUD compositor is enabled
     * and no external HUD caching mod ({@code gnetum} or {@code exordium}) is present.
     */
    public static boolean isHudCompositorEnabled() {
        return BorealiumServices.isActive()
                && hudCompositorEnabledOverride
                && !ModCompatMatrix.hasExternalHudModSafe();
    }

    /**
     * When {@code true} (default), the offscreen HUD compositor automatically stays in zero-cost
     * vanilla {@code BYPASS} mode when frame time is too slow to amortize offscreen redraws
     * (e.g. {@code <= 160 FPS} at 120 Hz target) and engages with hysteresis once world FPS
     * exceeds the amortization threshold.
     */
    public static boolean isHudAdaptiveFpsGateEnabled() {
        return hudAdaptiveFpsGateEnabled;
    }

    public static int textCacheMaxEntries() {
        return textCacheMaxEntries;
    }

    public static long textCacheTtlNs() {
        return textCacheTtlNs;
    }

    public static int hudTargetHz() {
        return hudTargetHz;
    }

    /**
     * Target HUD refresh interval in nanoseconds (clamped to {@code [MIN_HUD_TARGET_HZ, MAX_HUD_TARGET_HZ]}).
     */
    public static long hudRefreshIntervalNs() {
        int hz = clamp(hudTargetHz, MIN_HUD_TARGET_HZ, MAX_HUD_TARGET_HZ);
        return 1_000_000_000L / hz;
    }

    // --- Runtime / test setters ---

    public static void setTextCacheEnabled(boolean enabled) {
        textCacheEnabledOverride = enabled;
    }

    public static void setHudCompositorEnabled(boolean enabled) {
        hudCompositorEnabledOverride = enabled;
    }

    public static void setHudAdaptiveFpsGateEnabled(boolean enabled) {
        hudAdaptiveFpsGateEnabled = enabled;
    }

    public static void setTextCacheMaxEntries(int maxEntries) {
        textCacheMaxEntries = clamp(maxEntries, MIN_TEXT_CACHE_MAX_ENTRIES, MAX_TEXT_CACHE_MAX_ENTRIES);
    }

    public static void setTextCacheTtlMs(long ttlMs) {
        textCacheTtlNs = clampLong(ttlMs, MIN_TEXT_CACHE_TTL_MS, MAX_TEXT_CACHE_TTL_MS) * 1_000_000L;
    }

    public static void setHudTargetHz(int hz) {
        hudTargetHz = clamp(hz, MIN_HUD_TARGET_HZ, MAX_HUD_TARGET_HZ);
    }

    private static boolean readBooleanProperty(String key, boolean defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isEmpty()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw);
    }

    private static int readIntProperty(String key, int defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static long readLongProperty(String key, long defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isEmpty()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }
}
