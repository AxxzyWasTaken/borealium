package org.aurora.borealium.world;

import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranslucentSortGovernorTest {

    private TranslucentSortGovernor governor;

    @BeforeEach
    void setUp() {
        this.governor = new TranslucentSortGovernor();
    }

    @Test
    void sectionPosBitPackingMatchesMinecraft() {
        int[][] coords = {
                {0, 0, 0},
                {1, -4, 7},
                {-15, 3, -22},
                {1024, 19, -2048}
        };
        for (int[] c : coords) {
            long expected = SectionPos.asLong(c[0], c[1], c[2]);
            long actual = TranslucentSortGovernor.packSectionPos(c[0], c[1], c[2]);
            assertEquals(expected, actual);
            assertEquals((c[0] << 4) + 8.0, TranslucentSortGovernor.sectionCenterX(actual));
            assertEquals((c[1] << 4) + 8.0, TranslucentSortGovernor.sectionCenterY(actual));
            assertEquals((c[2] << 4) + 8.0, TranslucentSortGovernor.sectionCenterZ(actual));
        }
    }

    @Test
    void nearSectionsAlwaysSortImmediatelyEvenUnderFastFlight() {
        governor.beginFrame(8.0, 64.0, 8.0);
        // Simulate fast Elytra step (2.0 blocks/frame)
        governor.beginFrame(10.0, 64.0, 8.0);
        assertEquals(TranslucentSortGovernor.FAST_DISTANT_BUDGET, governor.distantBudgetThisFrame());

        // Many near sections (within 64 blocks of (10, 64, 8)) must all sort immediately
        for (int sx = -2; sx <= 2; sx++) {
            for (int sz = -2; sz <= 2; sz++) {
                long sec = TranslucentSortGovernor.packSectionPos(sx, 4, sz);
                assertFalse(governor.shouldDeferSort(sec, true, true),
                        "Near section should never be deferred");
            }
        }
        assertEquals(0, governor.pendingCount());
    }

    @Test
    void distantSectionsRespectElytraBudgetAndCoalesceStickyDirectFlag() {
        governor.beginFrame(0.0, 64.0, 0.0);
        // Fast Elytra movement (>= 1.2 blocks/frame) -> budget 2
        governor.beginFrame(2.0, 64.0, 0.0);
        assertEquals(TranslucentSortGovernor.FAST_DISTANT_BUDGET, governor.distantBudgetThisFrame());

        long[] farSections = new long[10];
        for (int i = 0; i < farSections.length; i++) {
            // x = 6 + i -> center >= 104 blocks away (> 64)
            farSections[i] = TranslucentSortGovernor.packSectionPos(6 + i, 4, 0);
        }

        int immediate = 0;
        int deferred = 0;
        for (long sec : farSections) {
            if (governor.shouldDeferSort(sec, false, true)) {
                deferred++;
            } else {
                immediate++;
            }
        }

        assertEquals(TranslucentSortGovernor.FAST_DISTANT_BUDGET, immediate);
        assertEquals(farSections.length - TranslucentSortGovernor.FAST_DISTANT_BUDGET, deferred);
        assertEquals(deferred, governor.pendingCount());

        // Coalesce again with isDirect=true on already-pending section; pendingCount must NOT grow
        long coalescedSec = farSections[farSections.length - 1];
        assertTrue(governor.shouldDeferSort(coalescedSec, true, true));
        assertEquals(deferred, governor.pendingCount());

        // Settle camera for 2 frames -> pending sorts flush nearest-first, preserving sticky isDirect
        Map<Long, Boolean> flushed = new HashMap<>();
        governor.beginFrame(2.0, 64.0, 0.0);
        governor.flushPending(flushed::put, true);
        governor.beginFrame(2.0, 64.0, 0.0);
        governor.flushPending(flushed::put, true);

        assertEquals(deferred, flushed.size());
        assertEquals(0, governor.pendingCount());
        assertEquals(Boolean.TRUE, flushed.get(coalescedSec),
                "Coalesced section must retain sticky isDirect=true");
    }

    @Test
    void distantHysteresisSuppressesSmallCameraJitterWithoutDroppingTriggers() {
        long farSec = TranslucentSortGovernor.packSectionPos(8, 4, 0); // center ~(136, 72, 8)
        governor.beginFrame(0.0, 72.0, 8.0);
        assertFalse(governor.shouldDeferSort(farSec, true, true));

        // Rapid small camera oscillation (< 1 block at 136m distance) over next 4 frames
        for (int f = 1; f <= 4; f++) {
            double jitterX = (f % 2 == 0) ? 0.4 : -0.4;
            governor.beginFrame(jitterX, 72.0, 8.0);
            assertTrue(governor.shouldDeferSort(farSec, true, true),
                    "Micro-jitter at 136m should be coalesced by hysteresis");
        }
        assertEquals(1, governor.pendingCount());

        // Wait until settled / max defer -> flushes cleanly so DirectTriggers stays balanced
        List<Long> flushed = new ArrayList<>();
        for (int f = 0; f < 3; f++) {
            governor.beginFrame(0.0, 72.0, 8.0);
            governor.flushPending((pos, direct) -> flushed.add(pos), true);
        }
        assertTrue(flushed.contains(farSec));
        assertEquals(0, governor.pendingCount());
    }

    @Test
    void largeTransverseMovementBreaksHysteresisAtDistance() {
        long farSec = TranslucentSortGovernor.packSectionPos(6, 4, 0); // center (104, 72, 8), dist ~104m
        governor.beginFrame(0.0, 72.0, 8.0);
        assertFalse(governor.shouldDeferSort(farSec, true, true));

        // Next frame moves laterally by 12 blocks (> 6% of 104m and > 6 degrees angular shift)
        governor.beginFrame(0.0, 72.0, 20.0);
        assertFalse(governor.shouldDeferSort(farSec, true, true),
                "Large transverse shift breaks hysteresis immediately when budget allows");
    }

    @Test
    void teleportFlushesAllPendingAndBypassesThrottling() {
        governor.beginFrame(0.0, 64.0, 0.0);
        governor.beginFrame(2.0, 64.0, 0.0);

        List<Long> farSections = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            long sec = TranslucentSortGovernor.packSectionPos(7 + i, 4, 0);
            farSections.add(sec);
            governor.shouldDeferSort(sec, i % 2 == 0, true);
        }
        assertTrue(governor.pendingCount() > 0);

        // Teleport 200 blocks away
        List<Long> flushed = new ArrayList<>();
        governor.beginFrame(2.0, 64.0, 200.0);
        assertTrue(governor.isTeleportThisFrame());
        int count = governor.flushPending((pos, dir) -> flushed.add(pos), true);
        assertEquals(farSections.size() - TranslucentSortGovernor.FAST_DISTANT_BUDGET, count);
        assertEquals(0, governor.pendingCount());

        // New distant sections on the teleport frame are not throttled
        long newFar = TranslucentSortGovernor.packSectionPos(0, 4, 25);
        assertFalse(governor.shouldDeferSort(newFar, true, true));
    }

    @Test
    void sectionRemovalAndClearPreventUnboundedGrowth() {
        governor.beginFrame(0.0, 64.0, 0.0);
        governor.beginFrame(2.0, 64.0, 0.0);

        long nearZero = TranslucentSortGovernor.packSectionPos(0, 4, 0);
        assertFalse(governor.shouldDeferSort(nearZero, false, true));

        long farA = TranslucentSortGovernor.packSectionPos(10, 4, 0);
        long farB = TranslucentSortGovernor.packSectionPos(11, 4, 0);
        long farC = TranslucentSortGovernor.packSectionPos(12, 4, 0);
        governor.shouldDeferSort(farA, false, true);
        governor.shouldDeferSort(farB, false, true);
        assertTrue(governor.shouldDeferSort(farC, true, true)); // queued in pending
        assertEquals(1, governor.pendingCount());

        governor.onSectionRemoved(12, 4, 0);
        assertEquals(0, governor.pendingCount());

        governor.onSectionRemoved(0, 4, 0);
        governor.clear();
        assertEquals(0, governor.pendingCount());
        assertEquals(0, governor.trackedSectionCount());
    }

    @Test
    void disabledGovernorFlushesAndAllowsAllSorts() {
        governor.beginFrame(0.0, 64.0, 0.0);
        governor.beginFrame(2.0, 64.0, 0.0);
        long sec1 = TranslucentSortGovernor.packSectionPos(8, 4, 0);
        long sec2 = TranslucentSortGovernor.packSectionPos(9, 4, 0);
        long sec3 = TranslucentSortGovernor.packSectionPos(10, 4, 0);
        governor.shouldDeferSort(sec1, false, true);
        governor.shouldDeferSort(sec2, false, true);
        assertTrue(governor.shouldDeferSort(sec3, true, true));

        List<Long> flushed = new ArrayList<>();
        governor.flushPending((pos, dir) -> flushed.add(pos), false);
        assertEquals(1, flushed.size());
        assertEquals(0, governor.pendingCount());
        assertFalse(governor.shouldDeferSort(sec3, true, false));
    }

    @Test
    void adversarialContinuousElytraTurningCoalescesHundredsOfSectionsWithZeroStall() {
        List<Long> executed = new ArrayList<>();
        double cx = 0.0;
        double cz = 0.0;
        governor.beginFrame(cx, 64.0, cz);

        // Simulate 40 high-speed curving Elytra frames triggering 64 distant sections each frame
        for (int f = 0; f < 40; f++) {
            cx += 1.6;
            cz += 0.6 * Math.sin(f * 0.3);
            governor.beginFrame(cx, 64.0, cz);
            executed.clear();
            governor.flushPending((pos, direct) -> executed.add(pos), true);

            for (int i = 0; i < 64; i++) {
                long sec = TranslucentSortGovernor.packSectionPos(6 + (i % 8), 4 + (i / 8), 6);
                if (!governor.shouldDeferSort(sec, true, true)) {
                    executed.add(sec);
                }
            }
            assertTrue(executed.size() <= TranslucentSortGovernor.FAST_DISTANT_BUDGET + 2,
                    "Frame " + f + " exceeded distant sort throttle bound: " + executed.size());
        }

        // Total pending is bounded by unique distant sections (<= 64), never unbounded duplicate growth
        assertTrue(governor.pendingCount() <= 64);

        // Camera stops for 10 frames: every coalesced trigger drains completely
        for (int f = 0; f < 10; f++) {
            governor.beginFrame(cx, 64.0, cz);
            governor.flushPending((pos, direct) -> {}, true);
        }
        assertEquals(0, governor.pendingCount());
    }
}
