package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class StaticOcclusionCaptureSkipTest {
    private static final Object WORLD_A = new Object();
    private static final Object WORLD_B = new Object();

    @BeforeEach
    @AfterEach
    void reset() {
        VulkanFastPathConfig.resetDefaults();
        StaticOcclusionCaptureSkip.resetForTesting();
        PolydiumOcclusionDepthProbe.resetForTesting();
    }

    private static float[] matrix(float m00, float m11) {
        return new float[] {
                m00, 0f, 0f, 0f,
                0f, m11, 0f, 0f,
                0f, 0f, -1f, -1f,
                0f, 0f, -0.1f, 0f
        };
    }

    @Test
    void skipsRedundantStaticCapturesOnceCompletedPyramidExistsAndHonorsSafetyRefresh() {
        float[] mat = matrix(1.2f, 1.8f);

        // Frame 1: no prior capture -> MUST allow capture
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 10.5, 64.0, -22.25, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(0L));
        StaticOcclusionCaptureSkip.onCaptureDispatched(0L);

        // Frame 2: capture dispatched, GPU readback not yet completed (latestVersion still 0) -> fail-closed allow
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 10.5, 64.0, -22.25, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(0L),
                "Must not skip until dispatched capture completes and bumps latestVersion");

        // Frame 3..512: readback completed (latestVersion = 1 > preCaptureVersion = 0), static camera & meshes -> SKIP!
        for (int frame = 2; frame < StaticOcclusionCaptureSkip.SAFETY_REFRESH_FRAMES; frame++) {
            StaticOcclusionCaptureSkip.onDescribeFrame(mat, 10.5, 64.0, -22.25, 1L, 1L, 1L, WORLD_A);
            assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(1L),
                    "Static frame " + frame + " should skip redundant GPU capture");
        }
        assertEquals(StaticOcclusionCaptureSkip.SAFETY_REFRESH_FRAMES - 2,
                StaticOcclusionCaptureSkip.capturesSkipped());

        // Frame 512: hits SAFETY_REFRESH_FRAMES -> forces periodic safety refresh
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 10.5, 64.0, -22.25, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L),
                "Periodic safety refresh must trigger at SAFETY_REFRESH_FRAMES");
        StaticOcclusionCaptureSkip.onCaptureDispatched(1L);

        // Until refresh completes (latestVersion == 1 <= preCaptureVersion == 1), allow; once version == 2, skip again
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 10.5, 64.0, -22.25, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L));
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 10.5, 64.0, -22.25, 1L, 1L, 1L, WORLD_A);
        assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(2L));
    }

    @Test
    void cameraMoveRotationFovBlockChangeWorldSwitchAndRequestImmediatelyInvalidateSkip() {
        float[] baseMat = matrix(1.2f, 1.8f);
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(0L));
        StaticOcclusionCaptureSkip.onCaptureDispatched(0L);

        // Baseline static frame skips cleanly once version == 1
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(1L));

        // 1. Camera translation (even 1 ULP) invalidates immediately
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, Math.nextUp(10.0), 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "X move must allow capture");

        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.01, -20.0, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "Y move must allow capture");

        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -19.99, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "Z move must allow capture");

        // 2. Yaw / pitch / FOV matrix change invalidates immediately
        float[] rotatedMat = matrix(1.201f, 1.8f);
        StaticOcclusionCaptureSkip.onDescribeFrame(rotatedMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "Matrix/rotation/FOV change must allow capture");

        // 3. Block break/place -> batchEpoch / spriteEpoch / cullEpoch change invalidates immediately
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 6L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "batchEpoch change must allow capture");

        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 8L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "spriteEpoch change must allow capture");

        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 4L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "cullEpoch change must allow capture");

        // 4. World switch (same coordinates, different world object) invalidates immediately
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_B);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "World switch must allow capture");

        // 5. Polydium requestCapture() (occluder carved) invalidates until a capture runs
        StaticOcclusionCaptureSkip.onCaptureRequested();
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L), "requestCapture must allow capture");
        StaticOcclusionCaptureSkip.onCaptureDispatched(1L);

        // Once the requested capture completes (version 2), static frames skip again
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(2L));

        // 6. Same-aspect viewport resize invalidates immediately even when matrix is bitwise identical
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A, 1280, 720);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(2L), "Viewport size change must allow capture");
        StaticOcclusionCaptureSkip.onCaptureDispatched(2L);
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A, 1280, 720);
        assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(3L));
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A, 2560, 1440);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(3L), "Same-aspect viewport resize must allow capture");

        // 7. OcclusionDepth.reset() invalidates immediately
        StaticOcclusionCaptureSkip.onReset();
        StaticOcclusionCaptureSkip.onDescribeFrame(baseMat, 10.0, 64.0, -20.0, 5L, 7L, 3L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(3L), "reset() must allow fresh capture");
    }

    @Test
    void respectsRuntimeToggleAndFailsClosedOnNonFinitePose() {
        float[] mat = matrix(1.0f, 1.0f);
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 0.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A);
        StaticOcclusionCaptureSkip.onCaptureDispatched(0L);

        // Disabled via runtime flag (A/B off) -> always allows capture
        VulkanFastPathConfig.skipStaticOcclusionCapture = false;
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 0.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L));

        // Re-enabled -> skips again
        VulkanFastPathConfig.skipStaticOcclusionCapture = true;
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, 0.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A);
        assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(1L));

        // Non-finite coordinate or matrix element -> fails closed (allows capture)
        StaticOcclusionCaptureSkip.onDescribeFrame(mat, Double.NaN, 70.0, 0.0, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L));

        float[] badMat = matrix(Float.POSITIVE_INFINITY, 1.0f);
        StaticOcclusionCaptureSkip.onDescribeFrame(badMat, 0.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L));
    }

    @Test
    void waitsForDispatchedSequenceAndInvalidatesOnSameAspectViewportResize() {
        float[] matA = matrix(1.0f, 0.0f);
        float[] matB = matrix(1.0f, 0.5f);

        // Pose A dispatched as sequence 1 while latestVersion == 0
        StaticOcclusionCaptureSkip.onDescribeFrame(matA, 0.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A, 1920, 1080);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(0L, 0L));
        StaticOcclusionCaptureSkip.onCaptureDispatched(0L, 1L);

        // Next frame moves to pose B before pose A completes -> dispatches sequence 2
        StaticOcclusionCaptureSkip.onDescribeFrame(matB, 1.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A, 1920, 1080);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(0L, 0L));
        StaticOcclusionCaptureSkip.onCaptureDispatched(0L, 2L);

        // Pose A (sequence 1) completes so latestVersion becomes 1, but latestSequence is still 1 < 2 -> MUST NOT skip!
        StaticOcclusionCaptureSkip.onDescribeFrame(matB, 1.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A, 1920, 1080);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(1L, 1L));

        // Pose B (sequence 2) completes -> now safe to skip!
        StaticOcclusionCaptureSkip.onDescribeFrame(matB, 1.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A, 1920, 1080);
        assertFalse(StaticOcclusionCaptureSkip.shouldAllowCapture(2L, 2L));

        // Same-aspect window resize (1920x1080 -> 2560x1440, identical projection matrix) -> invalidates!
        StaticOcclusionCaptureSkip.onDescribeFrame(matB, 1.0, 70.0, 0.0, 1L, 1L, 1L, WORLD_A, 2560, 1440);
        assertTrue(StaticOcclusionCaptureSkip.shouldAllowCapture(2L, 2L));
    }
}
