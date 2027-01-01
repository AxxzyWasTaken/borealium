package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DeferredClearTrackerTest {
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
    void fusesWholeImageColorAndReversedZDepthClearsIntoLoadOpClear() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        Object colorTex = new Object();
        Object depthTex = new Object();

        tracker.recordColorClear(1001L, colorTex, 0.25f, 0.5f, 0.75f, 1.0f);
        tracker.recordDepthClear(2002L, depthTex, 0.0); // Reversed-Z far plane = 0.0

        assertEquals(2, tracker.pendingCount());
        assertTrue(tracker.hasPendingClear(1001L));
        assertTrue(tracker.hasPendingClear(2002L));

        boolean fullCov = DeferredClearTracker.isFullImageCoverage(0, 1, 1, 1, 0, 0, 1920, 1080, 1920, 1080);
        assertTrue(fullCov);

        DeferredClearTracker.ColorClearResolution cRes =
                tracker.consumeColorClearForPass(1001L, fullCov, false);
        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR, cRes.action());
        assertSame(colorTex, cRes.texture());
        assertEquals(0.25f, cRes.r());
        assertEquals(0.5f, cRes.g());
        assertEquals(0.75f, cRes.b());
        assertEquals(1.0f, cRes.a());

        DeferredClearTracker.DepthClearResolution dRes =
                tracker.consumeDepthClearForPass(2002L, fullCov, false);
        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR, dRes.action());
        assertSame(depthTex, dRes.texture());
        assertEquals(0L, Double.doubleToRawLongBits(dRes.depth()));

        assertTrue(tracker.isEmpty());
        assertEquals(2L, VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FUSED.get());
    }

    @Test
    void preservesExactOitClearColorBits() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        Object oitTex = new Object();

        // MC 26.3 OIT accum/reveal clear sentinel: (-Float.MAX_VALUE, 0, 0, 0)
        tracker.recordColorClear(3003L, oitTex, -Float.MAX_VALUE, 0.0f, 0.0f, 0.0f);

        DeferredClearTracker.ColorClearResolution res =
                tracker.consumeColorClearForPass(3003L, true, false);
        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR, res.action());
        assertEquals(Float.floatToRawIntBits(-Float.MAX_VALUE), Float.floatToRawIntBits(res.r()));
        assertEquals(Float.floatToRawIntBits(0.0f), Float.floatToRawIntBits(res.g()));
        assertEquals(Float.floatToRawIntBits(0.0f), Float.floatToRawIntBits(res.b()));
        assertEquals(Float.floatToRawIntBits(0.0f), Float.floatToRawIntBits(res.a()));
    }

    @Test
    void coalescesConsecutiveClearsToSameImage() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        Object tex = new Object();

        tracker.recordColorClear(4004L, tex, 1.0f, 0.0f, 0.0f, 1.0f);
        tracker.recordColorClear(4004L, tex, 0.0f, 1.0f, 0.0f, 0.5f);

        assertEquals(1, tracker.pendingCount());
        assertEquals(1L, VulkanFastPathConfig.STAT_DEFERRED_CLEARS_COALESCED.get());

        DeferredClearTracker.ColorClearResolution res =
                tracker.consumeColorClearForPass(4004L, true, false);
        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR, res.action());
        assertEquals(0.0f, res.r());
        assertEquals(1.0f, res.g());
        assertEquals(0.0f, res.b());
        assertEquals(0.5f, res.a());
    }

    @Test
    void dropsSupersededClearWhenPassHasExplicitFullExtentClear() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        tracker.recordDepthClear(5005L, new Object(), 1.0);

        DeferredClearTracker.DepthClearResolution res =
                tracker.consumeDepthClearForPass(5005L, true, true);
        assertEquals(DeferredClearTracker.ClearAction.DROPPED_SUPERSEDED, res.action());
        assertTrue(tracker.isEmpty());
        assertEquals(1L, VulkanFastPathConfig.STAT_DEFERRED_CLEARS_COALESCED.get());
    }

    @Test
    void flushesImmediatelyOnPartialRenderAreaOrMultiMipOrMultiLayer() {
        assertFalse(DeferredClearTracker.isFullImageCoverage(0, 1, 1, 1, 10, 0, 1910, 1080, 1920, 1080));
        assertFalse(DeferredClearTracker.isFullImageCoverage(0, 1, 1, 1, 0, 0, 960, 540, 1920, 1080));
        assertFalse(DeferredClearTracker.isFullImageCoverage(1, 1, 4, 1, 0, 0, 960, 540, 1920, 1080));
        assertFalse(DeferredClearTracker.isFullImageCoverage(0, 1, 4, 1, 0, 0, 1920, 1080, 1920, 1080));
        assertFalse(DeferredClearTracker.isFullImageCoverage(0, 1, 1, 6, 0, 0, 1920, 1080, 1920, 1080));

        DeferredClearTracker tracker = new DeferredClearTracker();
        tracker.recordColorClear(6006L, new Object(), 0.1f, 0.2f, 0.3f, 0.4f);

        // Even with an explicit pass clear, partial coverage must flush the whole-image clear first!
        DeferredClearTracker.ColorClearResolution res =
                tracker.consumeColorClearForPass(6006L, false, true);
        assertEquals(DeferredClearTracker.ClearAction.FLUSH_IMMEDIATELY, res.action());
        assertEquals(0.1f, res.r());
        assertTrue(tracker.isEmpty());
        assertEquals(1L, VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.get());
    }

    @Test
    void flushesSingleImageBeforeCopyOrReadbackWhileKeepingOthersPending() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        Object texA = new Object();
        Object texB = new Object();

        tracker.recordColorClear(10L, texA, 0.5f, 0.5f, 0.5f, 1.0f);
        tracker.recordDepthClear(20L, texB, 0.0);

        List<Long> flushed = new ArrayList<>();
        assertTrue(tracker.flushImage(10L, (img, t, isD, r, g, b, a, d) -> {
            assertFalse(isD);
            assertSame(texA, t);
            flushed.add(img);
        }));
        assertFalse(tracker.flushImage(10L, (img, t, isD, r, g, b, a, d) -> fail("Already flushed")));

        assertEquals(List.of(10L), flushed);
        assertEquals(1, tracker.pendingCount());
        assertTrue(tracker.hasPendingClear(20L));

        int remaining = tracker.flushAll((img, t, isD, r, g, b, a, d) -> {
            assertTrue(isD);
            assertEquals(0.0, d);
            flushed.add(img);
        });
        assertEquals(1, remaining);
        assertEquals(List.of(10L, 20L), flushed);
        assertTrue(tracker.isEmpty());
    }

    @Test
    void ephemeralDepthOverridesAreOneShotAndPreserveWorldDepthStoreByDefault() {
        DeferredClearTracker tracker = new DeferredClearTracker();

        // Default (world rendering / MainTarget.depth for T6 Hi-Z): no override -> stays STORE_OP_STORE
        assertEquals(-1, tracker.consumeNextPassDepthLoadOpOverride());
        assertEquals(-1, tracker.consumeNextPassDepthStoreOpOverride());
        assertFalse(tracker.hasNextPassDepthStoreDontCare());

        // Hint ephemeral hand/GUI depth discard
        tracker.hintNextPassDepthStoreDontCare();
        tracker.hintNextPassDepthLoadDontCare();
        assertTrue(tracker.hasNextPassDepthStoreDontCare());

        assertEquals(DeferredClearTracker.VK_ATTACHMENT_LOAD_OP_DONT_CARE,
                tracker.consumeNextPassDepthLoadOpOverride());
        assertEquals(DeferredClearTracker.VK_ATTACHMENT_STORE_OP_DONT_CARE,
                tracker.consumeNextPassDepthStoreOpOverride());
        assertEquals(1L, VulkanFastPathConfig.STAT_EPHEMERAL_STORE_DONT_CARE.get());

        // Second pass automatically returns to default (-1 = STORE_OP_STORE)
        assertEquals(-1, tracker.consumeNextPassDepthLoadOpOverride());
        assertEquals(-1, tracker.consumeNextPassDepthStoreOpOverride());

        // clearOverrides prevents leakage on early-returned passes (e.g. spectator renderItemInHand)
        tracker.hintNextPassDepthStoreDontCare();
        tracker.clearOverrides();
        assertEquals(-1, tracker.consumeNextPassDepthStoreOpOverride());
    }

    @Test
    void runtimeFallbackDisablesEphemeralOverridesAndDiscardDropsPendingClear() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        tracker.recordColorClear(99L, new Object(), 1f, 1f, 1f, 1f);
        tracker.discardImage(99L);
        assertTrue(tracker.isEmpty());

        VulkanFastPathConfig.triggerRuntimeBarrierFallback("unit-test");
        assertFalse(VulkanFastPathConfig.isDeferredClearFusionEnabled());
        assertFalse(VulkanFastPathConfig.isEphemeralDepthStoreDontCareEnabled());

        tracker.hintNextPassDepthStoreDontCare();
        assertEquals(-1, tracker.consumeNextPassDepthStoreOpOverride());
    }

    @Test
    void zeroAllocConsumeActionMatchesRecordResolutionAndRespectsStatsGate() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetStats();

        DeferredClearTracker tracker = new DeferredClearTracker();
        Object colorTex = new Object();
        Object depthTex = new Object();
        tracker.recordColorClear(111L, colorTex, 0.2f, 0.4f, 0.6f, 0.8f);
        tracker.recordDepthClear(222L, depthTex, 0.0);

        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR,
                tracker.consumeColorClearAction(111L, true, false));
        assertSame(colorTex, tracker.lastConsumedTexture());
        assertEquals(0.2f, tracker.lastConsumedR());
        assertEquals(0.4f, tracker.lastConsumedG());
        assertEquals(0.6f, tracker.lastConsumedB());
        assertEquals(0.8f, tracker.lastConsumedA());

        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR,
                tracker.consumeDepthClearAction(222L, true, false));
        assertSame(depthTex, tracker.lastConsumedTexture());
        assertEquals(0.0, tracker.lastConsumedDepth());

        assertEquals(0L, VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FUSED.get());
    }

    @Test
    void flushAllExceptKeepsTheMainTargetPending() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        tracker.recordColorClear(1L, new Object(), 0.1f, 0.2f, 0.3f, 1.0f);
        tracker.recordColorClear(2L, new Object(), 0.0f, 0.0f, 0.0f, 0.0f);
        tracker.recordDepthClear(3L, new Object(), 0.0);
        tracker.recordColorClear(4L, new Object(), 0.0f, 0.0f, 0.0f, 0.0f);

        List<Long> flushed = new ArrayList<>();
        DeferredClearTracker.ClearFlusher flusher =
                (image, texture, isDepth, r, g, b, a, depth) -> flushed.add(image);
        assertEquals(2, tracker.flushAllExcept(1L, 3L, flusher));
        flushed.sort(null);
        assertEquals(List.of(2L, 4L), flushed);
        assertTrue(tracker.hasPendingClear(1L));
        assertTrue(tracker.hasPendingClear(3L));
        assertEquals(0, tracker.flushAllExcept(1L, 3L, flusher));
        assertEquals(2, tracker.flushAllExcept(0L, 0L, flusher));
        assertTrue(tracker.isEmpty());
    }

    @Test
    void rekeyMovesThePendingClearToTheSwapchainImage() {
        DeferredClearTracker tracker = new DeferredClearTracker();
        tracker.recordColorClear(1L, new Object(), 0.25f, 0.5f, 0.75f, 1.0f);
        tracker.recordColorClear(9L, new Object(), 1.0f, 1.0f, 1.0f, 1.0f); // Left over from an older frame.
        tracker.rekeyImage(1L, 9L);

        assertEquals(1, tracker.pendingCount());
        assertFalse(tracker.hasPendingClear(1L));
        DeferredClearTracker.ColorClearResolution res = tracker.consumeColorClearForPass(9L, true, false);
        assertEquals(DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR, res.action());
        assertEquals(0.25f, res.r());
        assertEquals(0.75f, res.b());

        tracker.recordDepthClear(5L, new Object(), 0.0);
        tracker.rekeyImage(5L, 5L);
        assertTrue(tracker.hasPendingClear(5L));
        tracker.rekeyImage(77L, 78L);
        assertEquals(1, tracker.pendingCount());
    }
}
