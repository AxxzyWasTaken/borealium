package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and adversarial contrasting-workload tests for {@link RenderPassCoalescer}.
 */
class RenderPassCoalescerTest {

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
    void mergesWorldHandAndGuiPassesIntoSingleOpenHardwarePass() {
        RenderPassCoalescer c = new RenderPassCoalescer();
        long cb = 0x1000L;
        long[] colors = {101L};
        long[] images = {201L};
        long depthView = 301L;
        long depthImage = 401L;

        // Pass 1: Opaque terrain suspends
        c.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 3456, 2234, 3456, 2234, "terrain");
        assertTrue(c.hasSuspendedPass());
        assertFalse(c.isOpenPassContinued());
        assertTrue(c.matchesSuspendedSingleColorWithDepth(101L, 301L));
        assertFalse(c.matchesSuspendedSingleColorWithDepth(101L, 999L));
        assertFalse(c.matchesSuspendedSingleColorWithDepth(999L, 301L));

        // Pass 2: Entities continue same pass
        assertTrue(c.canContinue(cb, colors, 1, false, depthView, 0, 0, 3456, 2234, 3456, 2234, false, false));
        assertEquals("terrain", c.consumeContinuation());
        assertFalse(c.hasSuspendedPass());
        assertTrue(c.isOpenPassContinued());

