package org.aurora.borealium.chunkload;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkSortOutput;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic unit tests for {@link ChunkUploadPacer} verifying all 4 safety &amp; pacing
 * invariants plus adversarial contrasting workloads (0-&gt;1-&gt;0 steady oscillation, repeated
 * bursts, same-section superseding, mid-flight toggle drain, and zero-leak destroy).
 */
final class ChunkUploadPacerTest {

    private static final Vector3dc ORIGIN_CAM = new Vector3d(8.0, 64.0, 8.0);

    /**
     * Test double for {@link ChunkBuildOutput} tracking exact upload and {@code destroy()} counts
     * with synthetic mesh byte size and zero GL/Vulkan/NativeBuffer allocation.
     */
    private static final class TrackingBuildOutput extends ChunkBuildOutput {
        final String id;
        final long syntheticBytes;
        final AtomicInteger destroyCount = new AtomicInteger();

        TrackingBuildOutput(String id, RenderSection section, int submitTime, boolean blockingTask, long syntheticBytes) {
            super(section, submitTime, null, null, Collections.emptyMap(), blockingTask, 0L);
            this.id = id;
            this.syntheticBytes = syntheticBytes;
        }

        @Override
        public long calculateResultSize() {
            return this.syntheticBytes;
        }

        @Override
        public void destroy() {
            this.destroyCount.incrementAndGet();
        }
    }

    /**
     * Test double for {@link ChunkSortOutput} (pure translucent sort, NOT a {@link ChunkBuildOutput})
     * tracking exact {@code destroy()} counts.
     */
    private static final class TrackingSortOutput extends ChunkSortOutput {
        final String id;
        final long syntheticBytes;
        final AtomicInteger destroyCount = new AtomicInteger();

        TrackingSortOutput(String id, RenderSection section, int submitTime, long syntheticBytes) {
            super(section, submitTime);
            this.id = id;
            this.syntheticBytes = syntheticBytes;
        }

        @Override
        protected long calculateResultSize() {
            return this.syntheticBytes;
        }

        @Override
        public void destroy() {
            this.destroyCount.incrementAndGet();
        }
    }

    private static final class DisposableRenderSection extends RenderSection {
        private boolean testDisposed;

        DisposableRenderSection(int chunkX, int chunkY, int chunkZ) {
            super(null, chunkX, chunkY, chunkZ);
        }

        void markDisposed() {
            this.testDisposed = true;
        }

        @Override
        public boolean isDisposed() {
            return this.testDisposed || super.isDisposed();
        }
    }

    private static RenderSection distantSection(int index) {
        // Place well beyond NEARBY_IMMEDIATE_DIST_SQ (16 blocks) from ORIGIN_CAM (8, 64, 8).
        return new RenderSection(null, 10 + index, 4, 10);
    }

    private static RenderSection nearbySection() {
        // Chunk (0, 4, 0) center is (8, 72, 8) -> distance 8 blocks from ORIGIN_CAM (< 16 blocks).
        return new RenderSection(null, 0, 4, 0);
    }

    private static void drainWakeInto(ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink, ArrayList<BuilderTaskOutput> results) {
        BuilderTaskOutput item;
        while ((item = wakeSink.pollFirst()) != null) {
            results.add(item);
        }
    }

    private static void destroyReturned(ArrayList<BuilderTaskOutput> results) {
        for (BuilderTaskOutput r : results) {
            r.destroy();
        }
    }

    @Test
    void rule1BlockingAndNearbyEditsNeverDeferEvenUnderHeavyBurst() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        List<TrackingBuildOutput> allOutputs = new ArrayList<>();
        ArrayList<BuilderTaskOutput> frame1 = new ArrayList<>();

