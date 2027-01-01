package org.aurora.borealium.world;

import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimatedSpriteFilterTest {

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    @Test
    void localSectionIndexUnpackingMatchesSodiumLayout() {
        int regionOriginX = 128;
        int regionOriginY = 64;
        int regionOriginZ = -256;

        for (int lx = 0; lx < 8; lx++) {
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 8; lz++) {
                    int idx = LocalSectionIndex.pack(lx, ly, lz);
                    assertEquals(regionOriginX + (lx << 4) + 8,
                            AnimatedSpriteFilter.sectionCenterX(regionOriginX, idx));
                    assertEquals(regionOriginY + (ly << 4) + 8,
                            AnimatedSpriteFilter.sectionCenterY(regionOriginY, idx));
                    assertEquals(regionOriginZ + (lz << 4) + 8,
                            AnimatedSpriteFilter.sectionCenterZ(regionOriginZ, idx));
                }
            }
        }
    }

    @Test
    void behindCameraAndFogCulledSectionsAreSkippedWhileVisibleAndNearKeepAnimating() {
        // Near section within 24 blocks stays active even if frustum=false or tight fog
        assertTrue(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 1.0f, 10.0f, false, 8, 64, 8));

        // Distant section behind camera (frustumVisible=false, >24m away) is skipped
        assertFalse(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 0.0f, 0.0f, false, 48, 64, 0));

        // Distant section in frustum but beyond opaque fog (cullDistance=96 + radius 14 = 110; dist=128)
        assertFalse(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 1.0f, 96.0f, true, 128, 64, 0));

        // Edge section touching fog boundary (dist=104 < 96+14=110) stays active cleanly
        assertTrue(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 1.0f, 96.0f, true, 104, 64, 0));

        // Transparent/non-opaque fog (alpha < 0.99f) preserves distant visible animations
        assertTrue(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 0.5f, 64.0f, true, 128, 64, 0));
    }

    @Test
    void disabledBorealiumNeverSkipsSprites() {
        BorealiumServices.setConfig(new BorealiumConfigView() {
            @Override public boolean enabled() { return false; }
            @Override public boolean tbdrShaderOpt() { return false; }
            @Override public boolean fastNearestSampling() { return false; }
            @Override public boolean fp16ShaderMath() { return false; }
            @Override public boolean earlyFragmentTests() { return false; }
            @Override public boolean neonQuadOptimizer() { return false; }
            @Override public boolean greedyQuadMerging() { return false; }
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
        });

        assertTrue(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 1.0f, 32.0f, false, 128, 64, 0));
    }

    @Test
    void disabledEntityParticleOptNeverSkipsSprites() {
        BorealiumServices.setConfig(new BorealiumConfigView() {
            @Override public boolean enabled() { return true; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return false; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return false; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return false; }
            @Override public boolean indirectBatchConsolidation() { return true; }
            @Override public boolean pCoreThreadPinning() { return true; }
            @Override public int chunkBuilderThreadsOverride() { return 0; }
            @Override public boolean entityParticleOpt() { return false; }
            @Override public boolean f3TelemetryOverlay() { return true; }
        });

        assertTrue(AnimatedSpriteFilter.shouldMarkSectionSprites(
                0.0, 64.0, 0.0, 1.0f, 32.0f, false, 128, 64, 0));
    }
}
