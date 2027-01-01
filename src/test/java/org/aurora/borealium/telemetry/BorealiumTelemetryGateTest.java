package org.aurora.borealium.telemetry;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BorealiumTelemetryGateTest {

    @BeforeEach
    void setUp() {
        BorealiumTelemetryGate.resetForTests();
        resetAllMetrics(BorealiumMetrics.INSTANCE);
    }

    @AfterEach
    void tearDown() {
        BorealiumTelemetryGate.resetForTests();
        resetAllMetrics(BorealiumMetrics.INSTANCE);
    }

    @Test
    void inactiveGateShortCircuitsAllMetricWritesAndNanoTime() {
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertFalse(BorealiumTelemetryGate.isRecordingEnabled());
        assertEquals(0L, BorealiumTelemetryGate.nanoTimeIfActive());

        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        m.entitiesCulled.set(7);
        m.particlesCulled.set(11);
        m.lastCullTimeNs.set(123L);

        // Short-circuit: none of these should touch counters or call beginFrame()
        assertFalse(BorealiumTelemetryGate.beginFrameIfActive(m));
        BorealiumTelemetryGate.onFrameStart(m, 1_000_000_000L);
        assertEquals(7, m.entitiesCulled.get(), "onFrameStart must not touch metrics when inactive");
        assertEquals(11, m.particlesCulled.get());

        BorealiumTelemetryGate.setCullTimeNs(m, 999L);
        BorealiumTelemetryGate.setHiZTimeNs(m, 888L);
        BorealiumTelemetryGate.setDrawPrepTimeNs(m, 777L);
        BorealiumTelemetryGate.setEntityOptTimeNs(m, 666L);
        BorealiumTelemetryGate.setSectionCounts(m, 100, 20, 10, 70);
        BorealiumTelemetryGate.setIndirectDraws(m, 50, 10);
        BorealiumTelemetryGate.addIndirectDraws(m, 5, 2);
        BorealiumTelemetryGate.addEntitiesCulled(m, 3);
        BorealiumTelemetryGate.addParticlesCulled(m, 4);
        BorealiumTelemetryGate.addSectionsHiZCulled(m, 5);
        BorealiumTelemetryGate.recordQuadStats(m, 100, 80, 15, 5);
        BorealiumTelemetryGate.addStagingBytesSaved(m, 4096L);
        BorealiumTelemetryGate.incrementStagingCopiesCoalesced(m);

        assertEquals(123L, m.lastCullTimeNs.get());
        assertEquals(0L, m.lastHiZTimeNs.get());
        assertEquals(0L, m.lastDrawPrepTimeNs.get());
        assertEquals(0L, m.lastEntityOptTimeNs.get());
        assertEquals(0, m.sectionsSubmitted.get());
        assertEquals(0, m.indirectDrawsBefore.get());
        assertEquals(7, m.entitiesCulled.get());
        assertEquals(11, m.particlesCulled.get());
        assertEquals(0L, m.quadsBefore.get());
        assertEquals(0L, m.stagingBytesSaved.get());
        assertEquals(0L, m.stagingCopiesCoalesced.get());

        // Idle BorealiumBenchmark ring buffer must also short-circuit when telemetry is inactive
        BorealiumBenchmark bench = new BorealiumBenchmark();
        for (int i = 0; i < 32; i++) {
            bench.onFrameDurationNs(8_000_000L);
        }
        assertEquals(0, bench.ringSampleCount(), "IDLE ring writes must be skipped when TELEMETRY_ACTIVE=false");
    }

    @Test
    void activeGateRecordsMetricsAndResetsPerFrameCountersOnFrameStart() {
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        BorealiumTelemetryGate.setProfilingEnabled(true);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertTrue(BorealiumTelemetryGate.nanoTimeIfActive() != 0L);

        BorealiumTelemetryGate.setSectionCounts(m, 400, 100, 50, 250);
        BorealiumTelemetryGate.setIndirectDraws(m, 300, 120);
        BorealiumTelemetryGate.addEntitiesCulled(m, 14);
        BorealiumTelemetryGate.addParticlesCulled(m, 88);
        BorealiumTelemetryGate.addSectionsHiZCulled(m, 5);
        BorealiumTelemetryGate.setCullTimeNs(m, 250_000L);
        BorealiumTelemetryGate.recordQuadStats(m, 1000, 750, 200, 50);
        BorealiumTelemetryGate.addStagingBytesSaved(m, 65_536L);
        BorealiumTelemetryGate.incrementStagingCopiesCoalesced(m);

        assertEquals(400, m.sectionsSubmitted.get());
        assertEquals(100, m.sectionsFrustumCulled.get());
        assertEquals(55, m.sectionsHiZCulled.get());
        assertEquals(250, m.sectionsDrawn.get());
        assertEquals(300, m.indirectDrawsBefore.get());
        assertEquals(120, m.indirectDrawsAfter.get());
        assertEquals(14, m.entitiesCulled.get());
        assertEquals(88, m.particlesCulled.get());
        assertEquals(250_000L, m.lastCullTimeNs.get());
        assertEquals(1000L, m.quadsBefore.get());
        assertEquals(65_536L, m.stagingBytesSaved.get());
        assertEquals(1L, m.stagingCopiesCoalesced.get());

        // Frame start resets all per-frame counters cleanly while preserving lifetime counters
        BorealiumTelemetryGate.onFrameStart(m, 2_000_000_000L);
        assertEquals(0, m.sectionsSubmitted.get());
        assertEquals(0, m.sectionsFrustumCulled.get());
        assertEquals(0, m.sectionsHiZCulled.get());
        assertEquals(0, m.sectionsDrawn.get());
        assertEquals(0, m.indirectDrawsBefore.get());
        assertEquals(0, m.indirectDrawsAfter.get());
        assertEquals(0, m.entitiesCulled.get());
        assertEquals(0, m.particlesCulled.get());
        assertEquals(1000L, m.quadsBefore.get(), "Lifetime counters must not reset on beginFrame");
        assertEquals(65_536L, m.stagingBytesSaved.get());
    }

    @Test
    void f3OverlayTtlStatusGraceAndStateListenerBehaveDeterministically() {
        AtomicInteger transitions = new AtomicInteger();
        BorealiumTelemetryGate.setStateChangeListener(transitions::incrementAndGet);

        // Rendering F3 overlay automatically arms TTL
        BorealiumF3Overlay overlay = new BorealiumF3Overlay();
        List<String> lines = new ArrayList<>();
        long t0 = 10_000_000_000L;
        overlay.appendLines(lines, t0, BorealiumMetrics.INSTANCE, BorealiumConfigView.DEFAULT);
        assertFalse(lines.isEmpty());
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(1, transitions.get());

        // Before TTL expires, remains active and resets counters
        BorealiumTelemetryGate.onFrameStart(t0 + BorealiumTelemetryGate.DEFAULT_F3_TTL_NS - 1L);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(1, transitions.get());

        // After TTL expires, drops back to false automatically
        BorealiumTelemetryGate.onFrameStart(t0 + BorealiumTelemetryGate.DEFAULT_F3_TTL_NS);
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(2, transitions.get());

        // Status grace window arms and expires cleanly
        BorealiumTelemetryGate.armStatusGraceWindow(t0 + 1_000_000_000L, 2_000_000_000L);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(3, transitions.get());
        BorealiumTelemetryGate.onFrameStart(t0 + 2_500_000_000L);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        BorealiumTelemetryGate.onFrameStart(t0 + 3_000_000_000L);
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(4, transitions.get());

        // Explicit F3 visibility + benchmark overlap stays active until both turn off
        BorealiumTelemetryGate.setF3OverlayVisible(true, true);
        BorealiumTelemetryGate.setBenchmarkActive(true);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(5, transitions.get());
        BorealiumTelemetryGate.setF3OverlayVisible(false, true);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE, "Still active while benchmark runs");
        assertEquals(5, transitions.get());
        BorealiumTelemetryGate.setBenchmarkActive(false);
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(6, transitions.get());

        // F3 config disabled does not activate even when F3 open
        BorealiumTelemetryGate.setF3OverlayVisible(true, false);
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        assertEquals(6, transitions.get());
    }

    @Test
    void frameCountTtlFallbackExpiresWhenNoArgOnFrameStartUsed() {
        BorealiumTelemetryGate.noteF3OverlayRendered(1_000_000_000L);
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        for (int i = 0; i < BorealiumTelemetryGate.DEFAULT_F3_TTL_FRAMES - 1; i++) {
            BorealiumTelemetryGate.onFrameStart();
            assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        }
        BorealiumTelemetryGate.onFrameStart();
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
    }

    private static void resetAllMetrics(BorealiumMetrics m) {
        m.beginFrame();
        m.lastCullTimeNs.set(0L);
        m.lastHiZTimeNs.set(0L);
        m.lastDrawPrepTimeNs.set(0L);
        m.lastEntityOptTimeNs.set(0L);
        m.quadsBefore.set(0L);
        m.quadsAfter.set(0L);
        m.quadsMerged.set(0L);
        m.quadsDegenerateCulled.set(0L);
        m.stagingBytesSaved.set(0L);
        m.stagingCopiesCoalesced.set(0L);
    }
}
