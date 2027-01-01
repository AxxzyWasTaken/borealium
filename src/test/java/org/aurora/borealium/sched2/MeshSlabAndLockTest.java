package org.aurora.borealium.sched2;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class MeshSlabAndLockTest {

    @Test
    void slabRetentionStartsLazilyAndEliminatesReallocOnNormalChunks() {
        // Unallocated buffer skips start() allocation completely
        var lazy = MeshSlabRetentionPolicy.decideOnStart(false, 0, 0, 0);
        assertEquals(MeshSlabRetentionPolicy.Action.LAZY_SKIP, lazy.action());

        // First push grows lazily to 4096 vertices (80 KiB < 128 KiB M_MMAP_THRESHOLD)
        int firstCap = MeshSlabRetentionPolicy.computeGrowCapacity(false, 0, 0, 4);
        assertEquals(MeshSlabRetentionPolicy.INITIAL_LAZY_VERTICES, firstCap);

        // Typical 32768-vertex slab is retained in-place with zero reallocs
        var retain = MeshSlabRetentionPolicy.decideOnStart(true, 32768, 12000, 0);
        assertEquals(MeshSlabRetentionPolicy.Action.RETAIN, retain.action());
        assertEquals(32768, retain.targetVertices());
        assertEquals(0, retain.nextLowUsageStreak());
    }

    @Test
    void slabTrimsFreakMegabaseSpikesAndShrinksAfterSustainedIdle() {
        // Dense megabase spike > MAX_RETAINED_VERTICES trims promptly to cap
        var trim = MeshSlabRetentionPolicy.decideOnStart(true, 262144, 150000, 0);
        assertEquals(MeshSlabRetentionPolicy.Action.SHRINK, trim.action());
        assertEquals(MeshSlabRetentionPolicy.MAX_RETAINED_VERTICES, trim.targetVertices());

        // Sustained low-usage builds trigger idle shrink only after IDLE_SHRINK_BUILDS
        int streak = 0;
        for (int i = 0; i < MeshSlabRetentionPolicy.IDLE_SHRINK_BUILDS - 1; i++) {
            var d = MeshSlabRetentionPolicy.decideOnStart(true, 65536, 512, streak);
            assertEquals(MeshSlabRetentionPolicy.Action.RETAIN, d.action());
            streak = d.nextLowUsageStreak();
        }
        var shrink = MeshSlabRetentionPolicy.decideOnStart(true, 65536, 512, streak);
        assertEquals(MeshSlabRetentionPolicy.Action.SHRINK, shrink.action());
        assertEquals(MeshSlabRetentionPolicy.IDLE_TARGET_VERTICES, shrink.targetVertices());
        assertEquals(0, shrink.nextLowUsageStreak());
    }

    @Test
    void adversarialOscillationZeroToOneToZeroCausesZeroShrinkChurn() {
        // Contrasting workload: alternating empty (0 verts) and medium (20,000 verts) chunks
        // must NEVER oscillate between shrink and grow!
        int cap = 32768;
        int streak = 0;
        int shrinkCount = 0;
        for (int i = 0; i < 2000; i++) {
            int used = (i % 2 == 0) ? 0 : 20000;
            var d = MeshSlabRetentionPolicy.decideOnStart(true, cap, used, streak);
            if (d.action() == MeshSlabRetentionPolicy.Action.SHRINK) {
                shrinkCount++;
            }
            streak = d.nextLowUsageStreak();
        }
        assertEquals(0, shrinkCount, "Alternating 0 <-> 20k vertex builds must cause zero shrink/grow churn");
    }

    @Test
    void concurrentReferenceMapPreservesIdentityAndHandlesMultiThreadedContention() throws Exception {
        // Identity semantics check: two distinct equal strings must map independently
        var idMap = new ConcurrentReference2ReferenceMap<String, Integer>(16, false);
        String a = new String("same");
        String b = new String("same");
        idMap.put(a, 1);
        idMap.put(b, 2);
        assertEquals(2, idMap.size());
        assertEquals(1, idMap.get(a));
        assertEquals(2, idMap.get(b));
        assertEquals(1, idMap.remove(a));
        assertNull(idMap.get(a));
        assertEquals(2, idMap.get(b));

        // Multithreaded stress test simulating ChunkBuilder workers + RenderThread drain
        var activeBuffers = new ConcurrentReference2ReferenceMap<Object, String>(256, true);
        int threads = 8;
        int opsPerThread = 2000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < opsPerThread; i++) {
                        Object key = new Object();
                        String val = tid + ":" + i;
                        assertNull(activeBuffers.put(key, val));
                        assertTrue(activeBuffers.containsKey(key));
                        assertSame(val, activeBuffers.get(key));
                        assertSame(val, activeBuffers.remove(key));
                        assertFalse(activeBuffers.containsKey(key));
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(activeBuffers.isEmpty());
    }

    @Test
    void uploadPacingDecouplesFromLargeStagingRingAndClampsSmallRings() {
        int ring96MiB = 96 * 1024 * 1024;
        int ring64MiB = 64 * 1024 * 1024;
        int ring4MiB = 4 * 1024 * 1024;

        // At 120 FPS (8.33 ms), 64 MiB and 96 MiB rings produce identical smooth ~4.16 MiB pacing
        // instead of vanilla Sodium's 51–76 MiB single-frame burst!
        long frame120FpsNs = 8_333_333L;
        long limit64 = UploadPacingBudget.computeUploadByteLimit(frame120FpsNs, ring64MiB);
        long limit96 = UploadPacingBudget.computeUploadByteLimit(frame120FpsNs, ring96MiB);
        assertEquals(limit64, limit96);
        assertTrue(limit96 >= 4L * UploadPacingBudget.MIB && limit96 <= 5L * UploadPacingBudget.MIB);

        // At 360 FPS (2.77 ms), clamps to MIN_UPLOAD_BYTES (2 MiB) so upload never stalls
        long limit360 = UploadPacingBudget.computeUploadByteLimit(2_777_777L, ring96MiB);
        assertEquals(UploadPacingBudget.MIN_UPLOAD_BYTES, limit360);

        // At 30 FPS (33.3 ms), clamps to MAX_UPLOAD_BYTES (12 MiB) instead of 76 MiB
        long limit30 = UploadPacingBudget.computeUploadByteLimit(33_333_333L, ring96MiB);
        assertEquals(UploadPacingBudget.MAX_UPLOAD_BYTES, limit30);

        // Small 4 MiB ring still safely clamps to 80% of physical ring capacity
        long limitSmall = UploadPacingBudget.computeUploadByteLimit(16_666_666L, ring4MiB);
        assertEquals((long) (ring4MiB * 0.8f), limitSmall);

        // Duration floor scales smoothly from 1.5 ms (high FPS) to 5.0 ms (low FPS)
        assertEquals(UploadPacingBudget.MIN_DURATION_FLOOR_NS, UploadPacingBudget.computeDurationFloorNs(4_000_000L));
        assertEquals(2_500_000L, UploadPacingBudget.computeDurationFloorNs(10_000_000L));
        assertEquals(UploadPacingBudget.MAX_DURATION_FLOOR_NS, UploadPacingBudget.computeDurationFloorNs(33_333_333L));
    }
}
