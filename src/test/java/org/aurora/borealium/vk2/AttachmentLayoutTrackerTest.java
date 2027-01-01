package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.aurora.borealium.vk2.AttachmentLayoutTracker.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and adversarial contrasting-workload tests for {@link AttachmentLayoutTracker}.
 */
class AttachmentLayoutTrackerTest {

    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
    }

    @AfterEach
    void tearDown() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    @Test
    void promotesClearedFullCoverageTargetsAndKeepsOptimalAcrossLoadPasses() {
        AttachmentLayoutTracker t = new AttachmentLayoutTracker();

        // Color target cleared with full coverage -> UNDEFINED -> COLOR_ATTACHMENT_OPTIMAL
        int cLayout = t.decideLayoutForAttachment(100L, false, true, true, 1, 1, false);
        assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, cLayout);
        assertTrue(t.lastNeedsTransition());
        assertEquals(VK_IMAGE_LAYOUT_UNDEFINED, t.lastOldLayout());
        assertEquals(VK_IMAGE_ASPECT_COLOR_BIT, t.lastAspectMask());
        assertTrue(t.isOptimal(100L));

        // Depth target cleared with full coverage -> UNDEFINED -> DEPTH_STENCIL_ATTACHMENT_OPTIMAL
        int dLayout = t.decideLayoutForAttachment(200L, true, true, true, 1, 1, false);
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, dLayout);
        assertTrue(t.lastNeedsTransition());
        assertEquals(VK_IMAGE_ASPECT_DEPTH_BIT, t.lastAspectMask());
        assertEquals(2, t.trackedCount());

        // Subsequent LOAD_OP_LOAD pass on same targets stays OPTIMAL with ZERO transitions!
        assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                t.decideLayoutForAttachment(100L, false, false, true, 1, 1, false));
        assertFalse(t.lastNeedsTransition());
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                t.decideLayoutForAttachment(200L, true, false, true, 1, 1, false));
        assertFalse(t.lastNeedsTransition());

        assertEquals(2L, VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.get());

        // Releasing depth returns DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> GENERAL while leaving color OPTIMAL
        assertTrue(t.releaseToGeneral(200L));
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, t.lastOldLayout());
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.lastNewLayout());
        assertEquals(VK_IMAGE_ASPECT_DEPTH_BIT, t.lastAspectMask());
        assertFalse(t.isOptimal(200L));
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.currentLayout(200L));
        assertTrue(t.isOptimal(100L));
        assertEquals(1, t.trackedCount());

        // Second release of already-GENERAL image is a no-op
        assertFalse(t.releaseToGeneral(200L));
    }

    @Test
    void rejectsPartialCoverageMultiMipMultiLayerStencilLoadOrDisabled() {
        AttachmentLayoutTracker t = new AttachmentLayoutTracker();

        // LOAD_OP_LOAD on untracked image stays GENERAL
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.decideLayoutForAttachment(1L, false, false, true, 1, 1, false));
        assertFalse(t.lastNeedsTransition());
        // Partial coverage stays GENERAL
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.decideLayoutForAttachment(2L, false, true, false, 1, 1, false));
        // Multi-mip stays GENERAL
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.decideLayoutForAttachment(3L, false, true, true, 4, 1, false));
        // Multi-layer / array stays GENERAL
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.decideLayoutForAttachment(4L, false, true, true, 1, 6, false));
        // Depth-stencil stays GENERAL
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.decideLayoutForAttachment(5L, true, true, true, 1, 1, true));

        // Runtime toggle disabled stays GENERAL
        VulkanFastPathConfig.optimalAttachmentLayouts = false;
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.decideLayoutForAttachment(6L, false, true, true, 1, 1, false));
        assertTrue(t.isEmpty());
        assertEquals(0L, VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.get());
    }

    @Test
    void dynamicGrowthBeyondInitialCapacityAndSwapRemoveStayConsistent() {
        AttachmentLayoutTracker t = new AttachmentLayoutTracker();
        for (int i = 1; i <= 64; i++) {
            boolean isDepth = (i & 1) == 0;
            int expected = isDepth
                    ? VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                    : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
            assertEquals(expected, t.decideLayoutForAttachment(i * 10L, isDepth, true, true, 1, 1, false));
            assertTrue(t.lastNeedsTransition());
        }
        assertEquals(64, t.trackedCount());

        // Release every even image from the middle -> swap-remove must preserve every odd entry
        for (int i = 2; i <= 64; i += 2) {
            assertTrue(t.releaseToGeneral(i * 10L));
            assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, t.lastOldLayout());
        }
        assertEquals(32, t.trackedCount());
        for (int i = 1; i <= 64; i++) {
            if ((i & 1) == 1) {
                assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, t.currentLayout(i * 10L));
            } else {
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.currentLayout(i * 10L));
            }
        }
        t.clear();
        assertTrue(t.isEmpty());
    }

    @Test
    void adversarialClearLoadSampleReleaseOscillationPreservesLayoutInvariant() {
        AttachmentLayoutTracker t = new AttachmentLayoutTracker();
        long img = 0xCAFEBABEL;

        // 1,000 cycles of clear -> 3 load passes -> mid-frame sample release -> load in GENERAL -> re-clear
        for (int i = 0; i < 1000; i++) {
            assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    t.decideLayoutForAttachment(img, false, true, true, 1, 1, false));
            assertTrue(t.lastNeedsTransition());

            for (int p = 0; p < 3; p++) {
                assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                        t.decideLayoutForAttachment(img, false, false, true, 1, 1, false));
                assertFalse(t.lastNeedsTransition());
            }

            assertTrue(t.releaseToGeneral(img));
            assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, t.lastOldLayout());
            assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.currentLayout(img));

            // Next LOAD pass after sampling stays GENERAL (no UNDEFINED discard of live pixels!)
            assertEquals(VK_IMAGE_LAYOUT_GENERAL,
                    t.decideLayoutForAttachment(img, false, false, true, 1, 1, false));
            assertFalse(t.lastNeedsTransition());
        }
        assertTrue(t.isEmpty());
        assertEquals(1000L, VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.get());
    }

    @Test
    void elidesEndOfCbBarrierOnDiscardedMainDepthAndTransitionsSafelyOnNextCaptureFrame() {
        AttachmentLayoutTracker t = new AttachmentLayoutTracker();
        long mainDepth = 0xD001L;
        long persistentColor = 0xC001L;

        // Frame N: promote persistentColor + ephemeral mainDepth
        assertEquals(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                t.decideLayoutForAttachment(persistentColor, false, true, true, 1, 1, false));
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false));
        assertEquals(2, t.trackedCount());

        // End of CB on Frame N: persistentColor MUST be released, discarded mainDepth MUST be elided
        int colorIdx = t.imageAt(0) == persistentColor ? 0 : 1;
        int depthIdx = 1 - colorIdx;
        assertFalse(t.shouldElideOnEndCb(colorIdx, mainDepth, true));
        assertTrue(t.shouldElideOnEndCb(depthIdx, mainDepth, true));

        t.finishEndOfCbRelease(mainDepth, true);
        assertEquals(1, t.trackedCount());
        assertEquals(mainDepth, t.imageAt(0));
        assertTrue(t.isDiscardedAcrossCb(0));
        assertTrue(t.isDiscardedAcrossCbImage(mainDepth));
        assertFalse(t.isOptimal(persistentColor));
        assertEquals(1L, VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.get());

        // Frame N+1 is an OcclusionDepth capture frame: starts with LOAD_OP_CLEAR on mainDepth
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false));
        assertTrue(t.lastNeedsTransition(), "Cross-CB discarded depth must transition from UNDEFINED");
        assertEquals(VK_IMAGE_LAYOUT_UNDEFINED, t.lastOldLayout());
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, t.lastNewLayout());
        assertFalse(t.isDiscardedAcrossCbImage(mainDepth));

        // Mid-frame OcclusionDepth.capture() reads mainDepth -> releases DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> GENERAL
        assertTrue(t.releaseToGeneral(mainDepth));
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, t.lastOldLayout());
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.lastNewLayout());
        assertTrue(t.isEmpty());
    }

    @Test
    void retainedDiscardedDepthRecoversCleanlyOnFallbackPathsAndResize() {
        AttachmentLayoutTracker t = new AttachmentLayoutTracker();
        long mainDepth = 0xD002L;

        // 1. Retained across CB, then next frame disables optimal layouts (or enters GPU-driven) + LOAD_OP_CLEAR
        t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false);
        t.finishEndOfCbRelease(mainDepth, true);
        assertTrue(t.isDiscardedAcrossCbImage(mainDepth));

        VulkanFastPathConfig.optimalAttachmentLayouts = false;
        assertEquals(VK_IMAGE_LAYOUT_GENERAL,
                t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false));
        assertTrue(t.lastNeedsTransition());
        assertEquals(VK_IMAGE_LAYOUT_UNDEFINED, t.lastOldLayout());
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.lastNewLayout());
        assertTrue(t.isEmpty());
        VulkanFastPathConfig.optimalAttachmentLayouts = true;

        // 2. Retained across CB, then unexpected LOAD_OP_LOAD on next frame transitions cleanly to GENERAL
        t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false);
        t.finishEndOfCbRelease(mainDepth, true);
        assertEquals(VK_IMAGE_LAYOUT_GENERAL,
                t.decideLayoutForAttachment(mainDepth, true, false, true, 1, 1, false));
        assertTrue(t.lastNeedsTransition());
        assertEquals(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, t.lastOldLayout());
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.lastNewLayout());
        assertTrue(t.isEmpty());

        // 3. Retained across CB, then standalone clear/read calls releaseToGeneral -> UNDEFINED -> GENERAL
        t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false);
        t.finishEndOfCbRelease(mainDepth, true);
        assertTrue(t.releaseToGeneral(mainDepth));
        assertEquals(VK_IMAGE_LAYOUT_UNDEFINED, t.lastOldLayout());
        assertEquals(VK_IMAGE_LAYOUT_GENERAL, t.lastNewLayout());
        assertTrue(t.isEmpty());

        // 4. Window resize replaces mainDepth handle -> pruneDiscardedNotMatching drops stale handle safely
        t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false);
        t.finishEndOfCbRelease(mainDepth, true);
        t.pruneDiscardedNotMatching(mainDepth);
        assertEquals(1, t.trackedCount(), "Matching live handle stays tracked");
        t.pruneDiscardedNotMatching(0xD999L);
        assertTrue(t.isEmpty(), "Stale handle pruned cleanly after resize");

        // 5. A/B disabled (elideEnabled = false): end-of-CB releases mainDepth normally
        VulkanFastPathConfig.resetStats();
        t.decideLayoutForAttachment(mainDepth, true, true, true, 1, 1, false);
        assertFalse(t.shouldElideOnEndCb(0, mainDepth, false));
        t.finishEndOfCbRelease(mainDepth, false);
        assertTrue(t.isEmpty());
        assertEquals(0L, VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.get());
    }
}
