package org.aurora.borealium.uma2;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