        // Flood with 40 distant background chunks FIRST, then 1 blocking edit + 1 nearby chunk at the end.
        for (int i = 0; i < 40; i++) {
            TrackingBuildOutput bg = new TrackingBuildOutput("bg-" + i, distantSection(i), 1, false, 64 * 1024);
            frame1.add(bg);
            allOutputs.add(bg);
        }
        TrackingBuildOutput blockingEdit = new TrackingBuildOutput("blocking-edit", distantSection(99), 2, true, 32 * 1024);
        TrackingBuildOutput nearbyEdit = new TrackingBuildOutput("nearby-edit", nearbySection(), 2, false, 32 * 1024);
        frame1.add(blockingEdit);
        frame1.add(nearbyEdit);
        allOutputs.add(blockingEdit);
        allOutputs.add(nearbyEdit);

        List<BuilderTaskOutput> frame1Uploaded = new ArrayList<>();
        pacer.runPacedFrame(frame1, wakeSink, ORIGIN_CAM, true, false, batch -> {
            frame1Uploaded.addAll(batch);
            clock.addAndGet(batch.size() * 60_000L); // 60 us per chunk
            return 0x1;
        });
        destroyReturned(frame1);

        // Both urgent outputs MUST upload on Frame 1 before any deferral!
        assertTrue(frame1Uploaded.contains(blockingEdit), "blockingTask must upload on Frame 1");
        assertTrue(frame1Uploaded.contains(nearbyEdit), "nearby (<16 blocks) chunk must upload on Frame 1");
        assertEquals(1, blockingEdit.destroyCount.get());
        assertEquals(1, nearbyEdit.destroyCount.get());
        // Background flood must have been paced rather than dumping all 42 chunks in 1 frame.
        assertTrue(frame1Uploaded.size() < 15, "Frame 1 should pace background flood, uploaded=" + frame1Uploaded.size());
        assertTrue(pacer.hasPending());
        assertEquals(1, wakeSink.size(), "Exactly 1 wake item must be armed in buildResults");

        // Drain remaining frames until complete and assert exact-once upload & destroy.
        Set<BuilderTaskOutput> totalUploaded = new HashSet<>(frame1Uploaded);
        int frames = 1;
        while (!wakeSink.isEmpty()) {
            frames++;
            ArrayList<BuilderTaskOutput> next = new ArrayList<>();
            drainWakeInto(wakeSink, next);
            pacer.runPacedFrame(next, wakeSink, ORIGIN_CAM, true, false, batch -> {
                for (BuilderTaskOutput b : batch) {
                    assertTrue(totalUploaded.add(b), "Duplicate upload detected!");
                }
                clock.addAndGet(batch.size() * 60_000L);
                return 0x2;
            });
            destroyReturned(next);
            assertTrue(frames < 60, "Drain must finish in bounded frames");
        }

