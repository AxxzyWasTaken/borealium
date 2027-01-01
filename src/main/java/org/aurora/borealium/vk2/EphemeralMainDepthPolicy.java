package org.aurora.borealium.vk2;

import java.util.Locale;

/**
 * Decides whether {@code mainDepth} may use {@code VK_ATTACHMENT_STORE_OP_DONT_CARE} on a world
 * render pass so TBDR GPUs keep the full-resolution {@code D32_SFLOAT} depth buffer purely in
 * on-chip tile SRAM instead of writing ~30+ MB to DRAM at pass end.
 */
public final class EphemeralMainDepthPolicy {
    /** {@code true}, {@code false}, or unset (on in Polydium Mode 2 only). */
    public static final String SYSPROP = "borealium.ephemeralMainDepth";

    private EphemeralMainDepthPolicy() {
    }

    public enum SkipReason {
        NONE("active"),
        DISABLED("disabled (-D" + SYSPROP + " or Polydium mode)"),
        RUNTIME_OFF("switched off at runtime"),
        FALLBACK_LATCHED("safety fallback after unexpected depth consumer"),
        FAST_PATHS_OFF("vk2 dynamic rendering / scoped barriers unavailable"),
        IRIS_SHADERS("Iris shader pack active"),
        INCOMPATIBLE_MOD("incompatible mod installed"),
        GPU_DRIVEN("GPU-driven terrain or Vulkan Hi-Z active"),
        NO_WORLD_RENDER("no world level rendered"),
        MAIN_DEPTH_MISSING("main depth texture unavailable"),
        OIT_TARGETS_NEEDED("OIT targets active"),
        POST_EFFECT_DEPTH("post effect reads main depth"),
        ALWAYS_ON_TOP_DEPTH("always-on-top depth integration active"),
        OCCLUSION_CAPTURE("Polydium OcclusionDepth capture frame"),
        SCREENSHOT_OR_CAPTURE("screenshot or frame capture pending"),
        MENU_BLUR("menu background blur active");

        private final String description;

        SkipReason(String description) {
            this.description = description;
        }

        public String description() {
            return description;
        }
    }

    /** Per-frame inputs, reused across frames to keep the render loop allocation-free. */
    public static final class FrameState {
        public boolean configured;
        public boolean runtimeEnabled;
        public boolean fallbackLatched;
        public boolean fastPathsAvailable;
        public boolean irisShaders;
        public boolean incompatibleMod;
        public boolean gpuDriven;
        public boolean renderingLevel;
        public boolean hasMainDepth;
        public boolean oitTargetsNeeded;
        public boolean postEffectReadsMainDepth;
        public boolean alwaysOnTopDepth;
        public boolean occlusionCaptureDue;
        public boolean screenshotOrCapture;
        public boolean menuBlur;
    }

    /**
     * Unset means on in Mode 2 only. An explicit {@code true} also covers running without Polydium,
     * but never Mode 1, where the required encoder mixins are not applied.
     */
    public static boolean isConfigured(String property, boolean polydiumLoaded, boolean mode2) {
        String value = property == null ? "" : property.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return polydiumLoaded && mode2;
        }
        if (!"true".equals(value)) {
            return false;
        }
        return !polydiumLoaded || mode2;
    }

    public static SkipReason evaluate(FrameState s) {
        if (!s.configured) return SkipReason.DISABLED;
        if (!s.runtimeEnabled) return SkipReason.RUNTIME_OFF;
        if (s.fallbackLatched) return SkipReason.FALLBACK_LATCHED;
        if (!s.fastPathsAvailable) return SkipReason.FAST_PATHS_OFF;
        if (s.irisShaders) return SkipReason.IRIS_SHADERS;
        if (s.incompatibleMod) return SkipReason.INCOMPATIBLE_MOD;
        if (s.gpuDriven) return SkipReason.GPU_DRIVEN;
        if (!s.renderingLevel) return SkipReason.NO_WORLD_RENDER;
        if (!s.hasMainDepth) return SkipReason.MAIN_DEPTH_MISSING;
        if (s.oitTargetsNeeded) return SkipReason.OIT_TARGETS_NEEDED;
        if (s.postEffectReadsMainDepth) return SkipReason.POST_EFFECT_DEPTH;
        if (s.alwaysOnTopDepth) return SkipReason.ALWAYS_ON_TOP_DEPTH;
        if (s.occlusionCaptureDue) return SkipReason.OCCLUSION_CAPTURE;
        if (s.screenshotOrCapture) return SkipReason.SCREENSHOT_OR_CAPTURE;
        if (s.menuBlur) return SkipReason.MENU_BLUR;
        return SkipReason.NONE;
    }
}