        // Pass 2 suspends -> Pass 3 (Hand with in-pass depth clear) continues -> Pass 4 (2D GUI keeping depth) continues
        c.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 3456, 2234, 3456, 2234, "entities");
        assertTrue(c.canContinue(cb, colors, 1, false, depthView, 0, 0, 3456, 2234, 3456, 2234, false, false));
        assertEquals("entities", c.consumeContinuation());

        c.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 3456, 2234, 3456, 2234, "hand");
        assertTrue(c.matchesSuspendedSingleColorWithDepth(101L, 301L));
        assertTrue(c.canContinue(cb, colors, 1, false, depthView, 0, 0, 3456, 2234, 3456, 2234, false, false));
        assertEquals("hand", c.consumeContinuation());

        assertEquals(3L, VulkanFastPathConfig.STAT_RENDER_PASSES_MERGED.get());
        assertEquals(0L, VulkanFastPathConfig.STAT_RENDER_PASSES_SPLIT.get());
    }

    @Test
    void refusesContinuationOnAnyIncompatibilityAndHandlesEndGuardReentrancy() {
        RenderPassCoalescer c = new RenderPassCoalescer();
        long cb = 0x2000L;
        long[] colors = {10L, 11L};
        long[] images = {20L, 21L};

        c.suspend(cb, colors, images, 2, 30L, 40L, 0, 0, 1920, 1080, 1920, 1080, "mrt");

        // Multi-color does not match single-color GUI fast check
        assertFalse(c.matchesSuspendedSingleColorWithDepth(10L, 30L));

        // Different CB
        assertFalse(c.canContinue(0x3000L, colors, 2, false, 30L, 0, 0, 1920, 1080, 1920, 1080, false, false));
        // Color clear or deferred clear present
        assertFalse(c.canContinue(cb, colors, 2, true, 30L, 0, 0, 1920, 1080, 1920, 1080, false, false));
        // Pending buffer/texture transfer
        assertFalse(c.canContinue(cb, colors, 2, false, 30L, 0, 0, 1920, 1080, 1920, 1080, true, false));
        // Depth override / partial depth clear disallowed
        assertFalse(c.canContinue(cb, colors, 2, false, 30L, 0, 0, 1920, 1080, 1920, 1080, false, true));
        // RenderArea or output dimensions mismatch
        assertFalse(c.canContinue(cb, colors, 2, false, 30L, 1, 0, 1920, 1080, 1920, 1080, false, false));
        assertFalse(c.canContinue(cb, colors, 2, false, 30L, 0, 0, 1920, 1080, 1280, 720, false, false));
        // Attachment count or handle mismatch
        assertFalse(c.canContinue(cb, new long[]{10L}, 1, false, 30L, 0, 0, 1920, 1080, 1920, 1080, false, false));
        assertFalse(c.canContinue(cb, new long[]{10L, 99L}, 2, false, 30L, 0, 0, 1920, 1080, 1920, 1080, false, false));
        assertFalse(c.canContinue(cb, colors, 2, false, 0L, 0, 0, 1920, 1080, 1920, 1080, false, false));

        // Runtime toggle disabled
        VulkanFastPathConfig.renderPassCoalescing = false;
        assertFalse(c.canContinue(cb, colors, 2, false, 30L, 0, 0, 1920, 1080, 1920, 1080, false, false));
        VulkanFastPathConfig.renderPassCoalescing = true;

        // Re-entrancy guard during endSuspended
        assertTrue(c.beginEndingSuspended());
        assertTrue(c.isEndingSuspendedPass());
        assertFalse(c.beginEndingSuspended());
        assertFalse(c.canContinue(cb, colors, 2, false, 30L, 0, 0, 1920, 1080, 1920, 1080, false, false));
        c.finishEndingSuspended();

        assertFalse(c.hasSuspendedPass());
        assertFalse(c.isEndingSuspendedPass());
        assertFalse(c.isOpenPassContinued());
        assertEquals(1L, VulkanFastPathConfig.STAT_RENDER_PASSES_SPLIT.get());
    }

    @Test
    void adversarialAlternatingTargetOscillationSplitsCleanlyWithZeroLeak() {
        RenderPassCoalescer c = new RenderPassCoalescer();
        long cb = 0x5000L;
        long[] targetA = {100L};
        long[] imgA = {200L};
        long[] targetB = {300L};
        long[] imgB = {400L};

        // Worst-case contrasting workload: 1,000 back-to-back A <-> B ping-pong passes (e.g. post-process blur)
        for (int i = 0; i < 1000; i++) {
            long[] views = (i & 1) == 0 ? targetA : targetB;
            long[] imgs = (i & 1) == 0 ? imgA : imgB;
            if (c.hasSuspendedPass()) {
                assertFalse(c.canContinue(cb, views, 1, false, 0L, 0, 0, 1024, 1024, 1024, 1024, false, false),
                        "Alternating target must never coalesce at iteration " + i);
                assertTrue(c.beginEndingSuspended());
                c.finishEndingSuspended();
            }
            c.suspend(cb, views, imgs, 1, 0L, 0L, 0, 0, 1024, 1024, 1024, 1024, "pass-" + i);
        }
        assertTrue(c.beginEndingSuspended());
        c.finishEndingSuspended();

        assertFalse(c.hasSuspendedPass());
        assertEquals(0L, VulkanFastPathConfig.STAT_RENDER_PASSES_MERGED.get());
        assertEquals(1000L, VulkanFastPathConfig.STAT_RENDER_PASSES_SPLIT.get());
    }

    @Test
    void needsFlushOnContinuationOnlyWhenRawVkCommandRequired() {
        assertFalse(RenderPassCoalescer.needsFlushOnContinuation(false, false, false),
                "Normal coalesced pass continuation must defer FFM flush");
        assertTrue(RenderPassCoalescer.needsFlushOnContinuation(true, false, false),
                "Explicit depth clear (vkCmdClearAttachments) must flush prior pass draws first");
        assertTrue(RenderPassCoalescer.needsFlushOnContinuation(false, true, false),
                "Active debug groups must flush before raw debug markers");
        assertTrue(RenderPassCoalescer.needsFlushOnContinuation(false, false, true),
                "Active checkpoints must flush before raw checkpoint markers");
        assertTrue(RenderPassCoalescer.needsFlushOnContinuation(true, true, true));
    }

    @Test
    void coalescedPassesBatchIntoSingleNativeFfmFlushAcrossPassBoundaries() throws Throwable {
        RenderPassCoalescer coalescer = new RenderPassCoalescer();
        long cb = 0x9000L;
        long[] colors = {101L};
        long[] images = {201L};
        long depthView = 301L;
        long depthImage = 401L;

        try (NativeCommandStreamAndPresentTest.MockVkRecorder rec =
                     new NativeCommandStreamAndPresentTest.MockVkRecorder();
             NativeCommandStreamEncoder stream = rec.createEncoder(4096)) {

            // Pass 1 (SOLID): encode draws, suspend WITHOUT flushing
            assertTrue(stream.encodeBindPipelineRaw(null, cb, 0, 0x10L));
            assertTrue(stream.encodeDrawIndexedRaw(null, cb, 36, 1, 0, 0, 0));
            coalescer.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 1920, 1080, 1920, 1080, "SOLID");
            assertEquals(0L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get());
            assertEquals(2, stream.pendingCommandCount());

            // Pass 2 (CUTOUT): continues with no depth clear/debug/checkpoints -> ZERO flush!
            assertTrue(coalescer.canContinue(cb, colors, 1, false, depthView, 0, 0, 1920, 1080, 1920, 1080, false, false));
            assertFalse(RenderPassCoalescer.needsFlushOnContinuation(false, false, false));
            coalescer.consumeContinuation();
            assertTrue(stream.encodeBindPipelineRaw(null, cb, 0, 0x20L));
            assertTrue(stream.encodeDrawIndexedRaw(null, cb, 72, 1, 36, 0, 0));
            coalescer.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 1920, 1080, 1920, 1080, "CUTOUT");
            assertEquals(0L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get());
            assertEquals(4, stream.pendingCommandCount());

            // Pass 3 (HAND with explicit depth clear): MUST flush prior draws BEFORE vkCmdClearAttachments
            assertTrue(coalescer.canContinue(cb, colors, 1, false, depthView, 0, 0, 1920, 1080, 1920, 1080, false, false));
            assertTrue(RenderPassCoalescer.needsFlushOnContinuation(true, false, false));
            assertEquals(4, stream.flush());
            assertEquals(1L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get());
            assertEquals(4, rec.log.size());
            coalescer.consumeContinuation();

            // Pass 3 draws + Pass 4 (GUI, no depth clear) coalesce into 2nd single flush on pass end
            assertTrue(stream.encodeDrawIndexedRaw(null, cb, 18, 1, 0, 0, 0));
            coalescer.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 1920, 1080, 1920, 1080, "HAND");
            assertTrue(coalescer.canContinue(cb, colors, 1, false, depthView, 0, 0, 1920, 1080, 1920, 1080, false, false));
            assertFalse(RenderPassCoalescer.needsFlushOnContinuation(false, false, false));
            coalescer.consumeContinuation();
            assertTrue(stream.encodeDrawIndexedRaw(null, cb, 6, 1, 0, 0, 0));
            coalescer.suspend(cb, colors, images, 1, depthView, depthImage, 0, 0, 1920, 1080, 1920, 1080, "GUI");
            assertEquals(1L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get());

            // Incompatible end -> vk2$endSuspendedRenderPass flushes stream before vkCmdEndRendering
            assertTrue(coalescer.beginEndingSuspended());
            assertEquals(2, stream.flush());
            coalescer.finishEndingSuspended();

            assertEquals(2L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get(),
                    "4 logical passes with 1 in-pass depth clear must produce only 2 FFM flushes total");
            assertEquals(6, rec.log.size());
        }
    }
}