        assertFalse(pacer.hasPending());
        assertEquals(allOutputs.size(), totalUploaded.size());
        for (TrackingBuildOutput out : allOutputs) {
            assertEquals(1, out.destroyCount.get(), "Output " + out.id + " must be destroyed exactly once");
        }
    }

    @Test
    void rule2ForwardProgressGuaranteedEvenWhenSingleUploadExceedsEntireBudget() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        List<TrackingBuildOutput> all = new ArrayList<>();
        ArrayList<BuilderTaskOutput> frame1 = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            TrackingBuildOutput out = new TrackingBuildOutput("heavy-" + i, distantSection(i), 1, false, 128 * 1024);
            frame1.add(out);
            all.add(out);
        }

        // Simulate pathological slow upload: EVERY single item takes 1.2 ms (> 220 us base budget!).
        int totalUploaded = 0;
        int frames = 0;
        ArrayList<BuilderTaskOutput> current = frame1;
        while (true) {
            frames++;
            AtomicInteger uploadedThisFrame = new AtomicInteger();
            pacer.runPacedFrame(current, wakeSink, ORIGIN_CAM, true, false, batch -> {
                uploadedThisFrame.addAndGet(batch.size());
                clock.addAndGet(batch.size() * 1_200_000L); // 1.2 ms each
                return 1;
            });
            destroyReturned(current);
            assertTrue(uploadedThisFrame.get() >= 1,
                    "Rule 2 violation: frame " + frames + " made zero forward progress");
            totalUploaded += uploadedThisFrame.get();
            if (wakeSink.isEmpty()) {
                break;
            }
            current = new ArrayList<>();
            drainWakeInto(wakeSink, current);
            assertTrue(frames <= all.size(), "Cannot take more frames than items");
        }

        assertEquals(all.size(), totalUploaded);
        assertFalse(pacer.hasPending());
        for (TrackingBuildOutput out : all) {
            assertEquals(1, out.destroyCount.get());
        }
    }

    @Test
    void rule3AdaptiveBudgetRampsWithBacklogAndBytes() {
        assertEquals(ChunkUploadPacer.BASE_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(0, 0L));
        assertEquals(ChunkUploadPacer.BASE_BUDGET_NS,
                ChunkUploadPacer.computeAdaptiveBudgetNs(ChunkUploadPacer.BACKLOG_LOW_THRESHOLD, 1024L));

        long mid = ChunkUploadPacer.computeAdaptiveBudgetNs(ChunkUploadPacer.BACKLOG_MID_THRESHOLD, 0L);
        assertEquals(ChunkUploadPacer.MID_BUDGET_NS, mid);

        long high = ChunkUploadPacer.computeAdaptiveBudgetNs(ChunkUploadPacer.BACKLOG_HIGH_THRESHOLD, 0L);
        assertEquals(ChunkUploadPacer.HIGH_BUDGET_NS, high);

        long pressure = ChunkUploadPacer.computeAdaptiveBudgetNs(ChunkUploadPacer.BACKLOG_HIGH_THRESHOLD + 1, 0L);
        assertEquals(ChunkUploadPacer.PRESSURE_BUDGET_NS, pressure);

        // High native byte pressure ramps budget even when item count is small.
        long bytePressure = ChunkUploadPacer.computeAdaptiveBudgetNs(4, ChunkUploadPacer.BYTES_HIGH_PRESSURE + 1L);
        assertEquals(ChunkUploadPacer.PRESSURE_BUDGET_NS, bytePressure);
    }

    @Test
    void adversarialZeroToOneSteadyOscillationHasZeroTimingOverhead() {
        AtomicInteger clockCalls = new AtomicInteger();
        ChunkUploadPacer pacer = new ChunkUploadPacer(() -> {
            clockCalls.incrementAndGet();
            return 1_000_000L;
        });
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        // Alternate 0 -> 1 -> 0 -> 1 frames 1,000 times (contrasting steady-state workload).
        for (int frame = 0; frame < 1_000; frame++) {
            ArrayList<BuilderTaskOutput> results = new ArrayList<>();
            TrackingBuildOutput single = null;
            if ((frame & 1) == 1) {
                single = new TrackingBuildOutput("steady-" + frame, distantSection(frame % 8), frame, false, 16 * 1024);
                results.add(single);
            }
            AtomicInteger batchSize = new AtomicInteger(-1);
            pacer.runPacedFrame(results, wakeSink, ORIGIN_CAM, true, false, batch -> {
                batchSize.set(batch.size());
                return 0;
            });
            destroyReturned(results);
            assertEquals((frame & 1), batchSize.get());
            if (single != null) {
                assertEquals(1, single.destroyCount.get());
            }
            assertTrue(wakeSink.isEmpty());
            assertFalse(pacer.hasPending());
        }

        // Fast-path guarantee: zero nanoTime() calls across all 1,000 steady frames!
        assertEquals(0, clockCalls.get(), "Steady 0/1-result frames must incur zero clock overhead");
    }

    @Test
    void adversarialRepeatedMediumBurstsCapPerFrameTimeAndDestroyExactlyOnce() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        List<TrackingBuildOutput> allProduced = new ArrayList<>();
        Set<BuilderTaskOutput> allUploaded = new HashSet<>();
        long maxFrameUploadNs = 0L;

        // 15 frames each injecting a burst of 16 distant chunks (240 total), 50 us per upload.
        int idCounter = 0;
        for (int f = 0; f < 15; f++) {
            ArrayList<BuilderTaskOutput> results = new ArrayList<>();
            drainWakeInto(wakeSink, results);
            for (int k = 0; k < 16; k++) {
                TrackingBuildOutput out = new TrackingBuildOutput("b-" + (idCounter++), distantSection(idCounter), f, false, 64 * 1024);
                results.add(out);
                allProduced.add(out);
            }
            long before = clock.get();
            pacer.runPacedFrame(results, wakeSink, ORIGIN_CAM, true, false, batch -> {
                for (BuilderTaskOutput b : batch) {
                    assertTrue(allUploaded.add(b), "Duplicate upload in repeated burst");
                }
                clock.addAndGet(batch.size() * 50_000L);
                return 1;
            });
            long frameUploadNs = clock.get() - before;
            if (frameUploadNs > maxFrameUploadNs) {
                maxFrameUploadNs = frameUploadNs;
            }
            destroyReturned(results);
        }

        // Drain the rest after bursts stop.
        int drainFrames = 0;
        while (!wakeSink.isEmpty()) {
            drainFrames++;
            ArrayList<BuilderTaskOutput> results = new ArrayList<>();
            drainWakeInto(wakeSink, results);
            pacer.runPacedFrame(results, wakeSink, ORIGIN_CAM, true, false, batch -> {
                for (BuilderTaskOutput b : batch) {
                    assertTrue(allUploaded.add(b), "Duplicate upload during drain");
                }
                clock.addAndGet(batch.size() * 50_000L);
                return 1;
            });
            destroyReturned(results);
            assertTrue(drainFrames < 200);
        }

        // Without pacer, 16 chunks * 50 us = 800 us every single burst frame; even more with backlog.
        // With adaptive pacing, frames stay cleanly bounded well below full unpaced drain.
        assertTrue(maxFrameUploadNs <= ChunkUploadPacer.HIGH_BUDGET_NS + 400_000L,
                "Unexpected spike: " + maxFrameUploadNs + " ns");
        assertEquals(allProduced.size(), allUploaded.size());
        assertFalse(pacer.hasPending());
        assertEquals(0L, pacer.pendingBytes());
        for (TrackingBuildOutput out : allProduced) {
            assertEquals(1, out.destroyCount.get(), "Leak or double-free on " + out.id);
        }
    }

    @Test
    void sameSectionBuildSupersedesOlderDeferredBuildWithoutClobberingSortOutput() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        RenderSection targetSection = distantSection(50);
        TrackingBuildOutput blocker0 = new TrackingBuildOutput("blocker0", distantSection(1), 1, false, 32 * 1024);
        TrackingBuildOutput blocker1 = new TrackingBuildOutput("blocker1", distantSection(2), 1, false, 32 * 1024);
        TrackingBuildOutput oldBuild = new TrackingBuildOutput("old-build", targetSection, 10, false, 64 * 1024);
        TrackingSortOutput sortOut = new TrackingSortOutput("sort-out", targetSection, 11, 16 * 1024);

        // Frame 1: upload 1 slow blocker (300 us), defer blocker1 + oldBuild + sortOut.
        ArrayList<BuilderTaskOutput> frame1 = new ArrayList<>(List.of(blocker0, blocker1, oldBuild, sortOut));
        pacer.runPacedFrame(frame1, wakeSink, ORIGIN_CAM, true, false, batch -> {
            clock.addAndGet(batch.size() * 300_000L);
            return 0;
        });
        destroyReturned(frame1);
        assertEquals(0, oldBuild.destroyCount.get(), "oldBuild should still be deferred");
        assertEquals(0, sortOut.destroyCount.get(), "sortOut should still be deferred");

        // Frame 2: newer blocking edit for targetSection arrives -> must supersede & destroy oldBuild immediately,
        // while keeping sortOut intact in pendingSorts!
        TrackingBuildOutput newUrgentBuild = new TrackingBuildOutput("urgent-build", targetSection, 20, true, 64 * 1024);
        ArrayList<BuilderTaskOutput> frame2 = new ArrayList<>();
        drainWakeInto(wakeSink, frame2);
        frame2.add(newUrgentBuild);

        List<BuilderTaskOutput> frame2Uploaded = new ArrayList<>();
        pacer.runPacedFrame(frame2, wakeSink, ORIGIN_CAM, true, false, batch -> {
            frame2Uploaded.addAll(batch);
            clock.addAndGet(batch.size() * 300_000L);
            return 0;
        });
        destroyReturned(frame2);

        assertEquals(1, oldBuild.destroyCount.get(), "Superseded oldBuild must be destroyed immediately");
        assertFalse(frame2Uploaded.contains(oldBuild), "Superseded oldBuild must NEVER be uploaded");
        assertTrue(frame2Uploaded.contains(newUrgentBuild), "New urgent build must upload on Frame 2");
        assertEquals(1, newUrgentBuild.destroyCount.get());
        assertEquals(1L, pacer.totalSupersededDestroyed());

        // Drain remainder and verify sortOut is uploaded & destroyed exactly once.
        boolean sawSort = frame2Uploaded.contains(sortOut);
        while (!wakeSink.isEmpty()) {
            ArrayList<BuilderTaskOutput> next = new ArrayList<>();
            drainWakeInto(wakeSink, next);
            List<BuilderTaskOutput> uploaded = new ArrayList<>();
            pacer.runPacedFrame(next, wakeSink, ORIGIN_CAM, true, false, batch -> {
                uploaded.addAll(batch);
                clock.addAndGet(batch.size() * 300_000L);
                return 0;
            });
            destroyReturned(next);
            if (uploaded.contains(sortOut)) {
                sawSort = true;
            }
        }
        assertTrue(sawSort, "ChunkSortOutput must not be clobbered by ChunkBuildOutput superseding");
        assertEquals(1, sortOut.destroyCount.get());
        assertEquals(1, blocker0.destroyCount.get());
        assertEquals(1, blocker1.destroyCount.get());
    }

    @Test
    void disposedSectionWhileQueuedIsDestroyedCleanlyAndNeverUploaded() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        RenderSection liveSec0 = distantSection(0);
        DisposableRenderSection doomedSec = new DisposableRenderSection(11, 4, 10);
        RenderSection liveSec2 = distantSection(2);

        TrackingBuildOutput out0 = new TrackingBuildOutput("live-0", liveSec0, 1, false, 32 * 1024);
        TrackingBuildOutput doomed = new TrackingBuildOutput("doomed", doomedSec, 1, false, 32 * 1024);
        TrackingBuildOutput out2 = new TrackingBuildOutput("live-2", liveSec2, 1, false, 32 * 1024);

        ArrayList<BuilderTaskOutput> frame1 = new ArrayList<>(List.of(out0, doomed, out2));
        pacer.runPacedFrame(frame1, wakeSink, ORIGIN_CAM, true, false, batch -> {
            clock.addAndGet(batch.size() * 300_000L);
            return 0;
        });
        destroyReturned(frame1);

        // Unload doomedSec while its build output is sitting deferred (or as wakeHead).
        doomedSec.markDisposed();

        Set<BuilderTaskOutput> remainingUploaded = new HashSet<>();
        while (!wakeSink.isEmpty()) {
            ArrayList<BuilderTaskOutput> next = new ArrayList<>();
            drainWakeInto(wakeSink, next);
            pacer.runPacedFrame(next, wakeSink, ORIGIN_CAM, true, false, batch -> {
                remainingUploaded.addAll(batch);
                clock.addAndGet(batch.size() * 300_000L);
                return 0;
            });
            destroyReturned(next);
        }

        assertFalse(remainingUploaded.contains(doomed), "Disposed section must never be uploaded");
        assertEquals(1, doomed.destroyCount.get(), "Disposed section output must still be destroyed exactly once");
        assertEquals(1, out0.destroyCount.get());
        assertEquals(1, out2.destroyCount.get());
        assertFalse(pacer.hasPending());
        assertEquals(0L, pacer.pendingBytes());
    }

    @Test
    void rule4ToggleOffMidFlightAndImmediateFrameDrainAllCleanlyWithExactOnceDestroy() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        List<TrackingBuildOutput> all = new ArrayList<>();
        ArrayList<BuilderTaskOutput> frame1 = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            TrackingBuildOutput out = new TrackingBuildOutput("t-" + i, distantSection(i), 1, false, 64 * 1024);
            frame1.add(out);
            all.add(out);
        }

        Set<BuilderTaskOutput> uploaded = new HashSet<>();
        pacer.runPacedFrame(frame1, wakeSink, ORIGIN_CAM, true, false, batch -> {
            uploaded.addAll(batch);
            clock.addAndGet(batch.size() * 250_000L);
            return 1;
        });
        destroyReturned(frame1);
        assertTrue(pacer.hasPending());
        assertEquals(1, wakeSink.size());

        // Toggle Borealium OFF mid-flight: next frame MUST drain every remaining item immediately.
        ArrayList<BuilderTaskOutput> frame2 = new ArrayList<>();
        drainWakeInto(wakeSink, frame2);
        pacer.runPacedFrame(frame2, wakeSink, ORIGIN_CAM, false, false, batch -> {
            for (BuilderTaskOutput b : batch) {
                assertTrue(uploaded.add(b), "Duplicate upload on toggle-off drain");
            }
            return 2;
        });
        destroyReturned(frame2);

        assertTrue(wakeSink.isEmpty());
        assertFalse(pacer.hasPending());
        assertEquals(0L, pacer.pendingBytes());
        assertEquals(all.size(), uploaded.size());
        for (TrackingBuildOutput out : all) {
            assertEquals(1, out.destroyCount.get(), "Exact-once destroy violated for " + out.id);
        }
    }

    @Test
    void rule4DestroyAllPlusSodiumWakeDrainFreesEveryDeferredOutputExactlyOnce() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        ChunkUploadPacer pacer = new ChunkUploadPacer(clock::get);
        ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink = new ConcurrentLinkedDeque<>();

        List<TrackingBuildOutput> all = new ArrayList<>();
        ArrayList<BuilderTaskOutput> frame1 = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            TrackingBuildOutput out = new TrackingBuildOutput("d-" + i, distantSection(i), 1, false, 64 * 1024);
            frame1.add(out);
            all.add(out);
        }

        pacer.runPacedFrame(frame1, wakeSink, ORIGIN_CAM, true, false, batch -> {
            clock.addAndGet(batch.size() * 250_000L);
            return 1;
        });
        destroyReturned(frame1);
        assertTrue(pacer.hasPending());
        assertEquals(1, wakeSink.size());

        // Simulate RenderSectionManager.destroy():
        //   1) @Inject(HEAD) calls pacer.destroyAll() (frees K-1 deferred items)
        //   2) Sodium's own destroy() collects and destroys buildResults (frees the 1 wake item)
        pacer.destroyAll();
        ArrayList<BuilderTaskOutput> sodiumDrain = new ArrayList<>();
        drainWakeInto(wakeSink, sodiumDrain);
        destroyReturned(sodiumDrain);

        assertFalse(pacer.hasPending());
        assertEquals(0, pacer.pendingCount());
        assertEquals(0L, pacer.pendingBytes());
        for (TrackingBuildOutput out : all) {
            assertEquals(1, out.destroyCount.get(),
                    "World-unload destroy must free " + out.id + " exactly once (no leak, no double-free)");
        }
    }
}
