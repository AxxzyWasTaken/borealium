package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.GpuFormat;

/**
 * Pure per-frame eligibility and bailout planner for Tile-Local In-Pass Wavelet OIT.
 *
 * <p>Guarantees zero visual corruption by transparently falling back to Borealium's standard
 * Wavelet OIT path whenever ANY soundness invariant fails (missing device feature, Polydium,
 * Iris shader pack, custom resource-pack {@code core/oit_composite.fsh} / {@code oit_sample.glsl},
 * depth-reading post-effect, boat water-mask depth split, fancy clouds with separate
 * {@code oitCloudDepth}, non-Sodium terrain pass, MSAA &gt; 1, AGX3B tile-SRAM budget exceeded,
 * attachment dimension/format mismatch, or latched non-local read / incompatible pipeline).</p>
 *
 * <p><b>Compatibility note on composite depth ({@code gl_FragDepth}):</b> The tile-local
 * composite shader intentionally omits {@code gl_FragDepth} writes because AGX3 on-chip
 * {@code local_read} requires depth-write-free compositing. Vanilla MC 26.3 passes after
 * {@code executeOit()} do not depend on translucent composite depth when
 * {@code !anyPostEffectReadsMainDepth}; mods injecting custom post-OIT depth-tested passes
 * can disable tile-local OIT via {@code -Dborealium.tileLocalOit=false}.</p>
 */
public final class TileLocalOitPlanner {
    /** Exact transmittance attachment count supported by the closed-form rank-2 composite shader. */
    public static final int SUPPORTED_TRANSMITTANCE_TARGET_COUNT = 2;

    public enum BailoutReason {
        NONE,
        DISABLED,
        UNSUPPORTED_DEVICE,
        POLYDIUM_ACTIVE,
        IRIS_ACTIVE,
        CUSTOM_COMPOSITE_SHADER,
        INCOMPATIBLE_PIPELINE,
        NON_LOCAL_READ_DETECTED,
        RUNTIME_FALLBACK_LATCHED,
        NO_WORK,
        POST_EFFECT_READS_MAIN_DEPTH,
        WATER_MASK_SPLIT,
        SEPARATE_CLOUD_DEPTH,
        NON_SODIUM_TERRAIN,
        UNSUPPORTED_TRANSMITTANCE_COUNT,
        MSAA_UNSUPPORTED,
        INVALID_ATTACHMENTS,
        DIMENSION_MISMATCH,
        TILE_BUDGET_EXCEEDED
    }

    public record PlanInput(
            boolean enabled,
            boolean deviceSupported,
            boolean polydiumActive,
            boolean irisActive,
            boolean compositeShaderVanilla,
            boolean incompatiblePipelineLatched,
            boolean nonLocalReadLatched,
            boolean runtimeFallbackLatched,
            boolean runTerrain,
            boolean runFeatures,
            boolean runClouds,
            boolean useMainDepthForFastClouds,
            boolean runWaterMask,
            boolean sodiumChunks,
            boolean anyPostEffectReadsMainDepth,
            int transmittanceTargetCount,
            int sampleCount,
            int maxColorAttachments,
            GpuFormat mainColorFormat,
            GpuFormat accumulateFormat,
            GpuFormat mainDepthFormat,
            int mainColorWidth,
            int mainColorHeight,
            int mainDepthWidth,
            int mainDepthHeight,
            int accumulateWidth,
            int accumulateHeight,
            int coeff0Width,
            int coeff0Height,
            int coeff1Width,
            int coeff1Height,
            boolean singleMipSingleLayer) {}

    public record Decision(
            boolean eligible,
            BailoutReason bailoutReason,
            TileLocalOitBudget.BudgetResult budget) {

        public static Decision bailout(BailoutReason reason, TileLocalOitBudget.BudgetResult budget) {
            return new Decision(false, reason, budget);
        }

        public static Decision eligible(TileLocalOitBudget.BudgetResult budget) {
            return new Decision(true, BailoutReason.NONE, budget);
        }
    }

    private TileLocalOitPlanner() {}

