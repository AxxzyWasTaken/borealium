package org.aurora.borealium.vk2;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.renderopt.RenderOptGuiDepthState;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 9A steady-state CPU optimizations:
 * P3a settled push-constant stabilization, P4 blur-gate timestamp short-circuiting / Hi-Z
 * telemetry gating / plain Render-thread counters, and P1 Polydium PresentThread async policy.
 */
final class Wave9ASteadyCpuTest {

    @AfterEach
    void tearDown() {
        RenderOptConfig.setStabilizeSettledPushConstantsForTesting(null);
        PolydiumPresentAsyncPolicy.resetForTesting();
        PolydiumCoexistPolicy.resetForTesting();
        VulkanFastPathConfig.enabled = true;
        BorealiumTelemetryGate.resetForTests();
        DirectUmaUploads.resetForTesting();
        DirectTerrainDraws.resetForTesting();
    }

    @Test
    void p3aStabilizeSettledPushConstantsKillSwitchAndNoFadePipelineDetection() {
        assertTrue(RenderOptConfig.parseStabilizeSettledPushConstants(null));
        assertTrue(RenderOptConfig.parseStabilizeSettledPushConstants(""));
        assertTrue(RenderOptConfig.parseStabilizeSettledPushConstants("true"));
        assertFalse(RenderOptConfig.parseStabilizeSettledPushConstants("false"));
        assertFalse(RenderOptConfig.parseStabilizeSettledPushConstants(" FALSE "));

        assertTrue(RenderOptConfig.isStabilizeSettledPushConstantsEnabled());
        RenderOptConfig.setStabilizeSettledPushConstantsForTesting(false);
        assertFalse(RenderOptConfig.isStabilizeSettledPushConstantsEnabled());
        RenderOptConfig.setStabilizeSettledPushConstantsForTesting(true);
        assertTrue(RenderOptConfig.isStabilizeSettledPushConstantsEnabled());

        assertFalse(BorealiumShaderOptimizer.isNoFadePipeline(null));

        RenderPipeline noFade = buildStubPipeline("terrain_nofade", BorealiumShaderOptimizer.DEFINE_FADE_NONE);
        RenderPipeline bayer = buildStubPipeline("terrain_bayer", BorealiumShaderOptimizer.DEFINE_FADE_BAYER);
        RenderPipeline fog = buildStubPipeline("terrain_fog", BorealiumShaderOptimizer.DEFINE_FADE_FOG);
        RenderPipeline conflicting = buildStubPipeline(
                "terrain_both",
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_FADE_BAYER);

        assertTrue(BorealiumShaderOptimizer.isNoFadePipeline(noFade));
        assertFalse(BorealiumShaderOptimizer.isNoFadePipeline(bayer));
        assertFalse(BorealiumShaderOptimizer.isNoFadePipeline(fog));
        assertFalse(BorealiumShaderOptimizer.isNoFadePipeline(conflicting));
    }

    @Test
    void p4ScreenBlurGateSkipsTimestampsWhenNoBlurModOrIdleGameplay() {
        DirectSwapchainPolicy.ScreenBlurGate gate = new DirectSwapchainPolicy.ScreenBlurGate();

        // Without blur mod: never needs timestamp even when a screen is open.
        assertFalse(gate.needsTimestamp(false, false));
        assertFalse(gate.needsTimestamp(false, true));

        // With blur mod during idle gameplay (no screen ever opened): no timestamp needed.
        assertFalse(gate.needsTimestamp(true, false));

        // Screen opens -> timestamp needed.
        assertTrue(gate.needsTimestamp(true, true));
        assertTrue(gate.update(true, true, 1_000_000_000L));

        // Screen closes -> grace window active, so timestamp still needed until grace expires.
        assertTrue(gate.needsTimestamp(true, false));
        assertTrue(gate.update(true, false, 1_500_000_000L));
        assertTrue(gate.needsTimestamp(true, false));

        // Grace expires -> returns to steady gameplay, timestamp no longer needed!
        assertFalse(gate.update(true, false, 2_100_000_000L));
        assertFalse(gate.needsTimestamp(true, false));
    }

    @Test
    void p4RenderOptGuiDepthStateNeedsBlurTimestampTracksGraceLifecycle() {
        RenderOptGuiDepthState state = new RenderOptGuiDepthState();

        assertFalse(state.needsBlurTimestamp(false, true));
        assertFalse(state.needsBlurTimestamp(true, false));

        assertTrue(state.needsBlurTimestamp(true, true));
        assertFalse(state.canElideGuiDepthWithGrace(true, true, true, false, 10_000_000_000L));

        // Close screen -> grace window keeps needsBlurTimestamp true until elapsed
        assertTrue(state.needsBlurTimestamp(true, false));
        assertFalse(state.canElideGuiDepthWithGrace(true, true, false, false, 10_500_000_000L));
        assertTrue(state.canElideGuiDepthWithGrace(true, true, false, false, 11_500_000_000L));
        assertFalse(state.needsBlurTimestamp(true, false));
    }

