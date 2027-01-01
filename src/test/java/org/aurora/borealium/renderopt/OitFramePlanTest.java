package org.aurora.borealium.renderopt;

import net.minecraft.client.CloudStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class OitFramePlanTest {

    @Test
    void disabledOrNonOitFallsBackToVanillaPassthrough() {
        OitFramePlan disabled = OitFramePlan.plan(false, true, false, false, false, CloudStatus.OFF, false, true);
        assertEquals(OitFramePlan.OitMode.VANILLA_PASSTHROUGH, disabled.mode());
        assertTrue(disabled.needsOitTargets());
        assertFalse(disabled.shouldSkipOitExecution());
        assertFalse(disabled.renderFastCloudsInMainPass());
        assertFalse(disabled.renderFancyCloudsInMainPass());
        assertFalse(disabled.useMainDepthForFastClouds());

        OitFramePlan noOit = OitFramePlan.plan(true, false, false, false, false, CloudStatus.OFF, false, true);
        assertEquals(OitFramePlan.OitMode.VANILLA_PASSTHROUGH, noOit.mode());
    }

    @Test
    void emptySceneSkipsAllOitTargetsAndPasses() {
        OitFramePlan plan = OitFramePlan.plan(true, true, false, false, false, CloudStatus.OFF, false, true);
        assertEquals(OitFramePlan.OitMode.SKIP_ALL, plan.mode());
        assertFalse(plan.needsOitTargets());
        assertFalse(plan.needsCloudDepthTarget());
        assertFalse(plan.needsWaterMaskTarget());
        assertTrue(plan.shouldSkipOitExecution());
        assertFalse(plan.renderFastCloudsInMainPass());
        assertFalse(plan.renderFancyCloudsInMainPass());
        assertFalse(plan.useMainDepthForFastClouds());
        assertFalse(plan.runTerrain());
        assertFalse(plan.runFeatures());
        assertFalse(plan.runClouds());
        assertFalse(plan.runDepthBoundsCull());
    }

    @Test
    void fastCloudsOnlyUsesDirectInMainFastPathAndElidesOitTargets() {
        OitFramePlan plan = OitFramePlan.plan(true, true, false, false, true, CloudStatus.FAST, false, true);
        assertEquals(OitFramePlan.OitMode.FAST_CLOUDS_IN_MAIN, plan.mode());
        assertFalse(plan.needsOitTargets());
        assertFalse(plan.needsCloudDepthTarget());
        assertFalse(plan.needsWaterMaskTarget());
        assertTrue(plan.renderFastCloudsInMainPass());
        assertFalse(plan.renderFancyCloudsInMainPass());
        assertTrue(plan.shouldSkipOitExecution());
    }

    @Test
    void fastPathAFancyCloudsOnlyDrawsInMainPassAndSkipsAllOitTargets() {
        OitFramePlan plan = OitFramePlan.plan(
                true, true, false, false, true, CloudStatus.FANCY, false, true,
                false, true, true);
        assertEquals(OitFramePlan.OitMode.FANCY_CLOUDS_IN_MAIN, plan.mode());
        assertFalse(plan.needsOitTargets());
        assertFalse(plan.needsCloudDepthTarget());
        assertFalse(plan.needsWaterMaskTarget());
        assertTrue(plan.renderFancyCloudsInMainPass());
        assertFalse(plan.renderFastCloudsInMainPass());
        assertTrue(plan.shouldSkipOitExecution());
        assertFalse(plan.runTerrain());
        assertFalse(plan.runFeatures());
        assertFalse(plan.runClouds());
        assertFalse(plan.runDepthBoundsCull());
        // Refining clouds-in-main keeps FANCY_CLOUDS_IN_MAIN (executeOit stays skipped).
        assertSame(plan, plan.refineWithRenderableClouds(false));
        assertSame(plan, plan.refineWithRenderableClouds(true));
    }

    @Test
    void fastPathAFallsBackToOptimizedOitWhenPostEffectReadsMainDepthOrKillSwitchOff() {
        // Post-effect reads mainDepth -> cannot write cloud depth into mainDepth; fall back to OPTIMIZED_OIT.
        OitFramePlan postReadsDepthFancy = OitFramePlan.plan(
                true, true, false, false, true, CloudStatus.FANCY, false, true,
                true, true, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, postReadsDepthFancy.mode());
        assertTrue(postReadsDepthFancy.needsOitTargets());
        assertTrue(postReadsDepthFancy.needsCloudDepthTarget());
        assertFalse(postReadsDepthFancy.renderFancyCloudsInMainPass());
        assertFalse(postReadsDepthFancy.runTerrain());
        assertFalse(postReadsDepthFancy.runFeatures());
        assertTrue(postReadsDepthFancy.runClouds());
        assertFalse(postReadsDepthFancy.runDepthBoundsCull());

        // When CloudRenderer prepares 0 quads (e.g. underground), refine still upgrades to SKIP_ALL.
        OitFramePlan refinedEmpty = postReadsDepthFancy.refineWithRenderableClouds(false);
        assertEquals(OitFramePlan.OitMode.SKIP_ALL, refinedEmpty.mode());
        assertTrue(refinedEmpty.shouldSkipOitExecution());

        OitFramePlan refinedVisible = postReadsDepthFancy.refineWithRenderableClouds(true);
        assertSame(postReadsDepthFancy, refinedVisible);

        // Post-effect reads mainDepth with FAST clouds -> falls back to OPTIMIZED_OIT,
        // AND still uses Fast Path B (read-only mainDepth, zero oitCloudDepth)!
        OitFramePlan postReadsDepthFast = OitFramePlan.plan(
                true, true, false, false, true, CloudStatus.FAST, false, true,
                true, true, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, postReadsDepthFast.mode());
        assertFalse(postReadsDepthFast.renderFastCloudsInMainPass());
        assertTrue(postReadsDepthFast.useMainDepthForFastClouds());
        assertFalse(postReadsDepthFast.needsCloudDepthTarget());
        assertTrue(postReadsDepthFast.runClouds());

        // Kill-switch fancyCloudsInMainEnabled=false -> falls back to OPTIMIZED_OIT.
        OitFramePlan killSwitchOff = OitFramePlan.plan(
                true, true, false, false, true, CloudStatus.FANCY, false, true,
                false, false, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, killSwitchOff.mode());
        assertTrue(killSwitchOff.needsOitTargets());
        assertTrue(killSwitchOff.needsCloudDepthTarget());
        assertFalse(killSwitchOff.renderFancyCloudsInMainPass());
    }

    @Test
    void fastPathBFastCloudsWithTranslucentTerrainOrFeaturesElidesOitCloudDepth() {
        // Translucent terrain + FAST clouds
        OitFramePlan terrainFast = OitFramePlan.plan(
                true, true, true, false, true, CloudStatus.FAST, false, true,
                false, true, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, terrainFast.mode());
        assertTrue(terrainFast.needsOitTargets());
        assertTrue(terrainFast.useMainDepthForFastClouds());
        assertFalse(terrainFast.needsCloudDepthTarget());
        assertTrue(terrainFast.runTerrain());
        assertTrue(terrainFast.runClouds());
        assertFalse(terrainFast.renderFastCloudsInMainPass());

        // Translucent features (e.g. weather/rain/particles/entities) + FAST clouds
        OitFramePlan featuresFast = OitFramePlan.plan(
                true, true, false, true, true, CloudStatus.FAST, false, true,
                false, true, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, featuresFast.mode());
        assertTrue(featuresFast.useMainDepthForFastClouds());
        assertFalse(featuresFast.needsCloudDepthTarget());
        assertTrue(featuresFast.runFeatures());
        assertTrue(featuresFast.runClouds());

        // Kill-switch fastCloudsMainDepthEnabled=false -> allocates oitCloudDepth normally.
        OitFramePlan fastPathBOff = OitFramePlan.plan(
                true, true, true, true, true, CloudStatus.FAST, false, true,
                false, true, false);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, fastPathBOff.mode());
        assertFalse(fastPathBOff.useMainDepthForFastClouds());
        assertTrue(fastPathBOff.needsCloudDepthTarget());
        assertTrue(fastPathBOff.runClouds());

        // FANCY clouds alongside translucent terrain MUST still allocate oitCloudDepth (writes depth).
        OitFramePlan terrainFancy = OitFramePlan.plan(
                true, true, true, false, true, CloudStatus.FANCY, false, true,
                false, true, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, terrainFancy.mode());
        assertFalse(terrainFancy.useMainDepthForFastClouds());
        assertTrue(terrainFancy.needsCloudDepthTarget());
        assertFalse(terrainFancy.renderFancyCloudsInMainPass());

        // Refining FAST clouds to 0 quads disables cloud pass cleanly.
        OitFramePlan noQuads = terrainFast.refineWithRenderableClouds(false);
        assertFalse(noQuads.runClouds());
        assertFalse(noQuads.useMainDepthForFastClouds());
        assertFalse(noQuads.needsCloudDepthTarget());
    }

    @Test
    void terrainAndFeaturesMergeWhenSodiumAndNoWaterMask() {
        OitFramePlan merged = OitFramePlan.plan(true, true, true, true, true, CloudStatus.FANCY, false, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, merged.mode());
        assertTrue(merged.mergeTerrainAndFeatures());
        assertTrue(merged.runTerrain());
        assertTrue(merged.runFeatures());
        assertTrue(merged.runClouds());
        assertTrue(merged.needsCloudDepthTarget());
        assertTrue(merged.runDepthBoundsCull());
        assertFalse(merged.needsWaterMaskTarget());

        // Water mask separates terrain depth target -> must NOT merge!
        OitFramePlan waterMask = OitFramePlan.plan(true, true, true, true, true, CloudStatus.FANCY, true, true);
        assertFalse(waterMask.mergeTerrainAndFeatures());
        assertTrue(waterMask.needsWaterMaskTarget());
        assertTrue(waterMask.runTerrain());
        assertTrue(waterMask.runFeatures());

        // Non-Sodium chunk sections -> must NOT merge!
        OitFramePlan nonSodium = OitFramePlan.plan(true, true, true, true, false, CloudStatus.OFF, false, false);
        assertFalse(nonSodium.mergeTerrainAndFeatures());
        assertTrue(nonSodium.runTerrain());
        assertTrue(nonSodium.runFeatures());
    }

    @Test
    void singleProducerModesElideEmptyProducersAndUnneededWaterMask() {
        // Features-only with a boat water mask: no translucent terrain means water mask is unused!
        OitFramePlan featuresOnly = OitFramePlan.plan(true, true, false, true, false, CloudStatus.OFF, true, true);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, featuresOnly.mode());
        assertFalse(featuresOnly.runTerrain());
        assertTrue(featuresOnly.runFeatures());
        assertFalse(featuresOnly.runClouds());
        assertFalse(featuresOnly.needsWaterMaskTarget());
        assertFalse(featuresOnly.mergeTerrainAndFeatures());
        assertTrue(featuresOnly.runDepthBoundsCull());

        // Terrain-only with FANCY clouds enabled, refined to zero cloud quads.
        OitFramePlan terrainOnly = OitFramePlan.plan(true, true, true, false, true, CloudStatus.FANCY, false, true);
        assertTrue(terrainOnly.runTerrain());
        assertFalse(terrainOnly.runFeatures());
        assertTrue(terrainOnly.runClouds());
        assertTrue(terrainOnly.runDepthBoundsCull());

        OitFramePlan terrainNoVisibleClouds = terrainOnly.refineWithRenderableClouds(false);
        assertEquals(OitFramePlan.OitMode.OPTIMIZED_OIT, terrainNoVisibleClouds.mode());
        assertTrue(terrainNoVisibleClouds.runTerrain());
        assertFalse(terrainNoVisibleClouds.runClouds());
    }
}
