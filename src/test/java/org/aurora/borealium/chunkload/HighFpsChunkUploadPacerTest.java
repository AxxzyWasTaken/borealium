package org.aurora.borealium.chunkload;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class HighFpsChunkUploadPacerTest {

    @Test
    void ultraHighFpsTightensLowMidHighBudgetsWhilePreservingHardPressureValve() {
        // Legacy / <= 667 FPS (>= 1.5 ms) remains identical to 2-arg method
        assertEquals(ChunkUploadPacer.computeAdaptiveBudgetNs(8, 0L),
                ChunkUploadPacer.computeAdaptiveBudgetNs(8, 0L, 0L));
        assertEquals(ChunkUploadPacer.computeAdaptiveBudgetNs(64, 0L),
                ChunkUploadPacer.computeAdaptiveBudgetNs(64, 0L, 1_500_000L));
        assertEquals(ChunkUploadPacer.computeAdaptiveBudgetNs(192, 0L),
                ChunkUploadPacer.computeAdaptiveBudgetNs(192, 0L, 4_000_000L));

        // At 2,187 FPS (457 us/frame), budgets tighten smoothly to prevent 1%-low spikes
        long frame2187Ns = 457_000L;
        long low2187 = ChunkUploadPacer.computeAdaptiveBudgetNs(8, 0L, frame2187Ns);
        long mid2187 = ChunkUploadPacer.computeAdaptiveBudgetNs(64, 0L, frame2187Ns);
        long high2187 = ChunkUploadPacer.computeAdaptiveBudgetNs(192, 0L, frame2187Ns);
        assertTrue(low2187 >= ChunkUploadPacer.ULTRA_HIGH_FPS_MIN_BASE_BUDGET_NS && low2187 < 160_000L,
                "Expected tightened ~128 us low budget at 2,187 FPS, got " + low2187);
        assertTrue(mid2187 >= ChunkUploadPacer.ULTRA_HIGH_FPS_MIN_MID_BUDGET_NS && mid2187 < 260_000L,
                "Expected tightened ~228 us mid budget at 2,187 FPS, got " + mid2187);
        assertTrue(high2187 >= ChunkUploadPacer.ULTRA_HIGH_FPS_MIN_HIGH_BUDGET_NS && high2187 < 480_000L,
                "Expected tightened ~434 us high budget at 2,187 FPS, got " + high2187);
        assertTrue(low2187 < mid2187 && mid2187 < high2187);

        // At 4,000 FPS (250 us/frame), clamps at minimum ultra-high-FPS floors (never starves)
        long frame4000Ns = 250_000L;
        assertEquals(ChunkUploadPacer.ULTRA_HIGH_FPS_MIN_BASE_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(8, 0L, frame4000Ns));
        assertEquals(ChunkUploadPacer.ULTRA_HIGH_FPS_MIN_MID_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(64, 0L, frame4000Ns));
        assertEquals(ChunkUploadPacer.ULTRA_HIGH_FPS_MIN_HIGH_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(192, 0L, frame4000Ns));

        // Hard backlog or native-byte pressure ALWAYS overrides tightening to prevent native memory bloat
        assertEquals(ChunkUploadPacer.PRESSURE_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(ChunkUploadPacer.BACKLOG_HIGH_THRESHOLD + 1, 0L, frame4000Ns));
        assertEquals(ChunkUploadPacer.PRESSURE_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(8, ChunkUploadPacer.BYTES_HIGH_PRESSURE + 1L, frame4000Ns));
    }
}
