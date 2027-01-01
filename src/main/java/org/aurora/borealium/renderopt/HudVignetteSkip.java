package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Wave 7B visually-lossless HUD vignette no-op skip and daylight decay-tail quantization snap
 * ({@code -Dborealium.vignetteNoOpSkip}, default {@code true}).
 *
 * <p>MC 26.3's {@link RenderPipelines#VIGNETTE} uses subtractive blend
 * {@code BlendFunction(ZERO, ONE_MINUS_SRC_COLOR, ZERO, ONE)}, yielding
 * {@code dst.rgb *= (1.0 - tex.rgb * color.rgb)} and {@code dst.a = dst.a}. When
 * {@code color == 0xFF000000} ({@code R = G = B = 0}), every pixel multiplies destination RGB
 * by {@code 1.0 - 0.0 = 1.0} and preserves alpha identically — skipping the fullscreen blended
 * quad is 100% pixel-exact while preserving all cave darkening ({@code >= 1/255}) and
 * world-border red warning tints ({@code G/B >= 1/255}).</p>
 *
 * <p>In addition, MC 26.3's {@code Hud.updateVignetteBrightness} decays {@code vignetteBrightness}
 * exponentially ({@code *= 0.99f} per tick) toward {@code 0.0f} in daylight. Once a strictly
 * decaying value drops below the half-LSB 8-bit quantization floor ({@code < 0.5f / 255.0f},
 * where {@code ARGB.as8BitChannel(f) = Mth.floor(f * 255.0f)} is already {@code 0}), snapping
 * {@code vignetteBrightness = 0.0f} eliminates the lingering floating-point decay tail cleanly
 * without affecting rising transitions (e.g., entering a dark cave).</p>
 */
public final class HudVignetteSkip {
    /** System property kill-switch ({@code true} by default; {@code false} disables for A/B). */
    public static final String SYSPROP = "borealium.vignetteNoOpSkip";

    /** ARGB color whose RGB channels are all zero (strict mathematical no-op under {@code VIGNETTE} blend). */
    public static final int NO_OP_VIGNETTE_COLOR = 0xFF000000;

    /** Half-LSB 8-bit quantization floor ({@code 0.5 / 255.0}); strictly below the 1-LSB visibility threshold. */
    public static final float QUANTIZATION_SNAP_FLOOR = 0.5f / 255.0f;

    private static volatile Boolean configured;
    private static volatile Boolean configuredOverrideForTesting;
    private static volatile Boolean enabledOverrideForTesting;

    private static final AtomicLong BLITS_SKIPPED = new AtomicLong();
    private static final AtomicLong BLITS_SUBMITTED = new AtomicLong();
    private static final AtomicLong QUANTIZATION_SNAPS = new AtomicLong();

    private HudVignetteSkip() {}

    /**
     * Parses the {@value #SYSPROP} property value (unset/blank defaults to {@code true}).
     */
    public static boolean parseConfiguredProperty(String property) {
        if (property == null) {
            return true;
        }
        String trimmed = property.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return true;
        }
        return Boolean.parseBoolean(trimmed);
    }

    /**
     * Returns whether {@value #SYSPROP} is configured on (defaults to {@code true}).
     */
    public static boolean isConfigured() {
        Boolean override = configuredOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean cached = configured;
        if (cached == null) {
            cached = parseConfiguredProperty(System.getProperty(SYSPROP));
            configured = cached;
        }
        return cached;
    }

    /**
     * Returns {@code true} when Borealium's vignette no-op skip is active for the current frame:
     * {@value #SYSPROP} is enabled, Borealium master optimizations are enabled, and no external
     * shader pack (Iris/Vitrail) is currently active.
     */
    public static boolean isActive() {
        if (!isConfigured()) {
            return false;
        }
        Boolean enabledOverride = enabledOverrideForTesting;
        boolean masterEnabled = (enabledOverride != null) ? enabledOverride : RenderOptConfig.isEnabled();
        return masterEnabled && !ShaderPackCompatGuard.isExternalShaderPackActive();
    }

    /**
     * Pure color check: returns {@code true} ONLY when {@code argbColor == 0xFF000000}
     * (all RGB channels strictly zero). Any cave vignette ({@code >= 1/255}) or world-border
     * warning tint (any non-zero R, G, or B channel) returns {@code false}.
     */
    public static boolean isNoOpColor(int argbColor) {
        return argbColor == NO_OP_VIGNETTE_COLOR;
    }

    /**
     * Pure predicate deciding whether a vignette blit should be skipped.
     */
    public static boolean shouldSkipVignette(boolean isVignettePipeline, int argbColor) {
        return isVignettePipeline && isNoOpColor(argbColor) && isActive();
    }

    /**
     * Runtime predicate invoked from {@code HudVignetteMixin} at {@code Hud.extractVignette}.
     */
    public static boolean shouldSkipBlit(RenderPipeline pipeline, int argbColor) {
        return shouldSkipVignette(pipeline == RenderPipelines.VIGNETTE, argbColor);
    }

    /**
     * Snaps a strictly decaying sub-LSB {@code vignetteBrightness} value to {@code 0.0f}.
     *
     * <p>Only snaps when {@code after < before} (strictly decaying toward daylight {@code 0.0f})
     * and {@code after < 0.5f / 255.0f}. Rising values (such as entering a dark cave from
     * {@code 0.0f}) and visible values ({@code >= 0.5f / 255.0f}) are returned unchanged.</p>
     */
    public static float snapDecayingBrightness(float before, float after) {
        if (after <= 0.0f) {
            return 0.0f;
        }
        if (after < before && after < QUANTIZATION_SNAP_FLOOR) {
            return 0.0f;
        }
        return after;
    }

    public static void recordBlitSkipped() {
        BLITS_SKIPPED.incrementAndGet();
    }

    public static void recordBlitSubmitted() {
        BLITS_SUBMITTED.incrementAndGet();
    }

    public static void recordQuantizationSnap() {
        QUANTIZATION_SNAPS.incrementAndGet();
    }

    public static long blitsSkipped() {
        return BLITS_SKIPPED.get();
    }

    public static long blitsSubmitted() {
        return BLITS_SUBMITTED.get();
    }

    public static long quantizationSnaps() {
        return QUANTIZATION_SNAPS.get();
    }

    /**
     * Compact status string for {@code /borealium status}.
     */
    public static String statusText() {
        if (!isConfigured()) {
            return "vignetteSkip=off";
        }
        long skipped = BLITS_SKIPPED.get();
        long total = skipped + BLITS_SUBMITTED.get();
        long snaps = QUANTIZATION_SNAPS.get();
        return "vignetteSkip=ON (" + skipped + "/" + total + ", snaps=" + snaps + ")";
    }

    // --- Test helpers ---

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static void setEnabledForTesting(Boolean value) {
        enabledOverrideForTesting = value;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        enabledOverrideForTesting = null;
        configured = null;
        BLITS_SKIPPED.set(0L);
        BLITS_SUBMITTED.set(0L);
        QUANTIZATION_SNAPS.set(0L);
    }
}
