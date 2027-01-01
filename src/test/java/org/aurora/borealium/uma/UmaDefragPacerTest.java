package org.aurora.borealium.uma;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UmaDefragPacerTest {

    @Test
    void capsSodiumLargeDefragBudgetEvenOnHealthy120HzFrames() {
        AtomicLong nowNs = new AtomicLong(1_000_000_000L);
        UmaDefragPacer pacer = new UmaDefragPacer(nowNs::get, true);

        for (int i = 0; i < 5; i++) {
            nowNs.addAndGet(8_333_333L); // ~120 Hz
            long start = pacer.beginFrame();
            int copies = pacer.capCopyCount(64);
            long bytes = pacer.capCopyBytes(64L * 1024L * 1024L);
            assertTrue(copies <= UmaDefragPacer.MAX_COPIES_PER_FRAME);
            assertTrue(bytes <= UmaDefragPacer.MAX_BYTES_PER_FRAME);
            assertEquals(UmaDefragPacer.MAX_COPIES_PER_FRAME, copies);
            assertEquals(UmaDefragPacer.MAX_BYTES_PER_FRAME, bytes);
            nowNs.addAndGet(100_000L);
            pacer.endFrame(start, copies, bytes);
        }
    }

    @Test
    void throttlesBudgetDuringFrameSpikesAndRecoversSmoothly() {
        AtomicLong nowNs = new AtomicLong(10_000_000_000L);
        UmaDefragPacer pacer = new UmaDefragPacer(nowNs::get, true);

        // Baseline healthy frame
        pacer.beginFrame();
        long healthyBytes = pacer.capCopyBytes(32L * 1024L * 1024L);
        int healthyCopies = pacer.capCopyCount(32);

        // Frame spike: 25 ms delta
        nowNs.addAndGet(25_000_000L);
        long spikeStart = pacer.beginFrame();
        long spikedBytes = pacer.capCopyBytes(32L * 1024L * 1024L);
        int spikedCopies = pacer.capCopyCount(32);

        assertTrue(spikedBytes < healthyBytes, "Frame spike must reduce defrag byte budget");
        assertTrue(spikedCopies < healthyCopies, "Frame spike must reduce defrag copy count");
        assertTrue(spikedBytes >= UmaDefragPacer.MIN_BYTES_PER_FRAME);
        assertTrue(spikedCopies >= UmaDefragPacer.MIN_COPIES_PER_FRAME);
        pacer.endFrame(spikeStart, spikedCopies, spikedBytes);

        // Recover across several smooth 8 ms frames
        for (int i = 0; i < 16; i++) {
            nowNs.addAndGet(8_000_000L);
            long s = pacer.beginFrame();
            pacer.endFrame(s, 1, 512L * 1024L);
        }
        nowNs.addAndGet(8_000_000L);
        pacer.beginFrame();
        long recoveredBytes = pacer.capCopyBytes(32L * 1024L * 1024L);
        assertTrue(recoveredBytes > spikedBytes, "Pacer must recover smoothly on fast frames");
    }

    @Test
    void backsOffWhenCompactionExceedsHalfMillisecondDeadline() {
        AtomicLong nowNs = new AtomicLong(50_000_000_000L);
        UmaDefragPacer pacer = new UmaDefragPacer(nowNs::get, true);

        nowNs.addAndGet(8_333_333L);
        long start = pacer.beginFrame();
        long deadline = pacer.computeDeadlineNs();
        assertEquals(start + UmaDefragPacer.HARD_DEADLINE_NS, deadline);

        long initialBytes = pacer.capCopyBytes(32L * 1024L * 1024L);

        // Simulate compaction taking 700 us (> 0.5 ms hard deadline)
        nowNs.addAndGet(700_000L);
        pacer.endFrame(start, 8, initialBytes);

        nowNs.addAndGet(8_333_333L);
        pacer.beginFrame();
        long throttledBytes = pacer.capCopyBytes(32L * 1024L * 1024L);
        assertTrue(throttledBytes <= initialBytes / 2,
                "Exceeding 0.5 ms compaction cap must cut subsequent frame budget in half");
    }

    @Test
    void passesThroughZeroAndInactiveModesUnchanged() {
        AtomicLong nowNs = new AtomicLong(1_000_000L);
        UmaDefragPacer inactive = new UmaDefragPacer(nowNs::get, false);
        assertEquals(48, inactive.capCopyCount(48));
        assertEquals(48L * 1024L * 1024L, inactive.capCopyBytes(48L * 1024L * 1024L));

        UmaDefragPacer active = new UmaDefragPacer(nowNs::get, true);
        assertEquals(0, active.capCopyCount(0));
        assertEquals(0L, active.capCopyBytes(0L));
    }

    @Test
    void deadlineCheckSkipsNanoTimeWhenNoDefragWorkHasRun() {
        AtomicLong clockCalls = new AtomicLong(0L);
        AtomicLong nowNs = new AtomicLong(10_000_000L);
        UmaDefragPacer.NanoClock countingClock = () -> {
            clockCalls.incrementAndGet();
            return nowNs.get();
        };

        // Idle frame: usedCopies == 0 && usedBytes == 0L -> MUST NOT call nanoTime even if deadline passed
        assertFalse(UmaDefragPacer.isDeadlineExceeded(1_000L, 0, 0L, countingClock));
        assertEquals(0L, clockCalls.get(), "Idle defrag budget check must never invoke System.nanoTime()");

        // Unarmed deadline -> MUST NOT call nanoTime even when work exists
        assertFalse(UmaDefragPacer.isDeadlineExceeded(Long.MAX_VALUE, 4, 4096L, countingClock));
        assertEquals(0L, clockCalls.get());

        // Active defrag before deadline -> calls clock once, returns false
        assertFalse(UmaDefragPacer.isDeadlineExceeded(20_000_000L, 1, 0L, countingClock));
        assertEquals(1L, clockCalls.get());

        // Active defrag at/after deadline -> calls clock, returns true
        assertTrue(UmaDefragPacer.isDeadlineExceeded(10_000_000L, 0, 1024L, countingClock));
        assertEquals(2L, clockCalls.get());
    }
}
