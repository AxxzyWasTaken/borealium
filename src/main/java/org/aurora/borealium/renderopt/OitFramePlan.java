package org.aurora.borealium.renderopt;

import net.minecraft.client.CloudStatus;

/**
 * Per-frame execution plan for Win #1 (MC 26.3 Wavelet OIT empty-pass elision,
 * Terrain+Features RenderPass merge, and Wavelet OIT cloud fast paths).
 *
 * <p>Computed once in {@code LevelRenderer.addMainPass()} so {@code FrameGraphBuilder} can
 * elide all internal OIT target acquires/clears when {@link #needsOitTargets()} is {@code false}
 * (and elide {@code oitCloudDepth} when {@link #needsCloudDepthTarget()} is {@code false}), and
 * refined in {@code LevelRenderer.executeOit()} once {@code prepareTranslucents()} has determined
 * exact cloud quad count ({@link #refineWithRenderableClouds(boolean)}).</p>
 */
public final class OitFramePlan {
    public enum OitMode {
        /** Borealium disabled or Improved Transparency OFF: execute vanilla path untouched. */
        VANILLA_PASSTHROUGH,
        /** Zero translucent terrain, zero translucent features, and zero clouds: skip OIT completely. */
        SKIP_ALL,
        /**
         * Zero translucent terrain/features, FAST clouds only, and no post-effect reads mainDepth:
         * draw flat clouds directly in {@code mainPass} and skip OIT completely.
         */
        FAST_CLOUDS_IN_MAIN,
        /**
         * Fast Path A: zero translucent terrain/features, FANCY clouds only, and no post-effect
         * reads mainDepth: draw fancy clouds directly in {@code mainPass} as 2 in-tile draws
         * (depth pre-pass + {@code EQUAL} color pass) and skip all OIT targets and passes.
         */
        FANCY_CLOUDS_IN_MAIN,
        /**
         * Active OIT with empty-producer elision, optional Terrain+Features RenderPass merge, and
         * Fast Path B ({@code OIT_FLAT_CLOUDS} rendered directly against {@code mainDepth}).
         */
        OPTIMIZED_OIT
    }

    public static final OitFramePlan VANILLA = new OitFramePlan(
            OitMode.VANILLA_PASSTHROUGH,
            true,
            true,
            true,
            true,
            false,
            false,
            false);

    private final OitMode mode;
    private final boolean hasTranslucentTerrain;
    private final boolean hasTranslucentFeatures;
    private final boolean hasClouds;
    private final boolean hasWaterMask;
    private final boolean sodiumChunkSection;
    private final boolean fastClouds;
    private final boolean fastCloudsMainDepthEnabled;

    private OitFramePlan(
            OitMode mode,
            boolean hasTranslucentTerrain,
            boolean hasTranslucentFeatures,
            boolean hasClouds,
            boolean hasWaterMask,
            boolean sodiumChunkSection,
            boolean fastClouds,
            boolean fastCloudsMainDepthEnabled) {
        this.mode = mode;
        this.hasTranslucentTerrain = hasTranslucentTerrain;
        this.hasTranslucentFeatures = hasTranslucentFeatures;
        this.hasClouds = hasClouds;
        this.hasWaterMask = hasWaterMask;
        this.sodiumChunkSection = sodiumChunkSection;
        this.fastClouds = fastClouds;
        this.fastCloudsMainDepthEnabled = fastCloudsMainDepthEnabled;
    }

    /**
     * Convenience overload defaulting {@code anyPostEffectReadsMainDepth = false} and both cloud
     * fast paths enabled.
     */
    public static OitFramePlan plan(
            boolean enabled,
            boolean useImprovedTransparency,
            boolean hasTranslucentTerrain,
            boolean hasTranslucentFeatures,
            boolean cloudsEnabled,
            CloudStatus cloudStatus,
            boolean hasWaterMask,
            boolean sodiumChunkSection) {
        return plan(
                enabled,
                useImprovedTransparency,
                hasTranslucentTerrain,
                hasTranslucentFeatures,
                cloudsEnabled,
                cloudStatus,
                hasWaterMask,
                sodiumChunkSection,
                false,
                true,
                true);
    }

    /**
     * Computes the initial OIT plan during {@code LevelRenderer.addMainPass()}.
     */
    public static OitFramePlan plan(
            boolean enabled,
            boolean useImprovedTransparency,
            boolean hasTranslucentTerrain,
            boolean hasTranslucentFeatures,
            boolean cloudsEnabled,
            CloudStatus cloudStatus,
            boolean hasWaterMask,
            boolean sodiumChunkSection,
            boolean anyPostEffectReadsMainDepth,
            boolean fancyCloudsInMainEnabled,
            boolean fastCloudsMainDepthEnabled) {
        if (!enabled || !useImprovedTransparency) {
            return VANILLA;
        }
        boolean fastClouds = cloudStatus == CloudStatus.FAST;
        boolean fancyClouds = cloudStatus == CloudStatus.FANCY;
        if (!hasTranslucentTerrain && !hasTranslucentFeatures) {
            if (!cloudsEnabled) {
                return new OitFramePlan(
                        OitMode.SKIP_ALL,
                        false,
                        false,
                        false,
                        false,
                        sodiumChunkSection,
                        fastClouds,
                        false);
            }
            if (fastClouds && !anyPostEffectReadsMainDepth) {
                return new OitFramePlan(
                        OitMode.FAST_CLOUDS_IN_MAIN,
                        false,
                        false,
                        true,
                        false,
                        sodiumChunkSection,
                        true,
                        false);
            }
            if (fancyClouds && fancyCloudsInMainEnabled && !anyPostEffectReadsMainDepth) {
                return new OitFramePlan(
                        OitMode.FANCY_CLOUDS_IN_MAIN,
                        false,
                        false,
                        true,
                        false,
                        sodiumChunkSection,
                        false,
                        false);
            }
        }
        return new OitFramePlan(
                OitMode.OPTIMIZED_OIT,
                hasTranslucentTerrain,
                hasTranslucentFeatures,
                cloudsEnabled,
                hasWaterMask && hasTranslucentTerrain,
                sodiumChunkSection,
                fastClouds,
                fastCloudsMainDepthEnabled);
    }

