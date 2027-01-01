package org.aurora.borealium.world;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.world.ParticleLodGovernor.ParticleCategory;
import org.aurora.borealium.world.ParticleLodGovernor.TinyEntityCategory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParticleLodGovernorTest {

    @BeforeEach
    void setUp() {
        ParticleLodGovernor.resetForTest();
        BorealiumTelemetryGate.resetForTests();
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);
        BorealiumTelemetryGate.setProfilingEnabled(true);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.beginFrame();
    }

    @AfterEach
    void tearDown() {
        ParticleLodGovernor.resetForTest();
        BorealiumTelemetryGate.resetForTests();
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.beginFrame();
    }

    @Test
    void modCompatibilityDetectionIsSafeInUnitTestEnvironment() {
        ParticleLodGovernor.ensureInitialized();
        assertFalse(ParticleLodGovernor.isEntityCullingLoaded());
        assertFalse(ParticleLodGovernor.isImmediatelyFastLoaded());

        ParticleLodGovernor.setCompatibilityFlagsForTest(true, true);
        assertTrue(ParticleLodGovernor.hasExternalEntityCulling());
        assertTrue(ParticleLodGovernor.hasImmediatelyFastBatching());

        // Culling metrics & open-air sub-pixel LOD remain active alongside EntityCulling + ImmediatelyFast
        assertTrue(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.SIGN, 60.0 * 60.0, 70.0f, 1080, true));
        assertEquals(1, BorealiumMetrics.INSTANCE.entitiesCulled.get());
    }

    @Test
    void ambientParticlesKeepCloseSafeRadiusAndCullDistant() {
        // Close rain splash (8m <= 12m safe radius) must never cull
        assertFalse(ParticleLodGovernor.shouldCullParticleMath(
                ParticleCategory.AMBIENT_SPLASH_OR_DRIP, 0.1f, 8.0 * 8.0, 70.0f, 1080, true));
        assertEquals(0, BorealiumMetrics.INSTANCE.particlesCulled.get());

        // Far rain splash (45m > 40m max range) culls cleanly at normal FOV
        assertTrue(ParticleLodGovernor.shouldCullParticleMath(
                ParticleCategory.AMBIENT_SPLASH_OR_DRIP, 0.1f, 45.0 * 45.0, 70.0f, 1080, true));
        assertEquals(1, BorealiumMetrics.INSTANCE.particlesCulled.get());

        // Far underwater bubble (40m > 36m max range) culls cleanly
        assertTrue(ParticleLodGovernor.shouldCullParticleMath(
                ParticleCategory.AMBIENT_BUBBLE, 0.1f, 40.0 * 40.0, 70.0f, 1080, true));
        assertEquals(2, BorealiumMetrics.INSTANCE.particlesCulled.get());
    }

    @Test
    void subPixelAngularCullingAdaptsToFovAndSpyglassZoom() {
        // Small torch smoke particle (0.04m diameter) at 32 blocks (< 48m hard cap):
        // At 110 deg wide FOV & 720p: projScale = 720 / (2 * tan(55 deg)) ≈ 252 px -> 0.04 * 252 / 32 ≈ 0.315 px (< 1.30 px) -> CULLED
        assertTrue(ParticleLodGovernor.shouldCullParticleMath(
                ParticleCategory.AMBIENT_SMOKE_OR_ASH, 0.04f, 32.0 * 32.0, 110.0f, 720, true));

        // Same particle viewed through spyglass zoom (10 deg FOV) at 42 blocks:
        // projScale = 720 / (2 * tan(5 deg)) ≈ 4114 px -> 0.04 * 4114 / 42 ≈ 3.92 px (> 1.30 px) -> KEPT
        assertFalse(ParticleLodGovernor.shouldCullParticleMath(
                ParticleCategory.AMBIENT_SMOKE_OR_ASH, 0.04f, 42.0 * 42.0, 10.0f, 720, true));
    }

    @Test
    void essentialAndLargeParticlesNeverCull() {
        assertFalse(ParticleLodGovernor.shouldCullParticleMath(
                ParticleCategory.ESSENTIAL_OR_LARGE, 0.8f, 250.0 * 250.0, 90.0f, 1080, true));
        assertEquals(0, BorealiumMetrics.INSTANCE.particlesCulled.get());
    }

    @Test
    void tinyBlockEntitiesAndItemFramesCullAtSubPixelOrMaxRangePreservingMapsAndZoom() {
        // Nearby sign at 10m -> preserved
        assertFalse(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.SIGN, 10.0 * 10.0, 70.0f, 1080, true));

        // Distant illegible sign at 55m at normal FOV -> culled
        assertTrue(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.SIGN, 55.0 * 55.0, 70.0f, 1080, true));
        assertEquals(1, BorealiumMetrics.INSTANCE.entitiesCulled.get());

        // Spyglass-zoomed sign at 60m (10 deg FOV) -> preserved so player can read far signs via spyglass
        assertFalse(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.SIGN, 60.0 * 60.0, 10.0f, 1080, true));

        // Map item frame stays visible up to 96m (56m must NOT cull at 1080p 70deg FOV)
        assertFalse(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.MAP_ITEM_FRAME, 56.0 * 56.0, 70.0f, 1080, true));
        // Regular non-map item frame at 56m DOES cull
        assertTrue(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.ITEM_FRAME, 56.0 * 56.0, 70.0f, 1080, true));
        assertEquals(2, BorealiumMetrics.INSTANCE.entitiesCulled.get());

        // Exempt block entities (beacons, chests, spawners) never cull
        assertFalse(ParticleLodGovernor.shouldCullTinyEntityMath(
                TinyEntityCategory.EXEMPT, 300.0 * 300.0, 110.0f, 720, true));
    }

    @Test
    void configSwitchesDisableGovernorCleanly() {
        BorealiumServices.setConfig(new BorealiumConfigView() {
            @Override public boolean enabled() { return true; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return true; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return false; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return true; }
            @Override public boolean indirectBatchConsolidation() { return true; }
            @Override public boolean pCoreThreadPinning() { return true; }
            @Override public int chunkBuilderThreadsOverride() { return 0; }
            @Override public boolean entityParticleOpt() { return false; }
            @Override public boolean f3TelemetryOverlay() { return true; }
        });

        assertFalse(ParticleLodGovernor.isEnabled());
        assertFalse(ParticleLodGovernor.shouldCullBlockEntity(null, 0, 0, 0, false, false, 70.0f));
    }
}
