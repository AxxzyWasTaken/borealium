package org.aurora.borealium.itemframe;

import org.aurora.borealium.api.BorealiumServices;

/**
 * Runtime and bootstrap configuration for Borealium's native Vulkan/UMA Item Frame &amp; Map-Art
 * fast path.
 *
 * <p>Enabled by default; opt out at startup via {@code -Dborealium.itemFrameFastPath=false}.
 * Automatically yields at mixin load time when {@code fast-framerate} ({@code fastframerate} /
 * {@code fast_framerate}) is installed.</p>
 */
public final class ItemFrameFastPathConfig {
    public static final String PROP_ITEM_FRAME_FAST_PATH = "borealium.itemFrameFastPath";
    public static final String PROP_MAP_ATLAS = "borealium.itemFrameMapAtlas";

    private ItemFrameFastPathConfig() {}

    /**
     * Evaluates the {@code -Dborealium.itemFrameFastPath} system property (default {@code true}).
     * Checked by {@code BorealiumMixinPlugin} before mixins load and at runtime.
     */
    public static boolean isEnabledBySystemProperty() {
        String raw = System.getProperty(PROP_ITEM_FRAME_FAST_PATH);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return !"false".equalsIgnoreCase(raw.trim());
    }

    /**
     * Evaluates the {@code -Dborealium.itemFrameMapAtlas} sub-toggle (default {@code true}).
     */
    public static boolean isMapAtlasEnabledBySystemProperty() {
        String raw = System.getProperty(PROP_MAP_ATLAS);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return !"false".equalsIgnoreCase(raw.trim());
    }

    /**
     * Fast hot-path check combining the system-property opt-out with Borealium's volatile
     * {@link BorealiumServices#featureBits} master/entity-opt flags so live A/B toggling works
     * instantaneously.
     */
    public static boolean isRuntimeEnabled() {
        if (!isEnabledBySystemProperty()) {
            return false;
        }
        int bits = BorealiumServices.featureBits;
        return (bits & (BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_ENTITY_PARTICLE_OPT))
                == (BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_ENTITY_PARTICLE_OPT);
    }

    /**
     * Returns {@code true} when client-side multi-map GPU texture atlas batching is active.
     */
    public static boolean isMapAtlasEnabled() {
        return isRuntimeEnabled() && isMapAtlasEnabledBySystemProperty();
    }
}
