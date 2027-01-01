package org.aurora.borealium.sched2;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class HighFpsUploadPacingAndClusterTest {

    @Test
    void ultraHighFpsUploadPacingTightensBelow2MsWhilePreserving30To500FpsCurve() {
        int ring96MiB = 96 * 1024 * 1024;
        int ring256KiB = 256 * 1024;

        // 2,187 FPS (~0.457 ms): smoothly tighter than 2 MiB / 1.5 ms to stop 1%-low spikes
        long frame2187FpsNs = 457_000L;
        long bytes2187 = UploadPacingBudget.computeUploadByteLimit(frame2187FpsNs, ring96MiB);
        long dur2187 = UploadPacingBudget.computeDurationFloorNs(frame2187FpsNs);
        assertTrue(bytes2187 >= 400 * 1024L && bytes2187 <= 550 * 1024L,
                "Expected ~468 KiB byte cap at 2,187 FPS, got " + bytes2187);
        assertTrue(dur2187 >= 180_000L && dur2187 <= 250_000L,
                "Expected ~205 us duration floor at 2,187 FPS, got " + dur2187);

        // 4,000 FPS (0.25 ms): clamps safely to ultra-high-FPS floors (256 KiB / 180 us)
        long frame4000FpsNs = 250_000L;
        assertEquals(UploadPacingBudget.ULTRA_HIGH_FPS_MIN_UPLOAD_BYTES,
                UploadPacingBudget.computeUploadByteLimit(frame4000FpsNs, ring96MiB));
        assertEquals(UploadPacingBudget.ULTRA_HIGH_FPS_MIN_DURATION_FLOOR_NS,
                UploadPacingBudget.computeDurationFloorNs(frame4000FpsNs));

        // Tiny ring still caps at 80% of physical ring size even at ultra-high FPS
        assertEquals((long) (ring256KiB * 0.8f),
                UploadPacingBudget.computeUploadByteLimit(frame4000FpsNs, ring256KiB));

        // Boundary at 2.0 ms (500 FPS) and slower preserves exact existing 2 MiB / 1.5 ms behavior
        assertEquals(UploadPacingBudget.MIN_UPLOAD_BYTES,
                UploadPacingBudget.computeUploadByteLimit(2_000_000L, ring96MiB));
        assertEquals(UploadPacingBudget.MIN_DURATION_FLOOR_NS,
                UploadPacingBudget.computeDurationFloorNs(2_000_000L));
        assertEquals(UploadPacingBudget.MIN_UPLOAD_BYTES,
                UploadPacingBudget.computeUploadByteLimit(2_777_777L, ring96MiB));
        assertEquals(UploadPacingBudget.MIN_DURATION_FLOOR_NS,
                UploadPacingBudget.computeDurationFloorNs(4_000_000L));
    }

    @Test
    void j616cChunkBuilderWorkersAvoidEightOnFiveP1OversubscriptionAndKeepP0Isolated() {
        // Real M4 Max J616C topology: P0 = cpu0,5-8 (0x01E1), P1 = cpu9-13 (0x3E00), E = cpu1-4 (0x001E)
        ClusterTopology j616c = new ClusterTopology(
                1, 14, 10, 4, new long[]{0x01E1L, 0x3E00L}, 0x001EL, 4, 0x3FFFL, 0, true, true, true
        );

        // First 5 workers pin strictly to P1 (0x3E00)
        for (int w = 0; w < 5; w++) {
            long mask = ClusterThreadScheduler.resolveChunkBuilderWorkerMask(j616c, w);
            assertEquals(0x3E00L, mask, "Worker " + w + " should pin to dedicated P1 cluster");
            assertEquals(0L, mask & j616c.pClusterMask(0), "Worker " + w + " must never overlap P0");
        }

        // Workers 5..7 overflow onto P1+E (0x3E1E) to eliminate 8-on-5 P1 oversubscription while keeping P0 clean
        for (int w = 5; w < 8; w++) {
            long mask = ClusterThreadScheduler.resolveChunkBuilderWorkerMask(j616c, w);
            assertEquals(0x3E1EL, mask, "Overflow worker " + w + " should spread across P1+E");
            assertEquals(0L, mask & j616c.pClusterMask(0), "Overflow worker " + w + " must stay strictly disjoint from P0");
        }

        // Homogeneous x86 returns 0 (no pinning)
        ClusterTopology symmetric = new ClusterTopology(
                1, 24, 24, 0, new long[]{0xFFFFFFL}, 0L, 0, 0xFFFFFFL, 0, false, false, false
        );
        assertEquals(0L, ClusterThreadScheduler.resolveChunkBuilderWorkerMask(symmetric, 0));
        assertEquals(0L, ClusterThreadScheduler.resolveChunkBuilderWorkerMask(symmetric, 7));
    }
}
