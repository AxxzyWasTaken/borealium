package org.aurora.borealium.uma2;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenderPassStateTrackerTest {
    @Test
    void elidesRedundantPipelineVertexIndexScissorAndDescriptorBinds() {
        RenderPassStateTracker tracker = new RenderPassStateTracker();
        tracker.beginPass(0, 0, 1920, 1080);

        // Scissor matches initial render area -> elided immediately!
        assertFalse(tracker.shouldSetScissor(0, 0, 1920, 1080));
        assertTrue(tracker.shouldSetScissor(10, 20, 500, 400));
        assertFalse(tracker.shouldSetScissor(10, 20, 500, 400));
        assertTrue(tracker.shouldSetScissor(0, 0, 1920, 1080));
        assertEquals(2L, tracker.elidedScissorSets());

        // Pipeline bind + elision
        assertTrue(tracker.shouldBindPipeline(0x1001L, 0x2001L));
        assertFalse(tracker.shouldBindPipeline(0x1001L, 0x2001L));
        assertEquals(1L, tracker.elidedPipelineBinds());

        // Vertex buffer slots
        assertTrue(tracker.shouldBindVertexBuffer(0, 0x3001L, 0L));
        assertFalse(tracker.shouldBindVertexBuffer(0, 0x3001L, 0L));
        assertTrue(tracker.shouldBindVertexBuffer(0, 0x3001L, 256L)); // offset changed!
        assertTrue(tracker.shouldBindVertexBuffer(1, 0x3001L, 0L));   // different slot!
        assertEquals(1L, tracker.elidedVertexBinds());

        // Index buffer + type
        assertTrue(tracker.shouldBindIndexBuffer(0x4001L, 0));
        assertFalse(tracker.shouldBindIndexBuffer(0x4001L, 0));
        assertTrue(tracker.shouldBindIndexBuffer(0x4001L, 1)); // index type changed!
        assertEquals(1L, tracker.elidedIndexBinds());

        // Descriptors: initial layout invalidated all bindings, first updates mark dirty
        assertTrue(tracker.updateBufferBinding(0, 0x5001L, 0L, 256L));
        assertTrue(tracker.updateSamplerBinding(1, 0x6001L, 0x7001L));
        assertTrue(tracker.hasDirtyDescriptors(2));
        assertFalse(tracker.hasDirtyTexelDescriptors(2));
        tracker.markDescriptorsPushed();

        // Identical updates after push are elided completely
        assertFalse(tracker.updateBufferBinding(0, 0x5001L, 0L, 256L));
        assertFalse(tracker.updateSamplerBinding(1, 0x6001L, 0x7001L));
        assertFalse(tracker.hasDirtyDescriptors(2));
        assertEquals(2L, tracker.elidedDescriptorUpdates());
        assertEquals(1L, tracker.elidedDescriptorPushes());

        // Updating only binding 1 sets only bit 1 dirty
        assertTrue(tracker.updateSamplerBinding(1, 0x6002L, 0x7001L));
        assertEquals(0b10L, tracker.dirtyBindingMask(2));
        assertFalse(tracker.hasDirtyTexelDescriptors(2));

        // Updating texel buffer binding sets texelDirtyMask so sgvulkanite hook path runs
        assertTrue(tracker.updateTexelBinding(2, 0x8001L, 0L, 1024L));
        assertTrue(tracker.hasDirtyTexelDescriptors(3));
    }

    @Test
    void invalidatesCompletelyOnPassBoundaryAndExternalHook() {
        RenderPassStateTracker tracker = new RenderPassStateTracker();
        tracker.beginPass(0, 0, 1280, 720);
        assertTrue(tracker.shouldBindPipeline(0x1001L, 0x2001L));
        assertTrue(tracker.shouldBindVertexBuffer(0, 0x3001L, 0L));
        assertTrue(tracker.shouldBindIndexBuffer(0x4001L, 0));
        assertTrue(tracker.updateBufferBinding(0, 0x5001L, 0L, 64L));
        tracker.markDescriptorsPushed();

        // Simulate external raw CB hook (e.g., sgvulkanite Vitrail draw)
        tracker.invalidateAll();
        assertFalse(tracker.isScissorValid());
        assertTrue(tracker.shouldBindPipeline(0x1001L, 0x2001L));
        assertTrue(tracker.shouldBindVertexBuffer(0, 0x3001L, 0L));
        assertTrue(tracker.shouldBindIndexBuffer(0x4001L, 0));
        assertTrue(tracker.shouldSetScissor(0, 0, 1280, 720));
        assertTrue(tracker.hasDirtyDescriptors(1));

        // Simulate new render pass begin
        tracker.markDescriptorsPushed();
        tracker.beginPass(0, 0, 800, 600);
        assertTrue(tracker.shouldBindPipeline(0x1001L, 0x2001L));
        assertTrue(tracker.shouldBindVertexBuffer(0, 0x3001L, 0L));
        assertTrue(tracker.shouldBindIndexBuffer(0x4001L, 0));
        assertFalse(tracker.shouldSetScissor(0, 0, 800, 600));
        assertTrue(tracker.shouldSetScissor(0, 0, 1280, 720));
    }

    @Test
    void contrastingAlternatingStateWorkloadHasZeroFalseElisions() {
        RenderPassStateTracker tracker = new RenderPassStateTracker();
        tracker.beginPass(0, 0, 1920, 1080);

        for (int i = 0; i < 200; i++) {
            long pipe = (i & 1) == 0 ? 0x1001L : 0x1002L;
            long layout = (i & 1) == 0 ? 0x2001L : 0x2002L;
            long vb = (i & 1) == 0 ? 0x3001L : 0x3002L;
            long ib = (i & 1) == 0 ? 0x4001L : 0x4002L;
            int sx = (i & 1) == 0 ? 10 : 20;

            assertTrue(tracker.shouldBindPipeline(pipe, layout), "alternating pipeline must never be elided");
            assertTrue(tracker.shouldBindVertexBuffer(0, vb, 0L), "alternating VB must never be elided");
            assertTrue(tracker.shouldBindIndexBuffer(ib, 0), "alternating IB must never be elided");
            assertTrue(tracker.shouldSetScissor(sx, 0, 100, 100), "alternating scissor must never be elided");
            assertTrue(tracker.hasDirtyDescriptors(2), "layout switch must dirty descriptors");
            tracker.markDescriptorsPushed();
        }
        assertEquals(0L, tracker.elidedPipelineBinds());
        assertEquals(0L, tracker.elidedVertexBinds());
        assertEquals(0L, tracker.elidedIndexBinds());
        assertEquals(0L, tracker.elidedScissorSets());
    }

    @Test
    void resetMatchesFreshInstanceBitForBitAcrossRepeatedPasses() {
        RenderPassStateTracker pooled = new RenderPassStateTracker();

        // Heavily dirty every single slot, counter, and overflow flag across multiple passes
        for (int pass = 0; pass < 4; pass++) {
            pooled.beginPass(pass * 10, pass * 5, 1920 - pass * 10, 1080 - pass * 5);
            assertTrue(pooled.shouldBindPipeline(0x1000L + pass, 0x2000L + pass));
            assertFalse(pooled.shouldBindPipeline(0x1000L + pass, 0x2000L + pass));
            for (int slot = 0; slot < RenderPassStateTracker.MAX_VERTEX_SLOTS; slot++) {
                assertTrue(pooled.shouldBindVertexBuffer(slot, 0x3000L + slot, slot * 64L));
                assertFalse(pooled.shouldBindVertexBuffer(slot, 0x3000L + slot, slot * 64L));
            }
            assertTrue(pooled.shouldBindIndexBuffer(0x4000L + pass, pass & 1));
            assertFalse(pooled.shouldBindIndexBuffer(0x4000L + pass, pass & 1));
            assertTrue(pooled.shouldSetScissor(5, 6, 700, 500));
            assertFalse(pooled.shouldSetScissor(5, 6, 700, 500));
            for (int b = 0; b < RenderPassStateTracker.MAX_TRACKED_BINDINGS; b++) {
                int kind = b % 3;
                if (kind == 0) {
                    assertTrue(pooled.updateBufferBinding(b, 0x5000L + b, b * 16L, 256L));
                } else if (kind == 1) {
                    assertTrue(pooled.updateSamplerBinding(b, 0x6000L + b, 0x7000L + b));
                } else {
                    assertTrue(pooled.updateTexelBinding(b, 0x8000L + b, b * 32L, 512L));
                }
            }
            // Trigger overflowDirty too
            assertTrue(pooled.updateBufferBinding(RenderPassStateTracker.MAX_TRACKED_BINDINGS, 0x9999L, 0L, 64L));
            assertTrue(pooled.hasDirtyDescriptors(RenderPassStateTracker.MAX_TRACKED_BINDINGS));
            assertTrue(pooled.hasDirtyTexelDescriptors(RenderPassStateTracker.MAX_TRACKED_BINDINGS));
            pooled.markDescriptorsPushed();
            assertFalse(pooled.updateBufferBinding(0, 0x5000L, 0L, 256L));
            assertFalse(pooled.hasDirtyDescriptors(1));

            // Now reset pooled tracker and compare EVERY observable property and state transition
            // against a brand-new instance!
            pooled.reset();
            RenderPassStateTracker fresh = new RenderPassStateTracker();

            assertEquals(fresh.boundPipeline(), pooled.boundPipeline());
            assertEquals(fresh.boundPipelineLayout(), pooled.boundPipelineLayout());
            assertEquals(fresh.boundIndexBuffer(), pooled.boundIndexBuffer());
            assertEquals(fresh.boundIndexType(), pooled.boundIndexType());
            assertEquals(fresh.isScissorValid(), pooled.isScissorValid());
            assertEquals(fresh.elidedPipelineBinds(), pooled.elidedPipelineBinds());
            assertEquals(fresh.elidedVertexBinds(), pooled.elidedVertexBinds());
            assertEquals(fresh.elidedIndexBinds(), pooled.elidedIndexBinds());
            assertEquals(fresh.elidedScissorSets(), pooled.elidedScissorSets());
            assertEquals(fresh.elidedDescriptorUpdates(), pooled.elidedDescriptorUpdates());
            assertEquals(fresh.elidedDescriptorPushes(), pooled.elidedDescriptorPushes());
            assertEquals(fresh.dirtyBindingMask(64), pooled.dirtyBindingMask(64));
            assertEquals(fresh.hasDirtyDescriptors(64), pooled.hasDirtyDescriptors(64));
            assertEquals(fresh.hasDirtyTexelDescriptors(64), pooled.hasDirtyTexelDescriptors(64));

            // Re-run identical command sequence on both fresh and reset pooled tracker; every
            // return value must match bit-for-bit!
            pooled.beginPass(0, 0, 1920, 1080);
            fresh.beginPass(0, 0, 1920, 1080);
            assertEquals(fresh.shouldSetScissor(0, 0, 1920, 1080), pooled.shouldSetScissor(0, 0, 1920, 1080));
            assertEquals(fresh.shouldSetScissor(5, 6, 700, 500), pooled.shouldSetScissor(5, 6, 700, 500));
            assertEquals(fresh.shouldBindPipeline(0x1000L + pass, 0x2000L + pass),
                    pooled.shouldBindPipeline(0x1000L + pass, 0x2000L + pass));
            for (int slot = 0; slot < RenderPassStateTracker.MAX_VERTEX_SLOTS; slot++) {
                assertEquals(
                        fresh.shouldBindVertexBuffer(slot, 0x3000L + slot, slot * 64L),
                        pooled.shouldBindVertexBuffer(slot, 0x3000L + slot, slot * 64L));
            }
            assertEquals(fresh.shouldBindIndexBuffer(0x4000L + pass, pass & 1),
                    pooled.shouldBindIndexBuffer(0x4000L + pass, pass & 1));
            for (int b = 0; b < RenderPassStateTracker.MAX_TRACKED_BINDINGS; b++) {
                int kind = b % 3;
                if (kind == 0) {
                    assertEquals(fresh.updateBufferBinding(b, 0x5000L + b, b * 16L, 256L),
                            pooled.updateBufferBinding(b, 0x5000L + b, b * 16L, 256L));
                } else if (kind == 1) {
                    assertEquals(fresh.updateSamplerBinding(b, 0x6000L + b, 0x7000L + b),
                            pooled.updateSamplerBinding(b, 0x6000L + b, 0x7000L + b));
                } else {
                    assertEquals(fresh.updateTexelBinding(b, 0x8000L + b, b * 32L, 512L),
                            pooled.updateTexelBinding(b, 0x8000L + b, b * 32L, 512L));
                }
            }
            assertEquals(fresh.dirtyBindingMask(64), pooled.dirtyBindingMask(64));
            assertEquals(fresh.hasDirtyDescriptors(64), pooled.hasDirtyDescriptors(64));
            assertEquals(fresh.hasDirtyTexelDescriptors(64), pooled.hasDirtyTexelDescriptors(64));
        }
    }

    @Test
    void singleSlotPoolReusesTrackerAndFallsBackSafelyOnNestedPasses() {
        RenderPassStateTracker.SingleSlotPool pool = new RenderPassStateTracker.SingleSlotPool();
        assertFalse(pool.isInUse());

        // Pass 1 borrows the pooled slot
        RenderPassStateTracker outer = pool.borrow();
        assertTrue(pool.isInUse());
        outer.beginPass(0, 0, 1280, 720);
        assertTrue(outer.shouldBindPipeline(0xAAAAL, 0xBBBBL));

        // Unexpected nested pass while outer is still active -> falls back to fresh instance
        RenderPassStateTracker nested = pool.borrow();
        assertNotSame(outer, nested, "Nested borrow while inUse must allocate a fresh fallback tracker");
        assertTrue(pool.isInUse());
        nested.beginPass(0, 0, 640, 480);
        assertTrue(nested.shouldBindPipeline(0xCCCCL, 0xDDDDL));
        assertEquals(0xAAAAL, outer.boundPipeline(), "Nested pass must not mutate outer pooled tracker");

        // Releasing nested fallback must NOT reset or unlock outer's pooled slot
        pool.release(nested);
        assertTrue(pool.isInUse(), "Releasing fallback tracker must keep pooled slot locked for outer pass");
        assertEquals(0xAAAAL, outer.boundPipeline());

        // Releasing null is a safe no-op
        pool.release(null);
        assertTrue(pool.isInUse());

        // Releasing outer resets and unlocks the pooled slot
        pool.release(outer);
        assertFalse(pool.isInUse());
        assertEquals(0L, outer.boundPipeline(), "Release must reset pooled tracker state");

        // Next sequential pass reuses the exact same pooled instance (zero allocations)
        RenderPassStateTracker reused = pool.borrow();
        assertSame(outer, reused, "Sequential pass after release must reuse exact pooled instance");
        assertTrue(pool.isInUse());

        // Force-reset recovery (e.g. encoder reset after an aborted pass)
        reused.shouldBindPipeline(0xEEEEL, 0xFFFFL);
        pool.forceReset();
        assertFalse(pool.isInUse());
        assertEquals(0L, reused.boundPipeline());
        assertSame(outer, pool.borrow());
    }
}
