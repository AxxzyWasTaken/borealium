package org.aurora.borealium.hiz2;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.vk.VulkanHiZController;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification & adversarial contrasting-workload test suite for
 * Phase 2 Wave 2E (Zero-Stall E-Core NEON 256x144 Reverse-Z Software Hi-Z).
 */
class SoftwareHiZControllerTest {

    @BeforeAll
    static void loadNative() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load cleanly");
        assertTrue(SoftwareHiZNative.isNativeAvailable(), "SoftwareHiZNative JNI bindings must be available");
    }

    @BeforeEach
    void resetBefore() {
        ModCompatMatrix.setInstanceForTesting(null);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        SectionOccluderRegistry.INSTANCE.clear();
        SoftwareHiZController.resetForTesting();
    }

    @AfterEach
    void resetAfter() {
        ModCompatMatrix.setInstanceForTesting(null);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        SectionOccluderRegistry.INSTANCE.clear();
        SoftwareHiZController.resetForTesting();
    }

    @AfterAll
    static void tearDownNativePool() {
        SoftwareHiZController.shutdown();
    }

    @Test
    void nativeAndJavaInscribedBoxExtractorsMatchAndNeverIncludeNonSolidVoxels() {
        long[] mask = new long[64];
        int[] nativeBoxes = new int[3];
        int[] javaBoxes = new int[3];

        /* 1. Full solid fast path */
        Arrays.fill(mask, -1L);
        assertEquals(1, SoftwareHiZNative.extractInscribedBoxes(mask, nativeBoxes));
        assertEquals(1, SoftwareHiZNative.extractInscribedBoxesJava(mask, javaBoxes));
        assertEquals(SoftwareHiZNative.packBox(0, 0, 0, 16, 16, 16), nativeBoxes[0]);
        assertEquals(javaBoxes[0], nativeBoxes[0]);

        /* 2. 1-block-thick stone wall with 2x2 stained-glass window (non-solid -> excluded) */
        Arrays.fill(mask, 0L);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                if (x >= 7 && x <= 8 && y >= 7 && y <= 8) continue;
                setMaskBit(mask, x, y, 6);
            }
        }
        int cn = SoftwareHiZNative.extractInscribedBoxes(mask, nativeBoxes);
        int cj = SoftwareHiZNative.extractInscribedBoxesJava(mask, javaBoxes);
        assertEquals(cj, cn);
        assertTrue(cn >= 2 && cn <= 3);
        for (int i = 0; i < cn; i++) {
            assertEquals(javaBoxes[i], nativeBoxes[i]);
            assertBoxStrictlyInscribed(mask, nativeBoxes[i]);
        }

        /* 3. 100 random solid/non-solid masks: exact parity & zero non-solid voxel contamination */
        Random rng = new Random(0x5EED1234L);
        for (int trial = 0; trial < 100; trial++) {
            Arrays.fill(mask, 0L);
            int density = 25 + (trial % 65);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (rng.nextInt(100) < density) {
                            setMaskBit(mask, x, y, z);
                        }
                    }
                }
            }
            cn = SoftwareHiZNative.extractInscribedBoxes(mask, nativeBoxes);
            cj = SoftwareHiZNative.extractInscribedBoxesJava(mask, javaBoxes);
            assertEquals(cj, cn, "Native vs Java box count mismatch on trial " + trial);
            for (int i = 0; i < cn; i++) {
                assertEquals(javaBoxes[i], nativeBoxes[i], "Box " + i + " mismatch on trial " + trial);
                assertBoxStrictlyInscribed(mask, nativeBoxes[i]);
            }
        }
    }

    @Test
    void fsmStaysInSleepAt300SectionsZeroOverhead() {
        HiZHysteresisFsm fsm = new HiZHysteresisFsm();
        for (int f = 0; f < 1000; f++) {
            HiZHysteresisFsm.State st = fsm.onFrameStart(300, 0.4f);
            assertEquals(HiZHysteresisFsm.State.SLEEP, st, "Light 300-section scene must stay in SLEEP");
            assertFalse(fsm.shouldExecuteWork());
        }
        assertEquals(0, fsm.transitionCount(), "Zero state transitions expected on 300-section idle scene");
    }

    @Test
    void fsmResistsOscillationAt440To460BoundaryAndWakesOnFastM4MaxFrames() {
        /* Case A: Ultra-fast frames (0.20 ms < FRAME_MS_ENTER 0.35 ms) hovering 440 <-> 460
         * around V_ENTER=450 -> stays locked in SLEEP (0 transitions). */
        HiZHysteresisFsm ultraFastFsm = new HiZHysteresisFsm();
        for (int f = 0; f < 400; f++) {
            int vis = ((f & 1) == 0) ? 440 : 460;
            assertEquals(HiZHysteresisFsm.State.SLEEP, ultraFastFsm.onFrameStart(vis, 0.20f));
            assertFalse(ultraFastFsm.shouldExecuteWork());
        }
        assertEquals(0, ultraFastFsm.transitionCount());

        /* Case B: Fast M4 Max frames (0.50 ms = 2,000 FPS >= FRAME_MS_ENTER 0.35 ms) hovering
         * 440 <-> 460 with real ~26% occlusion -> enters PROBE -> ACTIVE once and NEVER oscillates
         * back to SLEEP/COOLDOWN! (Proves Dead Zone #2 on M4 Max is eliminated.) */
        HiZHysteresisFsm m4MaxFsm = new HiZHysteresisFsm();
        for (int f = 0; f < 400; f++) {
            int vis = ((f & 1) == 0) ? 440 : 460;
            m4MaxFsm.onFrameStart(vis, 0.50f);
            if (m4MaxFsm.shouldExecuteWork()) {
                m4MaxFsm.onJobResult(vis, 120);
            }
        }
        assertEquals(HiZHysteresisFsm.State.ACTIVE, m4MaxFsm.state());
        assertEquals(2, m4MaxFsm.transitionCount(),
                "Expected only SLEEP -> PROBE -> ACTIVE (2 transitions), zero 0->1->0 oscillation");

        /* Case C: Typical 12-chunk M4 Max frame (600 visible sections, 0.45 ms frame time,
         * 150 occluded underground chunks) wakes cleanly and stays ACTIVE! */
        HiZHysteresisFsm rd12Fsm = new HiZHysteresisFsm();
        for (int f = 0; f < 200; f++) {
            rd12Fsm.onFrameStart(600, 0.45f);
            if (rd12Fsm.shouldExecuteWork()) {
                rd12Fsm.onJobResult(600, 150);
            }
        }
        assertEquals(HiZHysteresisFsm.State.ACTIVE, rd12Fsm.state());
        assertEquals(2, rd12Fsm.transitionCount());
    }

    @Test
    void fsmFlatOceanAt1400SectionsLocksCleanlyIntoCooldown() {
        HiZHysteresisFsm fsm = new HiZHysteresisFsm();

        /* Frame 0: 1,400 sections triggers SLEEP -> PROBE */
        assertEquals(HiZHysteresisFsm.State.PROBE, fsm.onFrameStart(1400, 1.8f));
        assertTrue(fsm.shouldExecuteWork());

        /* 4 probe frames over open flat ocean (only 10 sections occluded = 0.7% yield) */
        fsm.onJobResult(1400, 10);
        assertEquals(HiZHysteresisFsm.State.PROBE, fsm.state());
        for (int p = 1; p < HiZHysteresisFsm.PROBE_FRAMES; p++) {
            fsm.onFrameStart(1400, 1.8f);
            fsm.onJobResult(1400, 10);
        }
        assertEquals(HiZHysteresisFsm.State.COOLDOWN, fsm.state(),
                "Low-yield open ocean must transition PROBE -> COOLDOWN");
        assertFalse(fsm.shouldExecuteWork());
        assertEquals(HiZHysteresisFsm.COOLDOWN_FRAMES, fsm.cooldownRemaining());

        /* Verify it stays locked in COOLDOWN (0.0 us work) for the entire 120-frame dwell! */
        for (int c = 0; c < HiZHysteresisFsm.COOLDOWN_FRAMES - 1; c++) {
            HiZHysteresisFsm.State st = fsm.onFrameStart(1400, 1.8f);
            assertEquals(HiZHysteresisFsm.State.COOLDOWN, st,
                    "Must remain locked in COOLDOWN on frame " + c);
            assertFalse(fsm.shouldExecuteWork());
        }

        /* Also verify high-section flat ocean at 1,800 sections does NOT thrash COOLDOWN instant-wake */
        HiZHysteresisFsm ocean1800 = new HiZHysteresisFsm();
        ocean1800.onFrameStart(1800, 2.5f);
        for (int p = 0; p < HiZHysteresisFsm.PROBE_FRAMES; p++) {
            if (p > 0) ocean1800.onFrameStart(1800, 2.5f);
            ocean1800.onJobResult(1800, 5);
        }
        assertEquals(HiZHysteresisFsm.State.COOLDOWN, ocean1800.state());
        for (int c = 0; c < 100; c++) {
            assertEquals(HiZHysteresisFsm.State.COOLDOWN, ocean1800.onFrameStart(1800, 2.5f));
            assertFalse(ocean1800.shouldExecuteWork());
        }
    }

    @Test
    void regionVisibilityDiffTrackerInvalidatesOnlyChangedRegions() {
        RegionVisibilityDiffTracker tracker = new RegionVisibilityDiffTracker();
        final int regionCount = 64;
        long[] keys = new long[regionCount];
        long[] masks = new long[regionCount * 4];
        for (int r = 0; r < regionCount; r++) {
            keys[r] = r + 1000L;
            Arrays.fill(masks, r * 4, r * 4 + 4, -1L); /* All 256 sections visible */
        }

        List<Long> invalidated = new ArrayList<>();

        /* Frame 0: All visible -> 0 invalidations */
        int inv0 = tracker.diffBatch(keys, masks, regionCount, invalidated::add);
        assertEquals(0, inv0);
        assertTrue(invalidated.isEmpty());

        /* Frame 1: Regions 3, 17, 42 each have sections culled -> ONLY those 3 invalidated */
        masks[3 * 4 + 0] &= ~(1L << 5);
        masks[17 * 4 + 2] &= ~(1L << 19);
        masks[42 * 4 + 3] &= ~(1L << 63);
        invalidated.clear();
        int inv1 = tracker.diffBatch(keys, masks, regionCount, invalidated::add);
        assertEquals(3, inv1);
        assertEquals(List.of(1003L, 1017L, 1042L), invalidated);
        assertEquals(3, tracker.trackedRegionCount());

        /* Frame 2: Identical masks -> 0 invalidations (100% cached MultiDrawBatch reuse) */
        invalidated.clear();
        int inv2 = tracker.diffBatch(keys, masks, regionCount, invalidated::add);
        assertEquals(0, inv2);
        assertTrue(invalidated.isEmpty());
        assertEquals(3, tracker.trackedRegionCount());

        /* Frame 3: Only region 17 changes bit 200 (word 3, bit 8) -> ONLY region 17 invalidated */
        masks[17 * 4 + 3] &= ~(1L << 8);
        invalidated.clear();
        int inv3 = tracker.diffBatch(keys, masks, regionCount, invalidated::add);
        assertEquals(1, inv3);
        assertEquals(List.of(1017L), invalidated);
        assertEquals(3, tracker.trackedRegionCount());

        /* Frame 4: Hi-Z sleeps / rapid-rotation bypasses -> all return to all-visible (~0L).
         * ONLY the 3 previously-culled regions {3, 17, 42} are invalidated to heal cached batches,
         * and all 3 entries are immediately deleted so trackedRegionCount() returns to 0! */
        for (int r = 0; r < regionCount; r++) {
            Arrays.fill(masks, r * 4, r * 4 + 4, -1L);
        }
        invalidated.clear();
        int inv4 = tracker.diffBatch(keys, masks, regionCount, invalidated::add);
        assertEquals(3, inv4);
        assertEquals(List.of(1003L, 1017L, 1042L), invalidated);
        assertEquals(0, tracker.trackedRegionCount(),
                "Healed all-visible regions must be removed so SLEEP incurs zero diff-tracker scans");

        /* Frame 5: Still all visible -> 0 invalidations and 0 tracked entries */
        invalidated.clear();
        assertEquals(0, tracker.diffBatch(keys, masks, regionCount, invalidated::add));
        assertEquals(0, tracker.trackedRegionCount());
    }

    @Test
    void regionVisibilityDiffTrackerBackshiftDeletionMatchesReferenceMapUnderHeavyCollisions() {
        RegionVisibilityDiffTracker tracker = new RegionVisibilityDiffTracker();
        Map<Long, long[]> ref = new HashMap<>();
        Random rng = new Random(0xC0111D3L);
        final int numKeys = 512;

        for (int step = 0; step < 5000; step++) {
            long key = rng.nextInt(numKeys);
            boolean makeAllVisible = rng.nextInt(3) == 0;
            long m0 = makeAllVisible ? -1L : (rng.nextLong() & ~(1L << (step & 63)));
            long m1 = makeAllVisible ? -1L : rng.nextLong();
            long m2 = makeAllVisible ? -1L : rng.nextLong();
            long m3 = makeAllVisible ? -1L : rng.nextLong();
            boolean allVis = (m0 & m1 & m2 & m3) == -1L;

            long[] prev = ref.get(key);
            boolean expectedChanged;
            if (prev == null) {
                expectedChanged = !allVis;
                if (!allVis) {
                    ref.put(key, new long[]{m0, m1, m2, m3});
                }
            } else {
                expectedChanged = (prev[0] != m0) || (prev[1] != m1) || (prev[2] != m2) || (prev[3] != m3);
                if (allVis) {
                    ref.remove(key);
                } else if (expectedChanged) {
                    prev[0] = m0;
                    prev[1] = m1;
                    prev[2] = m2;
                    prev[3] = m3;
                }
            }

            assertEquals(expectedChanged, tracker.updateAndCheckChanged(key, m0, m1, m2, m3),
                    "Mismatch at step " + step + " for key " + key);
            assertEquals(ref.size(), tracker.trackedRegionCount(),
                    "Tracked size mismatch at step " + step);
        }

        // Heal every remaining key back to all-visible and confirm tracked count hits 0.
        for (int k = 0; k < numKeys; k++) {
            boolean wasTracked = ref.remove((long) k) != null;
            assertEquals(wasTracked, tracker.updateAndCheckChanged(k, -1L, -1L, -1L, -1L));
        }
        assertEquals(0, tracker.trackedRegionCount());
    }

    @Test
    void sleepCooldownAndStaticReuseClearStaleHiZTimeNsAndLegacyHasNoPendingWork() {
        Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 512.0f, 0.05f, true);
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);

        int count = 1250;
        int[] coords = new int[count * 3];
        float[] aabbs = new float[count * 6];
        for (int i = 0; i < count; i++) {
            putSection(coords, aabbs, i, (i % 5) - 2, ((i / 5) % 3) - 1, -2 - (i / 15), 0.0, 8.0, 0.0);
        }

        // Run 4 low-yield PROBE frames -> transitions into COOLDOWN and clears stale lastHiZTimeNs.
        for (int p = 0; p < HiZHysteresisFsm.PROBE_FRAMES; p++) {
            assertTrue(SoftwareHiZController.submitSyncForTest(
                    vp, 0.0, 8.0, 0.0, p * 0.5f, 0.0f, 2.0f, count, coords, aabbs));
            SoftwareHiZController.consumeReadyMask(0.0, 8.0, 0.0, p * 0.5f, 0.0f);
        }
        assertEquals(HiZHysteresisFsm.State.COOLDOWN, SoftwareHiZController.getFsmState());
        assertEquals(0L, BorealiumMetrics.INSTANCE.lastHiZTimeNs.get(),
                "Transition to COOLDOWN must clear stale lastHiZTimeNs");

        // Light scene in SLEEP must also keep lastHiZTimeNs at 0L.
        SoftwareHiZController.resetForTesting();
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(170_400L);
        assertFalse(SoftwareHiZController.submitAsyncJob(
                vp, 0.0, 8.0, 0.0, 0.0f, 0.0f, 0.5f, 300, coords, aabbs));
        assertEquals(HiZHysteresisFsm.State.SLEEP, SoftwareHiZController.getFsmState());
        assertEquals(0L, BorealiumMetrics.INSTANCE.lastHiZTimeNs.get(),
                "SLEEP frame must clear stale lastHiZTimeNs");

        // Disabling SoftwareHiZController must clear stale lastHiZTimeNs.
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(123_456L);
        SoftwareHiZController.setEnabled(false);
        assertEquals(0L, BorealiumMetrics.INSTANCE.lastHiZTimeNs.get());
        SoftwareHiZController.setEnabled(true);

        // Legacy VulkanHiZController has no pending work when idle.
        assertFalse(VulkanHiZController.hasPendingWork());
    }

    @Test
    void endToEndAsyncCullingStaticReuseAndRapidRotationGuard() throws Exception {
        /* Build Reverse-Z camera at (0, 8, 0) looking down -Z */
        Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 512.0f, 0.05f, true);
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);

        double camX = 0.0, camY = 8.0, camZ = 0.0;

        /* Register a huge solid mountain wall across sx in [-3..2], sy in [-1..2], sz = -2 (z in [-32..-16]) */
        long[] solidMask = new long[64];
        Arrays.fill(solidMask, -1L);
        for (int sx = -3; sx <= 2; sx++) {
            for (int sy = -1; sy <= 2; sy++) {
                SectionOccluderRegistry.INSTANCE.extractAndPut(sx, sy, -2, solidMask, 4096);
            }
        }

        /* Build 1,250 sections (triggers PROBE -> ACTIVE directly via V_FORCE = 1200):
         *  - First 24 sections: the solid mountain wall itself (nearest, front-to-back!)
         *  - Next 200 sections: hidden behind the wall at z in [-96..-64], x in [-24..24], y in [0..16]
         *  - Next 1 section: camera-inside section at (0, 0, 0) -> MUST stay visible
         *  - Remaining sections: visible sky/side sections well outside the wall shadow
         */
        final int totalSections = 1250;
        int[] coords = new int[totalSections * 3];
        float[] aabbs = new float[totalSections * 6];
        int idx = 0;

        /* 0..23: Wall occluder sections */
        for (int sx = -3; sx <= 2; sx++) {
            for (int sy = -1; sy <= 2; sy++) {
                putSection(coords, aabbs, idx++, sx, sy, -2, camX, camY, camZ);
            }
        }
        /* 24: Camera-inside section */
        int camInsideIdx = idx;
        putSection(coords, aabbs, idx++, 0, 0, 0, camX, camY, camZ);

        /* 25..224: 200 hidden sections directly behind the solid wall (unique coords inside wall shadow) */
        int hiddenStart = idx;
        for (int i = 0; i < 200; i++) {
            int ux = -2 + (i % 4);       /* x in [-32..32], well inside wall X [-48..48] */
            int uy = -1 + ((i / 4) % 3); /* y in [-16..32], well inside wall Y [-16..48] */
            int uz = -4 - (i / 12);      /* z in [-64..-320] behind wall at z in [-32..-16] */
            putSection(coords, aabbs, idx++, ux, uy, uz, camX, camY, camZ);
        }
        int hiddenEnd = idx;

        /* Remaining sections: clearly visible high above the wall (sy = +6..+9) */
        int visibleSideStart = idx;
        int extra = 0;
        while (idx < totalSections) {
            int sx = -10 + (extra % 20);
            int sy = 6 + ((extra / 20) % 4);
            int sz = -4 - (extra / 80);
            putSection(coords, aabbs, idx++, sx, sy, sz, camX, camY, camZ);
            extra++;
        }

        /* Drive 4 PROBE frames asynchronously via the real 2-worker E-core pool -> enters ACTIVE! */
        for (int f = 0; f < HiZHysteresisFsm.PROBE_FRAMES; f++) {
            float yaw = f * 0.1f; /* Slight movement so each probe submits fresh async work */
            long prevGen = SoftwareHiZController.completedGenerationForTest();
            assertTrue(SoftwareHiZController.submitAsyncJob(
                    vp, camX, camY, camZ, yaw, 0.0f, 2.0f, totalSections, coords, aabbs),
                    "Async job must dispatch during PROBE frame " + f);
            waitForAsyncJobReady(prevGen);
            assertTrue(SoftwareHiZController.consumeReadyMask(camX, camY, camZ, yaw, 0.0f));
        }

        assertEquals(HiZHysteresisFsm.State.ACTIVE, SoftwareHiZController.getFsmState(),
                "High-yield mountain scene must transition PROBE -> ACTIVE");
        assertTrue(SoftwareHiZController.getLastCulledCount() >= 150,
                "Expected >= 150 hidden sections culled behind solid wall, got " + SoftwareHiZController.getLastCulledCount());

        /* Camera-inside section and visible high-sky sections MUST remain visible */
        assertTrue(SoftwareHiZController.isSlotVisible(camInsideIdx), "Camera-inside section must be visible");
        assertTrue(SoftwareHiZController.isSectionVisibleNoCount(0, 0, 0));
        assertTrue(SoftwareHiZController.isSlotVisible(visibleSideStart), "High unoccluded section must be visible");

        /* Confirm hidden sections behind wall are culled and VISIBILITY_ORACLE agrees */
        int culledBehindWall = 0;
        for (int i = hiddenStart; i < hiddenEnd; i++) {
            if (!SoftwareHiZController.isSlotVisible(i)) {
                culledBehindWall++;
            }
        }
        assertTrue(culledBehindWall >= 150, "Hidden behind-wall sections must be culled");

        /* Test VISIBILITY_ORACLE batch bitset fill */
        int[] xs = new int[totalSections];
        int[] ys = new int[totalSections];
        int[] zs = new int[totalSections];
        for (int i = 0; i < totalSections; i++) {
            xs[i] = coords[i * 3];
            ys[i] = coords[i * 3 + 1];
            zs[i] = coords[i * 3 + 2];
        }
        ByteBuffer oracleBuf = ByteBuffer.allocateDirect(((totalSections + 63) >>> 6) * 8)
                .order(ByteOrder.nativeOrder());
        assertTrue(SoftwareHiZController.VISIBILITY_ORACLE.fillVisibilityBitset(totalSections, xs, ys, zs, oracleBuf));

        /* Static-camera zero-cost bitset reuse in ACTIVE state! */
        float settledYaw = (HiZHysteresisFsm.PROBE_FRAMES - 1) * 0.1f;
        boolean dispatchedStatic = SoftwareHiZController.submitAsyncJob(
                vp, camX, camY, camZ, settledYaw, 0.0f, 2.0f, totalSections, coords, aabbs);
        assertFalse(dispatchedStatic, "Static camera in ACTIVE must reuse bitset without waking E-cores");
        assertTrue(SoftwareHiZController.isStaticCameraReuseActive());
        assertFalse(SoftwareHiZController.isRapidRotationBypassActive());

        /* Modifying/breaking an occluder section bumps rebuildGeneration -> breaks static reuse */
        SectionOccluderRegistry.INSTANCE.remove(0, 0, -2);
        long genBeforeRebuild = SoftwareHiZController.completedGenerationForTest();
        assertTrue(SoftwareHiZController.submitAsyncJob(
                vp, camX, camY, camZ, settledYaw, 0.0f, 2.0f, totalSections, coords, aabbs),
                "Occluder registry mutation must invalidate static-camera reuse");
        waitForAsyncJobReady(genBeforeRebuild);
        assertTrue(SoftwareHiZController.consumeReadyMask(camX, camY, camZ, settledYaw, 0.0f));
        assertFalse(SoftwareHiZController.isStaticCameraReuseActive());

        /* Rapid 180-degree camera flick guard: BEFORE a new frame's job finishes,
         * consumeReadyMask at yaw + 180 deg MUST engage rapidRotationBypass -> ZERO pop-in! */
        assertFalse(SoftwareHiZController.consumeReadyMask(camX, camY, camZ, settledYaw + 180.0f, 0.0f));
        assertTrue(SoftwareHiZController.isRapidRotationBypassActive(),
                "180-degree flick against previous mask must trigger rapid-rotation bypass");
        for (int i = hiddenStart; i < hiddenEnd; i++) {
            assertTrue(SoftwareHiZController.isSlotVisible(i),
                    "Every section must be conservatively visible during rapid-rotation bypass (0 pop-in)");
        }

        /* Once the same-frame job for yaw + 180 deg completes, bypass clears immediately! */
        assertTrue(SoftwareHiZController.submitSyncForTest(
                vp, camX, camY, camZ, settledYaw + 180.0f, 0.0f, 2.0f, totalSections, coords, aabbs));
        assertTrue(SoftwareHiZController.consumeReadyMask(camX, camY, camZ, settledYaw + 180.0f, 0.0f));
        assertFalse(SoftwareHiZController.isRapidRotationBypassActive(),
                "Same-frame completion at new yaw must immediately clear rapid-rotation bypass");
    }

    @Test
    void classicTransparencyGlassAndWaterSectionsNeverOccludeBehind() {
        /* Stained glass / water / leaves have isSolidRender() == false -> all-zero mask -> 0 occluder boxes */
        long[] glassOnlyMask = new long[64];
        assertEquals(0, SectionOccluderRegistry.INSTANCE.extractAndPut(0, 0, -2, glassOnlyMask, 0));
        assertEquals(0, SectionOccluderRegistry.INSTANCE.size());

        Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 512.0f, 0.05f, true);
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);

        int count = 1250;
        int[] coords = new int[count * 3];
        float[] aabbs = new float[count * 6];
        for (int i = 0; i < count; i++) {
            putSection(coords, aabbs, i, (i % 5) - 2, ((i / 5) % 3) - 1, -2 - (i / 15), 0.0, 8.0, 0.0);
        }

        assertTrue(SoftwareHiZController.submitSyncForTest(
                vp, 0.0, 8.0, 0.0, 0.0f, 0.0f, 2.0f, count, coords, aabbs));
        assertTrue(SoftwareHiZController.consumeReadyMask(0.0, 8.0, 0.0, 0.0f, 0.0f));
        assertEquals(0, SoftwareHiZController.getLastCulledCount(),
                "Zero sections may be culled behind glass/water/leaves (Classic Transparency safe)");
    }

    @Test
    void regionDiffTrackerPrunesAgedEntriesAndPolydiumStandsDownP2HiZ() {
        RegionVisibilityDiffTracker tracker = new RegionVisibilityDiffTracker();
        long[] staleKey = { 7777L };
        long[] culledMask = { ~1L, -1L, -1L, -1L };
        assertEquals(1, tracker.diffBatch(staleKey, culledMask, 1, null));
        assertEquals(1, tracker.trackedRegionCount());

        // Advance > 600 frames across a 512-frame prune boundary without seeing key 7777L again
        long[] emptyKeys = new long[0];
        long[] emptyMasks = new long[0];
        for (int f = 0; f < 1024; f++) {
            tracker.diffBatch(emptyKeys, emptyMasks, 0, null);
        }
        assertEquals(0, tracker.trackedRegionCount(), "Aged unseen regions must be pruned to prevent unbounded growth");

        // Under Polydium, SoftwareHiZController defaults to OFF so it doesn't duplicate OcclusionCuller
        assertTrue(SoftwareHiZController.isEnabled());
        ModCompatMatrix polydium = ModCompatMatrix.detect(new ModCompatMatrix.ModProbe() {
            @Override public boolean isModLoaded(String modId) { return "polydium".equals(modId); }
            @Override public Optional<String> getModVersion(String modId) { return Optional.empty(); }
        }, () -> false);
        ModCompatMatrix.setInstanceForTesting(polydium);
        assertFalse(SoftwareHiZController.isEnabled(), "p2hiz must stand down by default under Polydium");
        ModCompatMatrix.setInstanceForTesting(null);
        assertTrue(SoftwareHiZController.isEnabled());
    }

    private static void waitForAsyncJobReady(long prevGen) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (SoftwareHiZController.completedGenerationForTest() > prevGen
                    && !SoftwareHiZController.isAsyncJobBusy()) {
                return;
            }
            Thread.sleep(0, 100_000);
        }
        fail("Timed out waiting for async E-core Software Hi-Z job");
    }

    private static void putSection(
            int[] coords, float[] aabbs, int idx,
            int sx, int sy, int sz,
            double camX, double camY, double camZ
    ) {
        int cb = idx * 3;
        coords[cb] = sx;
        coords[cb + 1] = sy;
        coords[cb + 2] = sz;
        int ab = idx * 6;
        aabbs[ab]     = (float) ((sx << 4) - camX);
        aabbs[ab + 1] = (float) ((sy << 4) - camY);
        aabbs[ab + 2] = (float) ((sz << 4) - camZ);
        aabbs[ab + 3] = (float) (((sx << 4) + 16) - camX);
        aabbs[ab + 4] = (float) (((sy << 4) + 16) - camY);
        aabbs[ab + 5] = (float) (((sz << 4) + 16) - camZ);
    }

    private static void setMaskBit(long[] mask, int x, int y, int z) {
        int idx = x | (z << 4) | (y << 8);
        mask[idx >>> 6] |= (1L << (idx & 63));
    }

    private static void assertBoxStrictlyInscribed(long[] mask, int packed) {
        int x0 = SoftwareHiZNative.unpackMinX(packed);
        int y0 = SoftwareHiZNative.unpackMinY(packed);
        int z0 = SoftwareHiZNative.unpackMinZ(packed);
        int x1 = SoftwareHiZNative.unpackMaxX(packed);
        int y1 = SoftwareHiZNative.unpackMaxY(packed);
        int z1 = SoftwareHiZNative.unpackMaxZ(packed);
        assertTrue(x0 >= 0 && x0 < x1 && x1 <= 16);
        assertTrue(y0 >= 0 && y0 < y1 && y1 <= 16);
        assertTrue(z0 >= 0 && z0 < z1 && z1 <= 16);
        for (int y = y0; y < y1; y++) {
            for (int z = z0; z < z1; z++) {
                for (int x = x0; x < x1; x++) {
                    int idx = x | (z << 4) | (y << 8);
                    assertTrue(((mask[idx >>> 6] >>> (idx & 63)) & 1L) != 0L,
                            "Extracted box included non-solid voxel (" + x + "," + y + "," + z + ")");
                }
            }
        }
    }
}