    /**
     * Refines this plan in {@code executeOit()} once {@code prepareTranslucents()} has populated
     * {@code CloudRenderer.quadCount}. If clouds turned out to have zero renderable quads (e.g.
     * camera underground or looking away) and no terrain/features exist, upgrades clouds-only
     * {@link OitMode#OPTIMIZED_OIT} to {@link OitMode#SKIP_ALL}.
     */
    public OitFramePlan refineWithRenderableClouds(boolean hasRenderableClouds) {
        if (this.mode == OitMode.VANILLA_PASSTHROUGH
                || this.mode == OitMode.SKIP_ALL
                || this.mode == OitMode.FAST_CLOUDS_IN_MAIN
                || this.mode == OitMode.FANCY_CLOUDS_IN_MAIN) {
            return this;
        }
        boolean effectiveClouds = this.hasClouds && hasRenderableClouds;
        if (!this.hasTranslucentTerrain && !this.hasTranslucentFeatures && !effectiveClouds) {
            return new OitFramePlan(
                    OitMode.SKIP_ALL,
                    false,
                    false,
                    false,
                    false,
                    this.sodiumChunkSection,
                    this.fastClouds,
                    false);
        }
        if (effectiveClouds == this.hasClouds) {
            return this;
        }
        return new OitFramePlan(
                OitMode.OPTIMIZED_OIT,
                this.hasTranslucentTerrain,
                this.hasTranslucentFeatures,
                effectiveClouds,
                this.hasWaterMask,
                this.sodiumChunkSection,
                this.fastClouds,
                this.fastCloudsMainDepthEnabled);
    }

    public OitMode mode() {
        return mode;
    }

    /** Whether FrameGraph needs to acquire &amp; clear the core OIT color/depth targets. */
    public boolean needsOitTargets() {
        return mode == OitMode.VANILLA_PASSTHROUGH || mode == OitMode.OPTIMIZED_OIT;
    }

    /**
     * Fast Path B: {@code OIT_FLAT_CLOUDS} has {@code writeDepth=false} on all 3 stages, so
     * {@code CloudStatus.FAST} in {@link OitMode#OPTIMIZED_OIT} can test directly against
     * {@code mainDepth} without allocating {@code oitCloudDepth} or running
     * {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS}.
     */
    public boolean useMainDepthForFastClouds() {
        return mode == OitMode.OPTIMIZED_OIT
                && hasClouds
                && fastClouds
                && fastCloudsMainDepthEnabled;
    }

    /** Whether FrameGraph needs {@code targets.oitCloudDepth}. */
    public boolean needsCloudDepthTarget() {
        return needsOitTargets() && hasClouds && !useMainDepthForFastClouds();
    }

    /**
     * Whether FrameGraph needs {@code targets.oitTerrainWithWaterPatchDepth} and
     * {@code executeOitWaterMask()} must run. Water mask depth is only consumed by translucent
     * terrain, so it is unnecessary when no translucent terrain exists.
     */
    public boolean needsWaterMaskTarget() {
        return needsOitTargets() && hasWaterMask && hasTranslucentTerrain;
    }

    /** Whether {@code executeOit()} can return immediately without opening any OIT passes. */
    public boolean shouldSkipOitExecution() {
        return mode == OitMode.SKIP_ALL
                || mode == OitMode.FAST_CLOUDS_IN_MAIN
                || mode == OitMode.FANCY_CLOUDS_IN_MAIN;
    }

    /** Whether FAST clouds should be rendered directly inside {@code mainPass}. */
    public boolean renderFastCloudsInMainPass() {
        return mode == OitMode.FAST_CLOUDS_IN_MAIN;
    }

    /** Whether FANCY clouds should be rendered directly inside {@code mainPass} (Fast Path A). */
    public boolean renderFancyCloudsInMainPass() {
        return mode == OitMode.FANCY_CLOUDS_IN_MAIN;
    }

    public boolean runTerrain() {
        return mode == OitMode.OPTIMIZED_OIT && hasTranslucentTerrain;
    }

    public boolean runFeatures() {
        return mode == OitMode.OPTIMIZED_OIT && hasTranslucentFeatures;
    }

    public boolean runClouds() {
        return mode == OitMode.OPTIMIZED_OIT && hasClouds;
    }

    /**
     * Win #1B: merge Terrain and Features into ONE {@code RenderPass} per OIT stage when both
     * are non-empty, no water mask separates their depth target, and terrain is Sodium-backed.
     */
    public boolean mergeTerrainAndFeatures() {
        return mode == OitMode.OPTIMIZED_OIT
                && hasTranslucentTerrain
                && hasTranslucentFeatures
                && !hasWaterMask
                && sodiumChunkSection;
    }

    /**
     * {@code executeDepthBoundsCull()} reads {@code depthBounds} (written only by terrain and
     * features) and writes {@code depthBoundsCulled}. When neither terrain nor features wrote to
     * {@code depthBounds}, {@code depthBoundsCulled} is already cleared to the identical
     * {@code (-FLT_MAX, 0, 0, 0)} sentinel value, so the cull pass can be safely skipped.
     */
    public boolean runDepthBoundsCull() {
        return mode == OitMode.OPTIMIZED_OIT && (hasTranslucentTerrain || hasTranslucentFeatures);
    }
}
