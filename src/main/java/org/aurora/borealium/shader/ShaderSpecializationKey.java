package org.aurora.borealium.shader;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumPreset;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable Track 2 V3 specialization snapshot for Sodium terrain shaders targeting Apple AGX3B TBDR.
 *
 * <p>Replaces legacy {@code BOREALIUM_EARLY_Z} (harmful on Honeykrisp; blocks early depth-write
 * hoisting and risks Z-hole regressions) and terrain {@code BOREALIUM_FP16_MATH} (no-op {@code mediump}
 * / +19% regression under {@code float16_t}) with five compiler-verified dimensions:
 * {@link FadeMode}, {@link SamplingMode}, {@link FogMode}, {@link PassKind}, and {@link GreedySupport}.</p>
 */
public record ShaderSpecializationKey(
    boolean active,
    FadeMode fadeMode,
    SamplingMode samplingMode,
    FogMode fogMode,
    GreedySupport greedySupport,
    boolean externalShaderPackActive
) {
    public enum FadeMode {
        /** Discard-free settled terrain path; restores AGX_PASS_TYPE_OPAQUE hardware HSR on SOLID. */
        NONE,
        /** SGVulkanite 4x4 integer Bayer dither hoisted to line 1 of fragment main(). */
        BAYER,
        /** Vanilla Sodium smooth fade-to-fog path. */
        FOG_FADE
    }

    public enum SamplingMode {
        /** Hardware texture() / textureGrad() with zero derivative ALU on vanilla quads. */
        HW_FAST,
        /** Sodium's exact sub-texel sharp nearest antialiasing (sampleNearest). */
        EXACT_NEAREST,
        /** Sodium's RGSS with close-up blendFactor <= 0.0 early-out to sampleNearest. */
        RGSS_EARLY_OUT
    }

    public enum FogMode {
        /** Default per-pixel branchless preamble-hoisted zero-NaN fog. */
        PER_PIXEL_BRANCHLESS,
        /** Opt-in per-vertex fog (auto-disabled under dense/underwater/lava/blindness/span<64 fog). */
        PER_VERTEX,
        /** Fog disabled (distance fog skipped). */
        DISABLED
    }

    public enum PassKind {
        SOLID,
        CUTOUT,
        TRANSLUCENT,
        OIT;

        public static PassKind of(boolean isTranslucent, boolean supportsFragmentDiscard, boolean isOit) {
            if (isOit) {
                return OIT;
            }
            if (isTranslucent) {
                return TRANSLUCENT;
            }
            return supportsFragmentDiscard ? CUTOUT : SOLID;
        }
    }

    public enum GreedySupport {
        /**
         * Unified V3 36B-user UVS path supporting both external {@code greedy_meshing} and vanilla
         * quads across every pass (required when external {@code greedy_meshing} is loaded, since
         * it emits merged quads onto {@code CUTOUT} grass-side and emissive overlays as well as
         * {@code SOLID}).
         */
        AUTO_UNIFIED,
        /**
         * Unified V3 greedy unpack on {@code SOLID} only; {@code CUTOUT}, {@code TRANSLUCENT}, and
         * {@code OIT} specialize to {@code BOREALIUM_VANILLA_ONLY} (dropping {@code v_PackedOrigin}
         * and the greedy unpack branch). Used when Borealium's native {@code NeonQuadOptimizer}
         * greedy merging is active without the external {@code greedy_meshing} mod, as native
         * merging emits greedy quads strictly on {@code SOLID}.
         */
        SOLID_ONLY,
        /** Lean vanilla-only path dropping v_PackedOrigin and greedy branch when greedy merging is absent. */
        VANILLA_ONLY
    }

    public static final ShaderSpecializationKey DISABLED = new ShaderSpecializationKey(
        false,
        FadeMode.FOG_FADE,
        SamplingMode.EXACT_NEAREST,
        FogMode.PER_PIXEL_BRANCHLESS,
        GreedySupport.VANILLA_ONLY,
        false
    );

    public static ShaderSpecializationKey from(
        BorealiumConfigView config,
        boolean pixelFilteringNearest,
        boolean mcUseRgss,
        boolean externalShaderPackActive
    ) {
        return from(
            config,
            pixelFilteringNearest,
            mcUseRgss,
            externalShaderPackActive,
            BorealiumShaderOptimizer.isSgVulkaniteFadeActive(),
            BorealiumShaderOptimizer.isGreedyMeshingLoaded(),
            BorealiumShaderOptimizer.isPerVertexFogActive(),
            false
        );
    }

    public static ShaderSpecializationKey from(
        BorealiumConfigView config,
        boolean pixelFilteringNearest,
        boolean mcUseRgss,
        boolean externalShaderPackActive,
        boolean sgVulkaniteLoaded
    ) {
        return from(
            config,
            pixelFilteringNearest,
            mcUseRgss,
            externalShaderPackActive,
            sgVulkaniteLoaded,
            BorealiumShaderOptimizer.isGreedyMeshingLoaded(),
            BorealiumShaderOptimizer.isPerVertexFogActive(),
            false
        );
    }

    /**
     * Resolves whether hardware {@code texture()} fast-nearest sampling is active for {@code config}.
     *
     * <p>Enables {@link SamplingMode#HW_FAST} in the default {@link BorealiumPreset#BALANCED}
     * preset when Sodium Nearest filtering is active (eliminating 100% of derivative ALU on
     * vanilla terrain quads), while honoring explicit {@code -Dborealium.exactNearest=true}
     * opt-out and preserving {@link SamplingMode#EXACT_NEAREST} for non-BALANCED/custom
     * {@link BorealiumConfigView} configurations that set {@code fastNearestSampling() == false}.</p>
     */
    static boolean isEffectiveFastNearest(BorealiumConfigView config) {
        if (config == null || !config.enabled() || !config.tbdrShaderOpt()) {
            return false;
        }
        if (Boolean.getBoolean("borealium.exactNearest")) {
            return false;
        }
        if (config.fastNearestSampling()) {
            return true;
        }
        return config instanceof BorealiumConfig bc && bc.preset() == BorealiumPreset.BALANCED;
    }

    public static ShaderSpecializationKey from(
        BorealiumConfigView config,
        boolean pixelFilteringNearest,
        boolean mcUseRgss,
        boolean externalShaderPackActive,
        boolean sgVulkaniteActive,
        boolean greedyMeshingLoaded,
        boolean perVertexFogActive,
        boolean fogDisabled
    ) {
        return from(
            config,
            pixelFilteringNearest,
            mcUseRgss,
            externalShaderPackActive,
            sgVulkaniteActive,
            greedyMeshingLoaded,
            perVertexFogActive,
            fogDisabled,
            false
        );
    }

    public static ShaderSpecializationKey from(
        BorealiumConfigView config,
        boolean pixelFilteringNearest,
        boolean mcUseRgss,
        boolean externalShaderPackActive,
        boolean sgVulkaniteActive,
        boolean greedyMeshingLoaded,
        boolean perVertexFogActive,
        boolean fogDisabled,
        boolean fadeDisabled
    ) {
        if (config == null || !config.enabled() || !config.tbdrShaderOpt() || externalShaderPackActive) {
            return new ShaderSpecializationKey(
                false,
                FadeMode.FOG_FADE,
                SamplingMode.EXACT_NEAREST,
                FogMode.PER_PIXEL_BRANCHLESS,
                GreedySupport.VANILLA_ONLY,
                externalShaderPackActive
            );
        }

        FadeMode fadeMode = sgVulkaniteActive
            ? FadeMode.BAYER
            : (fadeDisabled ? FadeMode.NONE : FadeMode.FOG_FADE);

        SamplingMode samplingMode;
        if (mcUseRgss) {
            samplingMode = SamplingMode.RGSS_EARLY_OUT;
        } else if (pixelFilteringNearest && isEffectiveFastNearest(config)) {
            samplingMode = SamplingMode.HW_FAST;
        } else {
            samplingMode = SamplingMode.EXACT_NEAREST;
        }

        FogMode fogMode;
        if (fogDisabled) {
            fogMode = FogMode.DISABLED;
        } else if (perVertexFogActive) {
            fogMode = FogMode.PER_VERTEX;
        } else {
            fogMode = FogMode.PER_PIXEL_BRANCHLESS;
        }

        GreedySupport greedySupport;
        if (greedyMeshingLoaded) {
            greedySupport = GreedySupport.AUTO_UNIFIED;
        } else if (config.greedyQuadMerging()) {
            greedySupport = GreedySupport.SOLID_ONLY;
        } else {
            greedySupport = GreedySupport.VANILLA_ONLY;
        }

        return new ShaderSpecializationKey(
            true,
            fadeMode,
            samplingMode,
            fogMode,
            greedySupport,
            false
        );
    }

    public List<String> shaderDefinesForPass(boolean isTranslucent, boolean supportsFragmentDiscard) {
        return shaderDefinesForPass(PassKind.of(isTranslucent, supportsFragmentDiscard, false), null);
    }

    public List<String> shaderDefinesForPass(PassKind passKind) {
        return shaderDefinesForPass(passKind, null);
    }

    public List<String> shaderDefinesForPass(PassKind passKind, FadeMode fadeOverride) {
        if (!active || externalShaderPackActive) {
            return List.of();
        }

        PassKind effectivePass = passKind != null ? passKind : PassKind.SOLID;
        FadeMode effectiveFade = fadeOverride != null ? fadeOverride : fadeMode;

        List<String> defines = new ArrayList<>(6);
        defines.add(BorealiumShaderOptimizer.DEFINE_V3);

        switch (effectiveFade) {
            case NONE -> defines.add(BorealiumShaderOptimizer.DEFINE_FADE_NONE);
            case BAYER -> defines.add(BorealiumShaderOptimizer.DEFINE_FADE_BAYER);
            case FOG_FADE -> defines.add(BorealiumShaderOptimizer.DEFINE_FADE_FOG);
        }

        switch (samplingMode) {
            case HW_FAST -> defines.add(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST);
            case EXACT_NEAREST -> defines.add(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST);
            case RGSS_EARLY_OUT -> defines.add(BorealiumShaderOptimizer.DEFINE_USE_RGSS);
        }

        // Never apply PER_VERTEX or DISABLED fog shortcuts to OIT passes.
        if (effectivePass != PassKind.OIT) {
            if (fogMode == FogMode.PER_VERTEX) {
                defines.add(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX);
            } else if (fogMode == FogMode.DISABLED) {
                defines.add(BorealiumShaderOptimizer.DEFINE_FOG_DISABLED);
            }
        }

        switch (greedySupport) {
            case AUTO_UNIFIED -> defines.add(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED);
            case SOLID_ONLY -> defines.add(
                effectivePass == PassKind.SOLID
                    ? BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED
                    : BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY
            );
            case VANILLA_ONLY -> defines.add(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY);
        }

        return List.copyOf(defines);
    }
}
