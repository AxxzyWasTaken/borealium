package org.aurora.borealium.shader;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumPreset;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

final class ShaderSpecializationTest {
    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
        TerrainFadeTracker.clearAll();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
        TerrainFadeTracker.clearAll();
    }

    @Test
    void vanillaSolidPassEmitsTrack2V3DefinesWithoutEarlyZOrFp16() {
        ShaderSpecializationKey key = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT,
            true,   // nearestFilter
            false,  // rgssEnabled
            false,  // externalShaderPackActive
            false,  // sgVulkaniteLoaded
            false,  // greedyMeshingLoaded
            false,  // perVertexFogSafeAndEnabled
            false   // fogDisabled
        );
        assertTrue(key.active());
        assertEquals(ShaderSpecializationKey.FadeMode.FOG_FADE, key.fadeMode());
        assertEquals(ShaderSpecializationKey.SamplingMode.HW_FAST, key.samplingMode());
        assertEquals(ShaderSpecializationKey.FogMode.PER_PIXEL_BRANCHLESS, key.fogMode());
        assertEquals(ShaderSpecializationKey.GreedySupport.VANILLA_ONLY, key.greedySupport());

        List<String> solidDefines = key.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID);
        assertEquals(
            List.of(
                BorealiumShaderOptimizer.DEFINE_V3,
                BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY
            ),
            solidDefines
        );
        assertFalse(solidDefines.contains("BOREALIUM_EARLY_Z"), "Track 2 V3 must never emit BOREALIUM_EARLY_Z");
        assertFalse(solidDefines.contains("BOREALIUM_FP16_MATH"), "Track 2 V3 must never emit BOREALIUM_FP16_MATH");
    }

    @Test
    void sgVulkaniteAndGreedyMeshingEmitBayerAndGreedyUnifiedDefines() {
        ShaderSpecializationKey key = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT,
            true,
            false,
            false,
            true,   // sgVulkaniteLoaded
            true,   // greedyMeshingLoaded
            false,
            false
        );
        assertTrue(key.active());
        assertEquals(ShaderSpecializationKey.FadeMode.BAYER, key.fadeMode());
        assertEquals(ShaderSpecializationKey.GreedySupport.AUTO_UNIFIED, key.greedySupport());

        List<String> solidDefines = key.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID);
        assertEquals(
            List.of(
                BorealiumShaderOptimizer.DEFINE_V3,
                BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED
            ),
            solidDefines
        );
        assertFalse(solidDefines.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY));
        assertFalse(solidDefines.contains("BOREALIUM_EARLY_Z"));
        assertFalse(solidDefines.contains("BOREALIUM_FP16_MATH"));

        // Explicit NONE override produces NO_FADE companion defines
        List<String> noFadeDefines = key.shaderDefinesForPass(
            ShaderSpecializationKey.PassKind.SOLID,
            ShaderSpecializationKey.FadeMode.NONE
        );
        assertTrue(noFadeDefines.contains(BorealiumShaderOptimizer.DEFINE_FADE_NONE));
        assertFalse(noFadeDefines.contains(BorealiumShaderOptimizer.DEFINE_FADE_BAYER));
    }

    @Test
    void samplingModesAndOitFogInvariants() {
        BorealiumConfigView exactCfg = new ConfigOverride(true, true, false, true, true, false);
        ShaderSpecializationKey exactKey = ShaderSpecializationKey.from(
            exactCfg, true, false, false, false, false, false, false
        );
        assertEquals(ShaderSpecializationKey.SamplingMode.EXACT_NEAREST, exactKey.samplingMode());
        assertTrue(
            exactKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID)
                .contains(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
        );

        ShaderSpecializationKey linearKey = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT, false, false, false, false, false, false, false
        );
        assertEquals(ShaderSpecializationKey.SamplingMode.EXACT_NEAREST, linearKey.samplingMode());

        ShaderSpecializationKey rgssKey = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT, true, true, false, false, false, false, false
        );
        assertEquals(ShaderSpecializationKey.SamplingMode.RGSS_EARLY_OUT, rgssKey.samplingMode());
        assertTrue(
            rgssKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID)
                .contains(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
        );

        // OIT passes must never receive PER_VERTEX or FOG_DISABLED
        ShaderSpecializationKey perVertexKey = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT, true, false, false, false, false, true, false
        );
        assertTrue(
            perVertexKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID)
                .contains(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
        );
        assertFalse(
            perVertexKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.OIT)
                .contains(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
        );

        ShaderSpecializationKey fogOffKey = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT, true, false, false, false, false, false, true
        );
        assertTrue(
            fogOffKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID)
                .contains(BorealiumShaderOptimizer.DEFINE_FOG_DISABLED)
        );
        assertFalse(
            fogOffKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.OIT)
                .contains(BorealiumShaderOptimizer.DEFINE_FOG_DISABLED)
        );
    }

    @Test
    void irisVitrailAndMasterDisableSuppressOptimizationAndNoFadeSplit() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        assertTrue(BorealiumShaderOptimizer.isNoFadeSplitActive());

        // Iris shader pack active via ShaderPackCompatGuard
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return true; }
            @Override public boolean isIrisPackActive() { return true; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        });
        assertTrue(BorealiumShaderOptimizer.isExternalShaderPackActive());
        assertFalse(BorealiumShaderOptimizer.isNoFadeSplitActive());
        assertFalse(BorealiumShaderOptimizer.captureSpecializationKey().active());

        // Vitrail shader pack active via ShaderPackCompatGuard
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return false; }
            @Override public boolean isIrisPackActive() { return false; }
            @Override public boolean isVitrailLoaded() { return true; }
            @Override public boolean isVitrailPackActive() { return true; }
        });
        assertTrue(BorealiumShaderOptimizer.isExternalShaderPackActive());
        assertFalse(BorealiumShaderOptimizer.isNoFadeSplitActive());
        assertFalse(BorealiumShaderOptimizer.captureSpecializationKey().active());

        String dummyShader = "#version 460 core\nvoid main() {}\n";
        ShaderDefines v3Defines = ShaderDefines.builder()
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .build();

        assertEquals(
            dummyShader,
            BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, dummyShader, ShaderType.FRAGMENT, v3Defines
            ),
            "Vitrail active must bypass terrain shader transform"
        );

        // Master Borealium toggle off (A/B/B/A)
        ShaderPackCompatGuard.resetForTesting();
        BorealiumServices.setConfig(new ConfigOverride(false, true, true, true, true, false));
        assertFalse(BorealiumShaderOptimizer.isNoFadeSplitActive());
        assertFalse(BorealiumShaderOptimizer.captureSpecializationKey().active());

        // Feature toggle tbdrShaderOpt off
        BorealiumServices.setConfig(new ConfigOverride(true, false, true, true, true, false));
        assertFalse(BorealiumShaderOptimizer.isNoFadeSplitActive());
        assertFalse(BorealiumShaderOptimizer.captureSpecializationKey().active());

        // Non-Sodium shader untouched
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        assertEquals(
            dummyShader,
            BorealiumShaderTransformer.transform("minecraft:core/terrain", dummyShader, ShaderType.FRAGMENT, v3Defines)
        );
        assertEquals(
            dummyShader,
            BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, dummyShader, ShaderType.FRAGMENT, ShaderDefines.EMPTY
            )
        );
    }

    @Test
    void bitExactBayerEquivalenceAcrossFullFadeSweepAndBoundaries() {
        // 1. Exhaustive 1/1024 sweep across [0.0, 1.0] for all 16 (x&3, y&3) pixels
        int mismatches = 0;
        for (int step = 0; step <= 1024; step++) {
            float fadeVal = step / 1024.0f;
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    boolean ref = TerrainFadeTracker.sgVulkaniteBayerDiscard(fadeVal, x, y);
                    boolean v3 = TerrainFadeTracker.v3BayerDiscard(fadeVal, x, y);
                    if (ref != v3) {
                        mismatches++;
                    }
                }
            }
        }
        assertEquals(0, mismatches, "1/1024 fadeVal sweep had Bayer mismatches");

        // 2. Exact k/16 and (k + 0.5)/16 +/- 1e-6 boundaries + out-of-range values
        float[] edgeValues = new float[16 * 5 + 8];
        int n = 0;
        for (int k = 0; k < 16; k++) {
            float exactK = k / 16.0f;
            float halfK = (k + 0.5f) / 16.0f;
            edgeValues[n++] = exactK;
            edgeValues[n++] = halfK;
            edgeValues[n++] = Math.max(0.0f, halfK - 1e-6f);
            edgeValues[n++] = Math.min(1.0f, halfK + 1e-6f);
            edgeValues[n++] = Math.nextDown(halfK);
        }
        edgeValues[n++] = 1.0f;
        edgeValues[n++] = Math.nextDown(1.0f);
        edgeValues[n++] = Math.nextUp(0.0f);
        edgeValues[n++] = -0.0f;
        edgeValues[n++] = -0.25f;
        edgeValues[n++] = 1.25f;
        edgeValues[n++] = 0.0f;
        edgeValues[n++] = Math.nextUp(15.5f / 16.0f);

        for (int i = 0; i < n; i++) {
            float fadeVal = edgeValues[i];
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    boolean ref = TerrainFadeTracker.sgVulkaniteBayerDiscard(fadeVal, x, y);
                    boolean v3 = TerrainFadeTracker.v3BayerDiscard(fadeVal, x, y);
                    assertEquals(ref, v3, "Boundary mismatch at fadeVal=" + fadeVal + " px=(" + x + "," + y + ")");
                }
            }
        }

        // 3. Full vertex+fragment simulation across chunkFade = -1, 0, active fade-in, NOT_YET, and fade-out (< -1)
        int[] testChunkFades = new int[] {
            -1,                                 // settled
            0,                                  // fade-in start at t=0
            100,                                // fade-in mid
            500,                                // fade-in recent
            TerrainFadeTracker.SGVK_NOT_YET,    // hidden/unloaded sentinel
            -2,                                 // fade-out start at t=0
            -102,                               // fade-out started at t=100
            -502                                // fade-out started at t=500
        };
        float[] periods = new float[] { 1.0f / 500.0f, 1.0f / 1000.0f, Float.POSITIVE_INFINITY };
        for (float fadePeriodInv : periods) {
            for (int chunkFade : testChunkFades) {
                for (int currentTime : new int[] { 0, 50, 250, 499, 500, 600, 1200 }) {
                    float fadeVal = TerrainFadeTracker.computeVertexFadeVal(chunkFade, currentTime, fadePeriodInv);
                    for (int y = 0; y < 4; y++) {
                        for (int x = 0; x < 4; x++) {
                            boolean ref = TerrainFadeTracker.sgVulkaniteBayerDiscard(fadeVal, x, y);
                            boolean v3 = TerrainFadeTracker.v3BayerDiscard(fadeVal, x, y);
                            assertEquals(
                                ref, v3,
                                "VS+FS mismatch chunkFade=" + chunkFade + " t=" + currentTime + " inv=" + fadePeriodInv
                            );
                        }
                    }
                    if (chunkFade == -1) {
                        assertEquals(16, TerrainFadeTracker.computeV3BayerThreshold(fadeVal));
                    }
                }
            }
        }
    }

    @Test
    void branchlessLinearFogIsZeroNanAndMatchesSodium() {
        // Degenerate fogStart >= fogEnd cases (must NEVER produce NaN or Inf)
        float[][] degenerate = {
            { 0.0f, 0.0f, 0.0f },
            { 10.0f, 0.0f, 0.0f },
            { 50.0f, 100.0f, 100.0f },
            { 100.0f, 100.0f, 100.0f },
            { 150.0f, 100.0f, 100.0f },
            { 50.0f, 200.0f, 100.0f },
            { 250.0f, 200.0f, 100.0f },
            { 0.0f, -10.0f, -20.0f },
            { 1e6f, 100.0f, 100.0f }
        };
        for (float[] c : degenerate) {
            float f = TerrainFadeTracker.computeBranchlessLinearFog(c[0], c[1], c[2]);
            assertFalse(Float.isNaN(f), "Fog factor must never be NaN");
            assertFalse(Float.isInfinite(f), "Fog factor must never be Infinite");
            assertTrue(f >= 0.0f && f <= 1.0f, "Fog factor must lie in [0, 1], got " + f);
        }

        // Exact match against Sodium's linear_fog_value for normal ranges
        float start = 64.0f;
        float end = 256.0f;
        for (float d = 0.0f; d <= 320.0f; d += 4.0f) {
            float ref = d <= start ? 0.0f : (d >= end ? 1.0f : (d - start) / (end - start));
            float got = TerrainFadeTracker.computeBranchlessLinearFog(d, start, end);
            assertEquals(ref, got, 1e-6f, "Branchless fog diverged at distance=" + d);
        }
    }

    @Test
    void perVertexFogSafetyGateAutoDisablesForDenseOrShortRangeFog() {
        // Safe clear-air wide fog (MC 26.3 RD=12 yields renderSpan=19.2 >= 12.0)
        assertTrue(TerrainFadeTracker.isFogRangeSafeForPerVertex(128.0f, 256.0f, 192.0f, 256.0f, false));
        assertTrue(TerrainFadeTracker.isFogRangeSafeForPerVertex(128.0f, 256.0f, 172.8f, 192.0f, false));
        // Underwater / lava / powder snow / blindness / darkness -> MUST disable
        assertFalse(TerrainFadeTracker.isFogRangeSafeForPerVertex(128.0f, 256.0f, 192.0f, 256.0f, true));
        // Short environmental fog span (< 64 blocks) -> MUST disable
        assertFalse(TerrainFadeTracker.isFogRangeSafeForPerVertex(10.0f, 50.0f, 192.0f, 256.0f, false));
        // Very short render fog span (< 12 blocks, e.g. RD <= 6) -> MUST disable
        assertFalse(TerrainFadeTracker.isFogRangeSafeForPerVertex(128.0f, 256.0f, 232.0f, 240.0f, false));
        // Negative environmental start (dense fog) -> MUST disable
        assertFalse(TerrainFadeTracker.isFogRangeSafeForPerVertex(-8.0f, 96.0f, 192.0f, 256.0f, false));
        // NaN / Inf -> MUST disable
        assertFalse(TerrainFadeTracker.isFogRangeSafeForPerVertex(Float.NaN, 256.0f, 192.0f, 256.0f, false));
        assertFalse(TerrainFadeTracker.isFogRangeSafeForPerVertex(128.0f, Float.POSITIVE_INFINITY, 192.0f, 256.0f, false));

        // Per-vertex fog opt-in defaults to true, while remaining gated by isFogRangeSafeForPerVertex
        assertTrue(BorealiumShaderOptimizer.isPerVertexFogOptIn(),
            "Per-vertex fog opt-in must default to true");

        // Live FogParameters update toggles BorealiumShaderOptimizer.isPerVertexFogActive() by default
        TerrainFadeTracker.updateFogSafety(new FogParameters(0f, 0f, 0f, 1f, 128f, 256f, 192f, 256f), false);
        assertTrue(BorealiumShaderOptimizer.isPerVertexFogActive());

        // -Dborealium.terrainFogFadeOpt=false cleanly disables both per-vertex fog and stock NO_FADE
        BorealiumShaderOptimizer.setTerrainFogFadeOptForTesting(false);
        assertFalse(BorealiumShaderOptimizer.isPerVertexFogActive());
        assertFalse(BorealiumShaderOptimizer.isStockNoFadeRoutingActive());
        BorealiumShaderOptimizer.setTerrainFogFadeOptForTesting(null);
        assertTrue(BorealiumShaderOptimizer.isPerVertexFogActive());
        assertTrue(BorealiumShaderOptimizer.isStockNoFadeRoutingActive());

        // Explicit opt-out cleanly disables per-vertex fog even under safe wide fog
        BorealiumShaderOptimizer.setPerVertexFogOptInForTesting(false);
        assertFalse(BorealiumShaderOptimizer.isPerVertexFogActive());
        BorealiumShaderOptimizer.setPerVertexFogOptInForTesting(null);
        assertTrue(BorealiumShaderOptimizer.isPerVertexFogActive());

        TerrainFadeTracker.updateFogSafety(new FogParameters(0f, 0f, 0f, 1f, 128f, 256f, 192f, 256f), true);
        assertFalse(BorealiumShaderOptimizer.isPerVertexFogActive());

        TerrainFadeTracker.updateFogSafety(new FogParameters(0f, 0f, 0f, 1f, 12f, 40f, 192f, 256f), false);
        assertFalse(BorealiumShaderOptimizer.isPerVertexFogActive());
    }

    @Test
    void terrainFadeTrackerStateMachinePromotesWithoutPopping() {
        float inv500ms = 1.0f / 500.0f;
        // Untracked fresh region is settled by default
        assertTrue(TerrainFadeTracker.isRegionSettled(0, 1000, inv500ms));

        // Section starts fading in at regionTime=100
        TerrainFadeTracker.recordWrite(3, 17, 100);
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 100, inv500ms));
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 599, inv500ms));
        // Still within 4ms safety margin at exact boundary 100 + 500 = 600
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 600, inv500ms));
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 603, inv500ms));
        // Past 500ms + 4ms margin -> cleanly settled!
        assertTrue(TerrainFadeTracker.isRegionSettled(3, 605, inv500ms));
        // Once promoted, subsequent checks stay O(1) settled
        assertTrue(TerrainFadeTracker.isRegionSettled(3, 700, inv500ms));

        // Fade-out sentinel (< -1) must NEVER promote to NO_FADE
        TerrainFadeTracker.recordWrite(3, 18, -102);
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 100, inv500ms));
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 50_000, inv500ms));

        // Writing -1 settles that section again
        TerrainFadeTracker.recordWrite(3, 18, -1);
        assertTrue(TerrainFadeTracker.isRegionSettled(3, 50_000, inv500ms));

        // SGVK_NOT_YET sentinel must NEVER promote to NO_FADE
        TerrainFadeTracker.recordWrite(3, 19, TerrainFadeTracker.SGVK_NOT_YET);
        assertFalse(TerrainFadeTracker.isRegionSettled(3, 50_000, inv500ms));

        // Region clear immediately resets to settled
        TerrainFadeTracker.recordRegionClear(3);
        assertTrue(TerrainFadeTracker.isRegionSettled(3, 50_000, inv500ms));

        // Zero fade-in time (fadePeriodInv == +Infinity): active fade-in settles immediately, NOT_YET / fade-out stay fading
        TerrainFadeTracker.recordFadeInSeconds(0.0);
        assertEquals(Float.POSITIVE_INFINITY, TerrainFadeTracker.getFadePeriodInv());
        TerrainFadeTracker.recordWrite(4, 5, 250);
        assertTrue(TerrainFadeTracker.isRegionSettled(4, 250, TerrainFadeTracker.getFadePeriodInv()));
        TerrainFadeTracker.recordWrite(4, 6, -50);
        assertFalse(TerrainFadeTracker.isRegionSettled(4, 250, TerrainFadeTracker.getFadePeriodInv()));
    }

    @Test
    void noFadeCompanionPipelineClonesDefinesAndClearsOnEviction() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        Identifier terrainId = Identifier.parse(BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER);
        RenderPipeline base = RenderPipeline.builder()
            .withLocation(Identifier.parse("sodium:test_solid_bayer"))
            .withVertexShader(terrainId)
            .withFragmentShader(terrainId)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
            .withShaderDefine("USE_VERTEX_COMPRESSION")
            .withShaderDefine("USE_SPHERICAL_FOG")
            .withShaderDefine("ALPHA_CUTOUT", 0.1f)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_V3)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
            .build();

        RenderPipeline noFade = BorealiumShaderOptimizer.getOrCreateNoFadePipeline(base);
        assertNotNull(noFade, "FADE_BAYER pipeline must clone into NO_FADE companion");
        assertSame(noFade, BorealiumShaderOptimizer.getOrCreateNoFadePipeline(base), "Companion pipeline must be cached");

        ShaderDefines defines = noFade.getShaderDefines();
        assertTrue(defines.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_NONE));
        assertFalse(defines.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_BAYER));
        assertFalse(defines.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_FOG));
        assertTrue(defines.flags().contains(BorealiumShaderOptimizer.DEFINE_V3));
        assertTrue(defines.flags().contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED));
        assertTrue(defines.flags().contains("USE_SPHERICAL_FOG"));
        assertEquals("0.1", defines.values().get("ALPHA_CUTOUT"));
        assertTrue(noFade.getLocation().toString().endsWith("_nofade"));

        // Passing an already-NO_FADE pipeline returns null (no redundant clone)
        assertNull(BorealiumShaderOptimizer.buildNoFadeVariant(noFade));

        // clearNoFadePipelines() evicts cache
        BorealiumShaderOptimizer.clearNoFadePipelines();
        RenderPipeline noFade2 = BorealiumShaderOptimizer.getOrCreateNoFadePipeline(base);
        assertNotNull(noFade2);
        assertNotSame(noFade, noFade2);
    }

    @Test
    void ensureUpToDateClearsMapsAndNoFadeCacheOnInvalidationOrConfigChange() {
        Map<TerrainRenderPass, RenderPipeline> programs = new HashMap<>();
        Map<TerrainRenderPass, OitPipelineSet> oitPrograms = new HashMap<>();

        // Initial seed
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        programs.put(null, null);
        oitPrograms.put(null, null);

        // Same key, not invalidated -> preserved
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        assertEquals(1, programs.size());
        assertEquals(1, oitPrograms.size());

        // Explicit invalidate -> cleared
        BorealiumShaderOptimizer.invalidatePipelines();
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        assertTrue(programs.isEmpty());
        assertTrue(oitPrograms.isEmpty());

        // External shader pack transition -> cleared
        programs.put(null, null);
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return false; }
            @Override public boolean isIrisPackActive() { return false; }
            @Override public boolean isVitrailLoaded() { return true; }
            @Override public boolean isVitrailPackActive() { return true; }
        });
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        assertTrue(programs.isEmpty());
    }

    @Test
    void unrecognizedCompanionTerrainPatchDisablesFullV3ButPreservesSurgicalNoFadeUntilUnstrippableDiscard() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        assertTrue(BorealiumShaderOptimizer.isNoFadeSplitActive());
        assertFalse(BorealiumShaderTransformer.isCompanionTerrainPatchDetected());
        assertFalse(BorealiumShaderTransformer.isCompanionNoFadeBlocked());

        // 1. Polydium lobby-reveal VS patch: stands down full V3, returns VS verbatim,
        //    but KEEPS NO_FADE split active for surgical SGVK_FS_BAYER_BLOCK stripping!
        String polydiumPatchedVsh = """
            #version 460 core
            #include <sodium:globals.glsl>
            uniform float u_PolydiumRevealRadius;
            layout(location = 5) out float v_PolydiumReveal;
            void main() {}
            """;
        ShaderDefines bayerDefines = ShaderDefines.builder()
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
            .build();

        assertNotNull(BorealiumShaderTransformer.findUnrecognizedCompanionPatch(polydiumPatchedVsh));
        String outVs = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER,
            polydiumPatchedVsh,
            ShaderType.VERTEX,
            bayerDefines
        );
        assertEquals(polydiumPatchedVsh, outVs, "Companion terrain VS must return unmodified source");
        assertTrue(BorealiumShaderTransformer.isCompanionTerrainPatchDetected());
        assertFalse(BorealiumShaderOptimizer.captureSpecializationKey().active(), "Full V3 must stand down");
        assertTrue(BorealiumShaderOptimizer.isNoFadeSplitActive(), "Surgical companion NO_FADE must stay active");

        // 2. Companion FS with lobby-reveal + SGVulkanite Bayer discard -> NO_FADE strips ONLY Bayer block!
        String polydiumFshWithBayer = """
            #version 460 core
            uniform float u_PolydiumRevealRadius;
            layout(location = 5) in float v_PolydiumReveal;
            vec4 calculateFinalColor(vec4 color) {
                { uvec2 sgvkP = uvec2(gl_FragCoord.xy) & 3u; uint sgvkV = sgvkP.x ^ sgvkP.y;
                    if (v_fadeFactor < 1.0 && (float((sgvkV & 1u) << 3 | (sgvkP.y & 1u) << 2 | (sgvkV & 2u) | (sgvkP.y & 2u) >> 1) + 0.5) / 16.0 >= v_fadeFactor) discard; }
                float factor = 1.0;
                return color * v_PolydiumReveal * factor;
            }
            void main() {}
            """;
        ShaderDefines noFadeDefines = ShaderDefines.builder()
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .build();
        String outNoFadeFs = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER,
            polydiumFshWithBayer,
            ShaderType.FRAGMENT,
            noFadeDefines
        );
        assertTrue(outNoFadeFs.contains("u_PolydiumRevealRadius"), "Polydium lobby-reveal code must be preserved verbatim");
        assertTrue(outNoFadeFs.contains("v_PolydiumReveal"), "Polydium varying must be preserved verbatim");
        assertFalse(outNoFadeFs.contains("discard"), "SGVulkanite Bayer discard must be stripped on NO_FADE twin");
        assertFalse(BorealiumShaderTransformer.isCompanionNoFadeBlocked());
        assertTrue(BorealiumShaderOptimizer.isNoFadeSplitActive());

        // 3. Companion FS with an unstrippable non-cutout discard -> blocks NO_FADE split cleanly!
        String unstrippableDiscardFsh = """
            #version 460 core
            layout(location = 5) in float v_PolydiumReveal;
            void main() {
                if (v_PolydiumReveal <= 0.0) { discard; }
            }
            """;
        String outBlocked = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER,
            unstrippableDiscardFsh,
            ShaderType.FRAGMENT,
            noFadeDefines
        );
        assertEquals(unstrippableDiscardFsh, outBlocked);
        assertTrue(BorealiumShaderTransformer.isCompanionNoFadeBlocked());
        assertFalse(BorealiumShaderOptimizer.isNoFadeSplitActive());
    }

    @Test
    void balancedPresetEnablesHwFastNearestWithExactOptOut() {
        BorealiumConfig balanced = new BorealiumConfig();
        assertEquals(BorealiumPreset.BALANCED, balanced.preset());
        ShaderSpecializationKey keyBalanced = ShaderSpecializationKey.from(
            balanced, true, false, false, false, false, false, false
        );
        assertEquals(ShaderSpecializationKey.SamplingMode.HW_FAST, keyBalanced.samplingMode(),
            "BALANCED preset must unlock HW_FAST under Nearest filtering");

        // Explicit -Dborealium.exactNearest=true opt-out restores EXACT_NEAREST
        String prev = System.getProperty("borealium.exactNearest");
        try {
            System.setProperty("borealium.exactNearest", "true");
            ShaderSpecializationKey keyExact = ShaderSpecializationKey.from(
                balanced, true, false, false, false, false, false, false
            );
            assertEquals(ShaderSpecializationKey.SamplingMode.EXACT_NEAREST, keyExact.samplingMode());
        } finally {
            if (prev == null) {
                System.clearProperty("borealium.exactNearest");
            } else {
                System.setProperty("borealium.exactNearest", prev);
            }
        }

        // ULTRA_SAFE keeps Track 2 disabled
        BorealiumConfig ultraSafe = new BorealiumConfig();
        ultraSafe.applyPreset(BorealiumPreset.ULTRA_SAFE);
        assertFalse(ShaderSpecializationKey.from(
            ultraSafe, true, false, false, false, false, false, false
        ).active());
    }

    @Test
    void sgVulkaniteInstalledButDisabledUsesSinglePassDiscardFreeHsr() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        BorealiumShaderOptimizer.setSgVulkaniteFadeActiveForTesting(false);

        assertTrue(BorealiumShaderOptimizer.isSgVulkaniteLoaded());
        assertFalse(BorealiumShaderOptimizer.isSgVulkaniteFadeActive());
        assertFalse(BorealiumShaderOptimizer.isNoFadeSplitActive(),
            "When SGVulkanite is installed-but-OFF, no per-frame split should run");

        ShaderSpecializationKey key = BorealiumShaderOptimizer.captureSpecializationKey();
        assertTrue(key.active());
        assertEquals(ShaderSpecializationKey.FadeMode.FOG_FADE, key.fadeMode(),
            "Installed-but-OFF SGVulkanite must use discard-free single-pass FOG_FADE");
    }

    @Test
    void terrainFadeTrackerAllRegionsSettledFastPathTracksExactCount() {
        float inv500ms = 1.0f / 500.0f;
        assertTrue(TerrainFadeTracker.areAllRegionsSettled(), "Fresh tracker must be O(1) all-settled");

        TerrainFadeTracker.recordWrite(1, 3, 100);
        assertFalse(TerrainFadeTracker.areAllRegionsSettled(), "Active fade-in must clear O(1) fast path");

        // Completing fade-in promotes back to all-settled
        assertTrue(TerrainFadeTracker.isRegionSettled(1, 700, inv500ms));
        assertTrue(TerrainFadeTracker.areAllRegionsSettled(), "Settled fade-in must restore O(1) fast path");

        // Fade-out sentinel prevents fast path until cleared
        TerrainFadeTracker.recordWrite(2, 7, -50);
        assertFalse(TerrainFadeTracker.areAllRegionsSettled());
        TerrainFadeTracker.recordWrite(2, 7, -1);
        assertTrue(TerrainFadeTracker.areAllRegionsSettled());

        // SGVK_NOT_YET sentinel cleared by recordRegionClear
        TerrainFadeTracker.recordWrite(5, 0, TerrainFadeTracker.SGVK_NOT_YET);
        assertFalse(TerrainFadeTracker.areAllRegionsSettled());
        TerrainFadeTracker.recordRegionClear(5);
        assertTrue(TerrainFadeTracker.areAllRegionsSettled());
    }

    @Test
    void noFadeCompanionPreservesStringDefinesAndFadeResetClearsEntries() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        Identifier terrainId = Identifier.parse(BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER);
        RenderPipeline.Snippet stringDefineSnippet = new RenderPipeline.Snippet(
            Map.of(),
            Optional.of(ShaderDefines.builder().define("CUSTOM_STRING_MACRO", "CUSTOM_VAL").build()),
            Optional.empty(),
            new ColorTargetState[0],
            0,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            new VertexFormat[0],
            Optional.empty(),
            0
        );
        RenderPipeline base = RenderPipeline.builder()
            .withLocation(Identifier.parse("sodium:test_string_define"))
            .withVertexShader(terrainId)
            .withFragmentShader(terrainId)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
            .withSnippet(stringDefineSnippet)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_V3)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
            .build();

        RenderPipeline noFade = BorealiumShaderOptimizer.buildNoFadeVariant(base);
        assertNotNull(noFade);
        assertEquals("CUSTOM_VAL", noFade.getShaderDefines().values().get("CUSTOM_STRING_MACRO"));

        // Verify clearCompletedFadeIns resets settled entries to -1 so a later fadePeriod decrease doesn't resurrect them
        TerrainFadeTracker.recordWrite(9, 4, 100);
        assertTrue(TerrainFadeTracker.isRegionSettled(9, 700, 1.0f / 500.0f));
        // Even with a much longer fade period (e.g. 5000ms), the already-cleared entry must remain settled!
        assertTrue(TerrainFadeTracker.isRegionSettled(9, 700, 1.0f / 5000.0f));
    }

    private record ConfigOverride(
        boolean enabled,
        boolean tbdrShaderOpt,
        boolean fastNearestSampling,
        boolean fp16ShaderMath,
        boolean earlyFragmentTests,
        boolean greedyQuadMerging
    ) implements BorealiumConfigView {
        @Override public boolean neonQuadOptimizer() { return false; }
        @Override public boolean umaZeroCopyStaging() { return false; }
        @Override public int stagingRingMiB() { return 64; }
        @Override public boolean frontToBackSorting() { return false; }
        @Override public boolean tightAabbCulling() { return false; }
        @Override public boolean vulkanHiZCulling() { return false; }
        @Override public boolean indirectBatchConsolidation() { return false; }
        @Override public boolean pCoreThreadPinning() { return false; }
        @Override public int chunkBuilderThreadsOverride() { return 0; }
        @Override public boolean entityParticleOpt() { return false; }
        @Override public boolean f3TelemetryOverlay() { return false; }
    }
}