    /**
     * Zero-allocation hot-path eligibility evaluator used per frame by
     * {@code LevelRendererOitOptMixin}. Returns {@link BailoutReason#NONE} iff the frame is
     * eligible for merged tile-local {@code ACCUMULATE + OIT_COMPOSITE}.
     */
    public static BailoutReason planFast(
            boolean enabled,
            boolean deviceSupported,
            boolean polydiumActive,
            boolean irisActive,
            boolean compositeShaderVanilla,
            boolean incompatiblePipelineLatched,
            boolean nonLocalReadLatched,
            boolean runtimeFallbackLatched,
            boolean runTerrain,
            boolean runFeatures,
            boolean runClouds,
            boolean useMainDepthForFastClouds,
            boolean runWaterMask,
            boolean sodiumChunks,
            boolean anyPostEffectReadsMainDepth,
            int transmittanceTargetCount,
            int sampleCount,
            int maxColorAttachments,
            GpuFormat mainColorFormat,
            GpuFormat accumulateFormat,
            GpuFormat mainDepthFormat,
            int mainColorWidth,
            int mainColorHeight,
            int mainDepthWidth,
            int mainDepthHeight,
            int accumulateWidth,
            int accumulateHeight,
            int coeff0Width,
            int coeff0Height,
            int coeff1Width,
            int coeff1Height,
            boolean singleMipSingleLayer) {
        if (!enabled) {
            return BailoutReason.DISABLED;
        }
        if (polydiumActive) {
            return BailoutReason.POLYDIUM_ACTIVE;
        }
        if (irisActive) {
            return BailoutReason.IRIS_ACTIVE;
        }
        if (!compositeShaderVanilla) {
            return BailoutReason.CUSTOM_COMPOSITE_SHADER;
        }
        if (!deviceSupported) {
            return BailoutReason.UNSUPPORTED_DEVICE;
        }
        if (incompatiblePipelineLatched) {
            return BailoutReason.INCOMPATIBLE_PIPELINE;
        }
        if (nonLocalReadLatched) {
            return BailoutReason.NON_LOCAL_READ_DETECTED;
        }
        if (runtimeFallbackLatched) {
            return BailoutReason.RUNTIME_FALLBACK_LATCHED;
        }
        if (!runTerrain && !runFeatures && !runClouds) {
            return BailoutReason.NO_WORK;
        }
        if (anyPostEffectReadsMainDepth) {
            return BailoutReason.POST_EFFECT_READS_MAIN_DEPTH;
        }
        if (runWaterMask) {
            return BailoutReason.WATER_MASK_SPLIT;
        }
        if (runClouds && !useMainDepthForFastClouds) {
            return BailoutReason.SEPARATE_CLOUD_DEPTH;
        }
        if (runTerrain && !sodiumChunks) {
            return BailoutReason.NON_SODIUM_TERRAIN;
        }
        if (transmittanceTargetCount != SUPPORTED_TRANSMITTANCE_TARGET_COUNT) {
            return BailoutReason.UNSUPPORTED_TRANSMITTANCE_COUNT;
        }
        if (sampleCount != 1) {
            return BailoutReason.MSAA_UNSUPPORTED;
        }
        if (!singleMipSingleLayer
                || mainColorFormat != GpuFormat.RGBA8_UNORM
                || accumulateFormat != GpuFormat.RGBA16_FLOAT
                || mainDepthFormat != GpuFormat.D32_FLOAT) {
            return BailoutReason.INVALID_ATTACHMENTS;
        }
        if (mainColorWidth <= 0 || mainColorHeight <= 0
                || mainDepthWidth != mainColorWidth || mainDepthHeight != mainColorHeight
                || accumulateWidth != mainColorWidth || accumulateHeight != mainColorHeight
                || coeff0Width != mainColorWidth || coeff0Height != mainColorHeight
                || coeff1Width != mainColorWidth || coeff1Height != mainColorHeight) {
            return BailoutReason.DIMENSION_MISMATCH;
        }
        if (!TileLocalOitBudget.MERGED_1X_BUDGET.isEligibleForTileLocalOit(maxColorAttachments, true)) {
            return BailoutReason.TILE_BUDGET_EXCEEDED;
        }
        return BailoutReason.NONE;
    }

    /**
     * Structured evaluator returning both {@link BailoutReason} and computed
     * {@link TileLocalOitBudget.BudgetResult}.
     */
    public static Decision plan(PlanInput in) {
        if (in == null) {
            return Decision.bailout(BailoutReason.DISABLED, null);
        }
        BailoutReason reason = planFast(
                in.enabled(),
                in.deviceSupported(),
                in.polydiumActive(),
                in.irisActive(),
                in.compositeShaderVanilla(),
                in.incompatiblePipelineLatched(),
                in.nonLocalReadLatched(),
                in.runtimeFallbackLatched(),
                in.runTerrain(),
                in.runFeatures(),
                in.runClouds(),
                in.useMainDepthForFastClouds(),
                in.runWaterMask(),
                in.sodiumChunks(),
                in.anyPostEffectReadsMainDepth(),
                in.transmittanceTargetCount(),
                in.sampleCount(),
                in.maxColorAttachments(),
                in.mainColorFormat(),
                in.accumulateFormat(),
                in.mainDepthFormat(),
                in.mainColorWidth(),
                in.mainColorHeight(),
                in.mainDepthWidth(),
                in.mainDepthHeight(),
                in.accumulateWidth(),
                in.accumulateHeight(),
                in.coeff0Width(),
                in.coeff0Height(),
                in.coeff1Width(),
                in.coeff1Height(),
                in.singleMipSingleLayer());

        if (reason == BailoutReason.NONE) {
            return Decision.eligible(TileLocalOitBudget.MERGED_1X_BUDGET);
        }
        if (reason == BailoutReason.MSAA_UNSUPPORTED || reason == BailoutReason.TILE_BUDGET_EXCEEDED) {
            return Decision.bailout(reason, TileLocalOitBudget.evaluateMergedAccumulateComposite(in.sampleCount()));
        }
        return Decision.bailout(reason, null);
    }
}