    @Test
    void p4TelemetryGateShortCircuitsHiZTimingAndCullCountsWhenInactive() {
        BorealiumMetrics metrics = BorealiumMetrics.INSTANCE;
        BorealiumTelemetryGate.resetForTests();
        metrics.lastHiZTimeNs.set(1234L);
        metrics.sectionsHiZCulled.set(7);

        // Inactive: zero nanoTime call and zero metric mutations.
        assertEquals(0L, BorealiumTelemetryGate.nanoTimeIfActive());
        BorealiumTelemetryGate.setHiZTimeNs(0L);
        BorealiumTelemetryGate.recordHiZTimeFrom(0L);
        BorealiumTelemetryGate.addSectionsHiZCulled(1);
        assertEquals(1234L, metrics.lastHiZTimeNs.get());
        assertEquals(7, metrics.sectionsHiZCulled.get());

        // Active: records timing and cull deltas cleanly.
        BorealiumTelemetryGate.setF3OverlayVisible(true);
        long t0 = BorealiumTelemetryGate.nanoTimeIfActive();
        assertNotEquals(0L, t0);
        BorealiumTelemetryGate.recordHiZTimeFrom(t0);
        BorealiumTelemetryGate.addSectionsHiZCulled(3);
        assertTrue(metrics.lastHiZTimeNs.get() >= 0L);
        assertEquals(10, metrics.sectionsHiZCulled.get());
        BorealiumTelemetryGate.setHiZTimeNs(0L);
        assertEquals(0L, metrics.lastHiZTimeNs.get());
    }

    @Test
    void p4PlainRenderThreadCountersTrackDirectUploadsAndTerrainDrawsAccurately() {
        DirectUmaUploads.setConfiguredForTesting(true);
        DirectUmaUploads.recordDirectUpload();
        DirectUmaUploads.recordDirectUpload();
        DirectUmaUploads.recordFallback();
        DirectUmaUploads.recordRingExhaustion();
        assertEquals(2L, DirectUmaUploads.uploadsDirect());
        assertEquals(2L, DirectUmaUploads.fallbacks());
        assertEquals(1L, DirectUmaUploads.ringExhaustions());
        assertEquals("umaDirect=ON (2, fallbacks=2)", DirectUmaUploads.statusText());

        DirectTerrainDraws.setConfiguredForTesting(true);
        DirectTerrainDraws.recordDirectBatch(0);
        DirectTerrainDraws.recordDirectBatch(12);
        DirectTerrainDraws.recordDirectBatch(8);
        assertEquals(2L, DirectTerrainDraws.batchesDirect());
        assertEquals(20L, DirectTerrainDraws.drawsDirect());
        assertEquals("directDraws=ON (20)", DirectTerrainDraws.statusText());
    }

    @Test
    void p1PolydiumPresentAsyncPolicyAndMixinPluginGating() {
        assertTrue(PolydiumPresentAsyncPolicy.parseEnabled(null));
        assertTrue(PolydiumPresentAsyncPolicy.parseEnabled(""));
        assertTrue(PolydiumPresentAsyncPolicy.parseEnabled("true"));
        assertFalse(PolydiumPresentAsyncPolicy.parseEnabled("false"));
        assertFalse(PolydiumPresentAsyncPolicy.parseEnabled(" FALSE "));

        assertTrue(PolydiumPresentAsyncPolicy.isEnabled());
        PolydiumPresentAsyncPolicy.setEnabledForTesting(false);
        assertFalse(PolydiumPresentAsyncPolicy.isEnabled());
        PolydiumPresentAsyncPolicy.setEnabledForTesting(true);
        assertTrue(PolydiumPresentAsyncPolicy.isEnabled());
        VulkanFastPathConfig.enabled = false;
        assertFalse(PolydiumPresentAsyncPolicy.isEnabled());
        VulkanFastPathConfig.enabled = true;

        String mixin = "org.aurora.borealium.mixin.p2vk.PolydiumFramePathAsyncMixin";
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);
        Function<String, Optional<String>> audited = id -> "polydium".equals(id)
                ? Optional.of("1.5.3+26.3")
                : Optional.empty();
        Function<String, Optional<String>> unaudited = id -> "polydium".equals(id)
                ? Optional.of("1.6.0+26.3")
                : Optional.empty();

        Predicate<String> standalone = id -> id.equals("sodium");
        Predicate<String> polydiumMods = id -> id.equals("sodium") || id.equals("polydium") || id.equals("mixinsquared");

        // Standalone (no Polydium): must NOT apply (targets a Polydium class).
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, standalone, audited));

        // Audited Polydium Mode 1: applies.
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumMods, audited));

        // Audited Polydium Mode 2: applies.
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(true);
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumMods, audited));

        // Unaudited Polydium without force-version: stands down safely.
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumMods, unaudited));
    }

    private static RenderPipeline buildStubPipeline(String name, String... defines) {
        ShaderDefines.Builder defBuilder = ShaderDefines.builder();
        for (String d : defines) {
            defBuilder.define(d);
        }
        return RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", name))
                .withVertexShader(Identifier.fromNamespaceAndPath("borealium", "test_vsh"))
                .withFragmentShader(Identifier.fromNamespaceAndPath("borealium", "test_fsh"))
                .withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.TRIANGLES)
                .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                .withSnippet(new RenderPipeline.Snippet(
                        Map.of(),
                        Optional.of(defBuilder.build()),
                        Optional.empty(),
                        new com.mojang.renderpearl.api.pipeline.ColorTargetState[0],
                        0,
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        new VertexFormat[0],
                        Optional.empty(),
                        0))
                .build();
    }
}
