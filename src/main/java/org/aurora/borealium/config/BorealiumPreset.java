package org.aurora.borealium.config;

import net.minecraft.network.chat.Component;

import java.util.Locale;

/**
 * Built-in one-click optimization presets for Borealium on Apple Silicon + Sodium.
 */
public enum BorealiumPreset {
    /**
     * Default preset: TBDR shaders + Early-Z + strip dead RGSS + NEON lossless quad opt +
     * tight AABB + front-to-back sort + UMA 64 MiB + indirect batching + P-core pinning;
     * greedy quad merging OFF for 100% resource-pack safety.
     */
    BALANCED("Balanced", "borealium.preset.balanced", "borealium.preset.balanced.desc"),

    /**
     * Maximum throughput preset: enables fast nearest sampling, greedy quad merging,
     * Vulkan Hi-Z occlusion culling, 96 MiB UMA staging ring, and aggressive particle LOD.
     */
    MAX_FPS("Max FPS", "borealium.preset.max_fps", "borealium.preset.max_fps.desc"),

    /**
     * Zero-visual-change preset: P-core pinning + UMA staging + indirect draw coalescing +
     * front-to-back TBDR sorting + Early-Z only.
     */
    ULTRA_SAFE("Ultra Safe", "borealium.preset.ultra_safe", "borealium.preset.ultra_safe.desc"),

    /**
     * Instant vanilla-Sodium passthrough for live A/B FPS comparison.
     */
    DISABLED("Disabled", "borealium.preset.disabled", "borealium.preset.disabled.desc");

    private final String displayName;
    private final String translationKey;
    private final String descriptionKey;

    BorealiumPreset(String displayName, String translationKey, String descriptionKey) {
        this.displayName = displayName;
        this.translationKey = translationKey;
        this.descriptionKey = descriptionKey;
    }

    public String displayName() {
        return displayName;
    }

    public String translationKey() {
        return translationKey;
    }

    public String descriptionKey() {
        return descriptionKey;
    }

    public Component toComponent() {
        return Component.translatableWithFallback(translationKey, displayName);
    }

    public Component descriptionComponent() {
        return Component.translatableWithFallback(descriptionKey, displayName);
    }

    public static BorealiumPreset fromName(String raw) {
        if (raw == null || raw.isBlank()) {
            return BALANCED;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        for (BorealiumPreset preset : values()) {
            if (preset.name().equals(normalized)) {
                return preset;
            }
        }
        return BALANCED;
    }
}
