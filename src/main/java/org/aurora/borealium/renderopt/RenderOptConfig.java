package org.aurora.borealium.renderopt;

import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;

/**
 * Central gating and safe compatibility helpers for Borealium Lane C render optimizations.
 *
 * <p>Every optimization in {@code org.aurora.borealium.renderopt} and its corresponding
 * renderopt mixins checks {@link #isEnabled()} via
 * {@link BorealiumServices#isActive()} so live toggling ({@code /borealium toggle}) and
 * paired A/B/B/A benchmarks ({@code /borealium bench}) produce clean comparisons with a
 * single volatile load.</p>
 */
public final class RenderOptConfig {
    public static final String SYSPROP_STABILIZE_SETTLED_PUSH_CONSTANTS =
            "borealium.stabilizeSettledPushConstants";
    public static final String SYSPROP_SPLIT_NON_GREEDY_CUTOUT =
            "borealium.splitNonGreedyCutout";

    private static final boolean DEFAULT_STABILIZE_SETTLED_PUSH_CONSTANTS =
            parseStabilizeSettledPushConstants(System.getProperty(SYSPROP_STABILIZE_SETTLED_PUSH_CONSTANTS));
    private static final boolean DEFAULT_SPLIT_NON_GREEDY_CUTOUT =
            parseSplitNonGreedyCutout(System.getProperty(SYSPROP_SPLIT_NON_GREEDY_CUTOUT));

    private static volatile Boolean stabilizeSettledPushConstantsOverrideForTesting;
    private static volatile Boolean splitNonGreedyCutoutOverrideForTesting;

    private RenderOptConfig() {}

    /**
     * Master runtime enable gate backed directly by {@link BorealiumServices#isActive()}.
     */
    public static boolean isEnabled() {
        return BorealiumServices.isActive();
    }

    /**
     * Checks whether Polydium is loaded without failing in offline unit-test environments.
     */
    public static boolean hasPolydiumSafe() {
        try {
            return ModCompatMatrix.hasPolydiumSafe();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Checks whether Polydium is loaded AND owns the Vulkan backend (i.e. surgical Vulkan
     * takeover is disabled or MixinSquared is unavailable).
     */
    public static boolean isPolydiumLegacyVulkanActiveSafe() {
        try {
            return ModCompatMatrix.isPolydiumLegacyVulkanActiveSafe();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Checks whether a blur post-process mod ({@code blur} or {@code polyblur}) is loaded
     * without failing in offline unit-test environments.
     */
    public static boolean hasBlurModSafe() {
        try {
            return ModCompatMatrix.hasBlurModSafe();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Checks whether an Iris shader pack is currently active without failing in offline
     * unit-test environments where {@code FabricLoader} is absent.
     */
    public static boolean isIrisShaderActiveSafe() {
        try {
            return ModCompatMatrix.isIrisShaderActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Kill-switch for 3D HUD deferred depth clear fusion ({@code hasHand == true} and {@code false}). */
    public static boolean isHud3dDepthFusionEnabled() {
        return readBooleanProperty("borealium.renderopt.hud3dDepthFusion", true);
    }

    /** Kill-switch for skipping {@code integrate3DHudDepth()} when no active post-effect reads main depth. */
    public static boolean isHud3dIntegrateSkipEnabled() {
        return readBooleanProperty("borealium.renderopt.hud3dIntegrateSkip", true);
    }

    /** Kill-switch for Fast Path A ({@code CloudStatus.FANCY} 2-pass in-tile draw inside {@code mainPass}). */
    public static boolean isOitFancyCloudsInMainEnabled() {
        return readBooleanProperty("borealium.renderopt.oitFancyCloudsInMain", true);
    }

    /** Kill-switch for Fast Path B ({@code OIT_FLAT_CLOUDS} rendered directly against {@code mainDepth}). */
    public static boolean isOitFastCloudsMainDepthEnabled() {
        return readBooleanProperty("borealium.renderopt.oitFastCloudsMainDepth", true);
    }

    /**
     * Kill-switch for writing constant {@code 0} into settled terrain push constants
     * ({@code u_CurrentTime} / {@code timeAndId.x}) and skipping {@code System.currentTimeMillis()}
     * when drawing with a {@code BOREALIUM_FADE_NONE} pipeline ({@code -Dborealium.stabilizeSettledPushConstants},
     * default {@code true}).
     */
    public static boolean isStabilizeSettledPushConstantsEnabled() {
        Boolean override = stabilizeSettledPushConstantsOverrideForTesting;
        return override != null ? override : DEFAULT_STABILIZE_SETTLED_PUSH_CONSTANTS;
    }

    public static boolean parseStabilizeSettledPushConstants(String value) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        return !"false".equalsIgnoreCase(value.trim());
    }

    public static void setStabilizeSettledPushConstantsForTesting(Boolean override) {
        stabilizeSettledPushConstantsOverrideForTesting = override;
    }

    /**
     * Startup kill-switch for splitting non-greedy, opaque-vertex-alpha {@code CUTOUT} regions
     * onto a slim {@code BOREALIUM_VANILLA_ONLY + BOREALIUM_CUTOUT_RGB_COLOR} companion pipeline
     * ({@code -Dborealium.splitNonGreedyCutout}, default {@code true}).
     */
    public static boolean isSplitNonGreedyCutoutEnabled() {
        Boolean override = splitNonGreedyCutoutOverrideForTesting;
        return override != null ? override : DEFAULT_SPLIT_NON_GREEDY_CUTOUT;
    }

    public static boolean parseSplitNonGreedyCutout(String value) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        String trimmed = value.trim();
        return !"false".equalsIgnoreCase(trimmed)
                && !"0".equals(trimmed)
                && !"off".equalsIgnoreCase(trimmed);
    }

    public static void setSplitNonGreedyCutoutForTesting(Boolean override) {
        splitNonGreedyCutoutOverrideForTesting = override;
    }

    private static boolean readBooleanProperty(String key, boolean defaultValue) {
        String value = System.getProperty(key);
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value);
    }
}
