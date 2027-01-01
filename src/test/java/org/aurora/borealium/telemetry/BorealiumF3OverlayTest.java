package org.aurora.borealium.telemetry;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BorealiumF3OverlayTest {

    @Test
    void formatsActiveTelemetryLinesAndZeroDivSafely() {
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        resetMetrics(m);
        m.setActiveSocName("Apple M4 Max");
        m.setCoreCounts(10, 4);
        m.setNativeLoaded(true);
        m.setIrisShaderPackActive(false);
        m.sectionsSubmitted.set(500);
        m.sectionsDrawn.set(180);
        m.sectionsFrustumCulled.set(220);
        m.sectionsHiZCulled.set(100);
        m.indirectDrawsBefore.set(1000);
        m.indirectDrawsAfter.set(250);
        m.quadsBefore.set(10_000);
        m.quadsAfter.set(7_600);
        m.quadsMerged.set(1_800);
        m.quadsDegenerateCulled.set(600);
        m.stagingBytesSaved.set(24L * 1024L * 1024L);
        m.lastCullTimeNs.set(420_000L);

        BorealiumF3Overlay overlay = new BorealiumF3Overlay();
        List<String> lines = new ArrayList<>();
        overlay.appendLines(lines, 1_000_000_000L, m, BorealiumConfigView.DEFAULT);

        assertEquals(3, lines.size());
        assertEquals("[Borealium] ON | Apple M4 Max (10P+4E) | Native: OK | Iris: off", lines.get(0));
        assertEquals("[Borealium] Sections: 180/500 (Frustum:-220 HiZ:-100) | Draws: 250/1000 (-75%)", lines.get(1));
        assertEquals("[Borealium] Quads: -24% (merged 1800, degen 600) | UMA saved: 24 MB | Cull: 0.42 ms", lines.get(2));

        // Zero-division safety when all counters are 0
        resetMetrics(m);
        m.setActiveSocName("Apple M4 Max");
        m.setCoreCounts(10, 4);
        m.setNativeLoaded(true);
        List<String> zeroLines = new ArrayList<>();
        overlay.appendLines(zeroLines, 2_000_000_000L, m, BorealiumConfigView.DEFAULT);
        assertEquals(3, zeroLines.size());
        assertEquals("[Borealium] Sections: 0/0 (Frustum:-0 HiZ:-0) | Draws: 0/0 (0%)", zeroLines.get(1));
        assertEquals("[Borealium] Quads: 0% (merged 0, degen 0) | UMA saved: 0 MB | Cull: 0.00 ms", zeroLines.get(2));
    }

    @Test
    void formatsDisabledAndIrisYieldedAndRespectsOverlayToggle() {
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        resetMetrics(m);
        m.setActiveSocName("Apple M4 Max");
        m.setCoreCounts(10, 4);
        m.setNativeLoaded(false);

        BorealiumF3Overlay overlay = new BorealiumF3Overlay();

        // Disabled
        BorealiumConfigView disabledCfg = configWith(false, true);
        List<String> offLines = new ArrayList<>();
        overlay.appendLines(offLines, 1_000_000_000L, m, disabledCfg);
        assertEquals(2, offLines.size());
        assertEquals("[Borealium] OFF | Apple M4 Max (10P+4E) | Native: fallback | Iris: off", offLines.get(0));
        assertTrue(offLines.get(1).contains("Disabled"));

        // Iris yielded
        m.setIrisShaderPackActive(true);
        List<String> irisLines = new ArrayList<>();
        overlay.appendLines(irisLines, 2_000_000_000L, m, BorealiumConfigView.DEFAULT);
        assertEquals(2, irisLines.size());
        assertEquals("[Borealium] YIELDED | Apple M4 Max (10P+4E) | Native: fallback | Iris: ON", irisLines.get(0));
        assertTrue(irisLines.get(1).contains("Iris"));

        // Overlay hidden
        m.setIrisShaderPackActive(false);
        BorealiumConfigView hiddenCfg = configWith(true, false);
        List<String> hiddenLines = new ArrayList<>();
        overlay.appendLines(hiddenLines, 3_000_000_000L, m, hiddenCfg);
        assertTrue(hiddenLines.isEmpty());
    }

    @Test
    void reusesCachedStringsWithin250msWindowAndRefreshesAfter() {
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        resetMetrics(m);
        m.sectionsDrawn.set(10);
        m.sectionsSubmitted.set(20);

        BorealiumF3Overlay overlay = new BorealiumF3Overlay();
        List<String> first = new ArrayList<>();
        overlay.appendLines(first, 1_000_000_000L, m, BorealiumConfigView.DEFAULT);

        m.sectionsDrawn.set(99);
        List<String> withinWindow = new ArrayList<>();
        overlay.appendLines(withinWindow, 1_100_000_000L, m, BorealiumConfigView.DEFAULT);
        assertSame(first.get(1), withinWindow.get(1), "Must reuse cached string instance within 250ms");

        List<String> afterWindow = new ArrayList<>();
        overlay.appendLines(afterWindow, 1_250_000_000L, m, BorealiumConfigView.DEFAULT);
        assertNotSame(first.get(1), afterWindow.get(1));
        assertTrue(afterWindow.get(1).contains("99/20"));
    }

    private static void resetMetrics(BorealiumMetrics m) {
        m.beginFrame();
        m.quadsBefore.set(0);
        m.quadsAfter.set(0);
        m.quadsMerged.set(0);
        m.quadsDegenerateCulled.set(0);
        m.stagingBytesSaved.set(0);
        m.stagingCopiesCoalesced.set(0);
        m.lastCullTimeNs.set(0);
        m.lastHiZTimeNs.set(0);
        m.setIrisShaderPackActive(false);
        m.setNativeLoaded(false);
    }

    private static BorealiumConfigView configWith(boolean enabled, boolean overlayVisible) {
        BorealiumConfigView base = BorealiumConfigView.DEFAULT;
        return new BorealiumConfigView() {
            @Override public boolean enabled() { return enabled; }
            @Override public boolean tbdrShaderOpt() { return base.tbdrShaderOpt(); }
            @Override public boolean fastNearestSampling() { return base.fastNearestSampling(); }
            @Override public boolean fp16ShaderMath() { return base.fp16ShaderMath(); }
            @Override public boolean earlyFragmentTests() { return base.earlyFragmentTests(); }
            @Override public boolean neonQuadOptimizer() { return base.neonQuadOptimizer(); }
            @Override public boolean greedyQuadMerging() { return base.greedyQuadMerging(); }
            @Override public boolean umaZeroCopyStaging() { return base.umaZeroCopyStaging(); }
            @Override public int stagingRingMiB() { return base.stagingRingMiB(); }
            @Override public boolean frontToBackSorting() { return base.frontToBackSorting(); }
            @Override public boolean tightAabbCulling() { return base.tightAabbCulling(); }
            @Override public boolean vulkanHiZCulling() { return base.vulkanHiZCulling(); }
            @Override public boolean indirectBatchConsolidation() { return base.indirectBatchConsolidation(); }
            @Override public boolean pCoreThreadPinning() { return base.pCoreThreadPinning(); }
            @Override public int chunkBuilderThreadsOverride() { return base.chunkBuilderThreadsOverride(); }
            @Override public boolean entityParticleOpt() { return base.entityParticleOpt(); }
            @Override public boolean f3TelemetryOverlay() { return overlayVisible; }
        };
    }
}
