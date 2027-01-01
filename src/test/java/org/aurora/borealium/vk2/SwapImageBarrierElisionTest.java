package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * State-machine verification for Wave 9B-3 swapchain acquire barrier elision
 * ({@link AttachmentLayoutTracker#markAcquiredUndefined(long)} and
 * {@link VulkanFastPathConfig#elideSwapAcquireBarrier}).
 */
final class SwapImageBarrierElisionTest {
    private static final long SWAP_IMG = 0x5A01L;
    private static final long DEPTH_IMG = 0xD001L;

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
    void renderPassFirstFusesSingleUndefinedToOptimalTransitionAndSubsequentLoadsElideBarrier() {
        AttachmentLayoutTracker tracker = new AttachmentLayoutTracker();
        tracker.markAcquiredUndefined(SWAP_IMG);

        assertFalse(tracker.isEmpty());
        assertTrue(tracker.isPendingUndefined(SWAP_IMG));
        assertTrue(tracker.isPendingUndefinedAt(0));
        assertFalse(tracker.isOptimal(SWAP_IMG), "Pending UNDEFINED must not report as optimal yet");
        assertTrue(tracker.needsGeneralRelease(SWAP_IMG));
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED, tracker.currentLayout(SWAP_IMG));

        // First render pass clears full-coverage swapImage -> single UNDEFINED -> COLOR_ATTACHMENT_OPTIMAL
        int layout1 = tracker.decideLayoutForAttachment(SWAP_IMG, false, true, true, 1, 1, false);
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, layout1);
        assertTrue(tracker.lastNeedsTransition());
        assertTrue(tracker.lastFromAcquiredUndefined(), "Must tighten srcStageMask to COLOR_ATTACHMENT_OUTPUT");
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED, tracker.lastOldLayout());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, tracker.lastNewLayout());
        assertFalse(tracker.isPendingUndefined(SWAP_IMG));
        assertTrue(tracker.isOptimal(SWAP_IMG));
        assertEquals(1L, VulkanFastPathConfig.STAT_OPTIMAL_LAYOUT_TRANSITIONS.get());

        // Subsequent LOAD_OP_LOAD pass on swapImage -> ZERO transitions
        int layout2 = tracker.decideLayoutForAttachment(SWAP_IMG, false, false, true, 1, 1, false);
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, layout2);
        assertFalse(tracker.lastNeedsTransition());
        assertFalse(tracker.lastFromAcquiredUndefined());

        // Finish frame -> currentLayout is COLOR_ATTACHMENT_OPTIMAL, discard cleans tracker
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, tracker.currentLayout(SWAP_IMG));
        tracker.discardImage(SWAP_IMG);
        assertTrue(tracker.isEmpty());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL, tracker.currentLayout(SWAP_IMG));
    }

    @Test
    void renderPassFirstNonOptimalFallbackEmitsSingleUndefinedToGeneral() {
        // Case A: optimalAttachmentLayouts=false
        VulkanFastPathConfig.optimalAttachmentLayouts = false;
        AttachmentLayoutTracker tracker = new AttachmentLayoutTracker();
        tracker.markAcquiredUndefined(SWAP_IMG);

        int layoutA = tracker.decideLayoutForAttachment(SWAP_IMG, false, true, true, 1, 1, false);
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL, layoutA);
        assertTrue(tracker.lastNeedsTransition());
        assertTrue(tracker.lastFromAcquiredUndefined());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED, tracker.lastOldLayout());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL, tracker.lastNewLayout());
        assertTrue(tracker.isEmpty(), "Non-optimal fallback must drop swapImage back to GENERAL invariant");

        // Case B: partial coverage or LOAD_OP_LOAD with optimalAttachmentLayouts=true
        VulkanFastPathConfig.optimalAttachmentLayouts = true;
        tracker.markAcquiredUndefined(SWAP_IMG);
        int layoutB = tracker.decideLayoutForAttachment(SWAP_IMG, false, false, false, 1, 1, false);
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL, layoutB);
        assertTrue(tracker.lastNeedsTransition());
        assertTrue(tracker.lastFromAcquiredUndefined());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED, tracker.lastOldLayout());
        assertTrue(tracker.isEmpty());
    }

    @Test
    void standaloneClearOrTransferOrComputeFirstReleasesUndefinedToGeneralOnce() {
        AttachmentLayoutTracker tracker = new AttachmentLayoutTracker();
        tracker.markAcquiredUndefined(SWAP_IMG);

        // Standalone clear / copy / compute calls releaseToGeneral(swapImage) before touching it
        assertTrue(tracker.releaseToGeneral(SWAP_IMG));
        assertTrue(tracker.lastNeedsTransition());
        assertTrue(tracker.lastFromAcquiredUndefined());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED, tracker.lastOldLayout());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL, tracker.lastNewLayout());
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_ASPECT_COLOR_BIT, tracker.lastAspectMask());
        assertTrue(tracker.isEmpty());

        // Second release is a no-op
        assertFalse(tracker.releaseToGeneral(SWAP_IMG));
        assertFalse(tracker.lastNeedsTransition());
    }

    @Test
    void emptyDirectFrameAndEndOfCbReleaseHandlePendingUndefinedSafely() {
        // Case 1: Empty direct frame goes straight to finishDirectFrame while swapImage is still UNDEFINED
        AttachmentLayoutTracker tracker = new AttachmentLayoutTracker();
        tracker.markAcquiredUndefined(SWAP_IMG);
        assertEquals(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED, tracker.currentLayout(SWAP_IMG));
        tracker.discardImage(SWAP_IMG);
        assertTrue(tracker.isEmpty());

        // Case 2: End-of-CB release runs before finishDirectFrame (must NOT elide pending UNDEFINED color image)
        tracker.markAcquiredUndefined(SWAP_IMG);
        tracker.decideLayoutForAttachment(DEPTH_IMG, true, true, true, 1, 1, false);
        assertFalse(tracker.shouldElideOnEndCb(0, DEPTH_IMG, true),
            "Pending UNDEFINED color swapImage must never be elided at end-of-CB");
        assertTrue(tracker.shouldElideOnEndCb(1, DEPTH_IMG, true),
            "Discarded ephemeral depth image remains elidable");
        tracker.finishEndOfCbRelease(DEPTH_IMG, true);
        assertFalse(tracker.isPendingUndefined(SWAP_IMG));
        assertTrue(tracker.isDiscardedAcrossCbImage(DEPTH_IMG));
    }

    @Test
    void configKillSwitchDefaultsTrueAndOscillatesCleanly() {
        assertTrue(VulkanFastPathConfig.isElideSwapAcquireBarrierEnabled());
        VulkanFastPathConfig.elideSwapAcquireBarrier = false;
        assertFalse(VulkanFastPathConfig.isElideSwapAcquireBarrierEnabled());
        VulkanFastPathConfig.elideSwapAcquireBarrier = true;
        assertTrue(VulkanFastPathConfig.isElideSwapAcquireBarrierEnabled());

        VulkanFastPathConfig.disableAll();
        assertFalse(VulkanFastPathConfig.isElideSwapAcquireBarrierEnabled());
        VulkanFastPathConfig.resetDefaults();
        assertTrue(VulkanFastPathConfig.isElideSwapAcquireBarrierEnabled());
    }
}
