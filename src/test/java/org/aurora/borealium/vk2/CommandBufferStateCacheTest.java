package org.aurora.borealium.vk2;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and adversarial contrasting-workload tests for {@link CommandBufferStateCache}
 * and {@link RenderPassUniformListPool}.
 */
class CommandBufferStateCacheTest {

    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
        RenderPassUniformListPool.clearLocal();
    }

    @AfterEach
    void tearDown() {
        RenderPassUniformListPool.clearLocal();
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    @Test
    void elidesRedundantCrossPassViewportScissorPipelineVbIbAndDescriptors() {
        CommandBufferStateCache cache = new CommandBufferStateCache();
        long cb1 = 0x1000L;

        // First pass emits everything
        assertTrue(cache.shouldSetViewport(cb1, 0f, 0f, 3456f, 2234f, 0f, 1f));
        assertTrue(cache.shouldSetScissor(cb1, 0, 0, 3456, 2234));
        assertTrue(cache.shouldBindGraphicsPipeline(cb1, 0xA1L));
        assertTrue(cache.shouldBindVertexBuffer(cb1, 0, 0xB1L, 0L));
        assertTrue(cache.shouldBindIndexBuffer(cb1, 0xC1L, 0L, 0));

        // Second pass on SAME command buffer elides all identical dynamic/bound state
        assertFalse(cache.shouldSetViewport(cb1, 0f, 0f, 3456f, 2234f, 0f, 1f));
        assertFalse(cache.shouldSetScissor(cb1, 0, 0, 3456, 2234));
        assertFalse(cache.shouldBindGraphicsPipeline(cb1, 0xA1L));
        assertFalse(cache.shouldBindVertexBuffer(cb1, 0, 0xB1L, 0L));
        assertFalse(cache.shouldBindIndexBuffer(cb1, 0xC1L, 0L, 0));
        assertEquals(5L, VulkanFastPathConfig.STAT_CB_STATE_ELIDED.get());

        // -0.0f vs +0.0f float-bit exactness
        assertTrue(cache.shouldSetViewport(cb1, -0.0f, 0f, 3456f, 2234f, 0f, 1f));

        // Descriptor diffing across passes with same layout
        cache.prepareDescriptorDiff(cb1, 0x777L);
        assertTrue(cache.isUniformBufferChanged(0, 0x10L, 0L, 256L));
        assertTrue(cache.isSamplerChanged(1, 0x20L, 0x30L, 1));
        cache.recordUniformBuffer(0, 0x10L, 0L, 256L);
        cache.recordSampler(1, 0x20L, 0x30L, 1);

        cache.prepareDescriptorDiff(cb1, 0x777L);
        assertFalse(cache.isUniformBufferChanged(0, 0x10L, 0L, 256L));
        assertFalse(cache.isSamplerChanged(1, 0x20L, 0x30L, 1));
        assertTrue(cache.isUniformBufferChanged(0, 0x10L, 256L, 256L));

        // Distinct VkPipelineLayout conservatively invalidates descriptor cache
        cache.prepareDescriptorDiff(cb1, 0x888L);
        assertTrue(cache.isUniformBufferChanged(0, 0x10L, 0L, 256L));
        assertTrue(cache.isSamplerChanged(1, 0x20L, 0x30L, 1));

        // New VkCommandBuffer resets ALL cached state automatically
        long cb2 = 0x2000L;
        assertTrue(cache.shouldSetViewport(cb2, -0.0f, 0f, 3456f, 2234f, 0f, 1f));
        assertTrue(cache.shouldSetScissor(cb2, 0, 0, 3456, 2234));
        assertTrue(cache.shouldBindGraphicsPipeline(cb2, 0xA1L));
        assertTrue(cache.shouldBindVertexBuffer(cb2, 0, 0xB1L, 0L));
        assertTrue(cache.shouldBindIndexBuffer(cb2, 0xC1L, 0L, 0));
    }

    @Test
    void disablingCrossPassStateCacheAtRuntimeInvalidatesStaleState() {
        CommandBufferStateCache cache = new CommandBufferStateCache();
        long cb = 0x3000L;
        assertTrue(cache.shouldBindGraphicsPipeline(cb, 100L));
        assertFalse(cache.shouldBindGraphicsPipeline(cb, 100L));

        VulkanFastPathConfig.crossPassStateCache = false;
        assertTrue(cache.shouldBindGraphicsPipeline(cb, 100L));

        // Re-enabling must NOT mistakenly assume 100L is still bound after disabled mutations
        VulkanFastPathConfig.crossPassStateCache = true;
        assertTrue(cache.shouldBindGraphicsPipeline(cb, 100L));
        assertFalse(cache.shouldBindGraphicsPipeline(cb, 100L));
    }

    @Test
    void adversarialPipelineAndDescriptorThrashingOscillationNeverFalseHits() {
        CommandBufferStateCache cache = new CommandBufferStateCache();
        long cb = 0x4000L;

        // Worst-case contrasting workload: 1,000 alternating A <-> B draws across 2 layouts & 2 pipelines
        for (int i = 0; i < 1000; i++) {
            long pipe = (i & 1) == 0 ? 0x111L : 0x222L;
            long layout = (i & 1) == 0 ? 0xAAAL : 0xBBBL;
            long vb = (i & 1) == 0 ? 0x1000L : 0x2000L;
            long ubo = (i & 1) == 0 ? 0x3000L : 0x4000L;
            long tex = (i & 1) == 0 ? 0x5000L : 0x6000L;

            assertTrue(cache.shouldBindGraphicsPipeline(cb, pipe), "Must bind alternating pipeline at " + i);
            assertTrue(cache.shouldBindVertexBuffer(cb, 0, vb, i * 16L), "Must bind alternating VB at " + i);
            cache.prepareDescriptorDiff(cb, layout);
            assertTrue(cache.isUniformBufferChanged(0, ubo, 0L, 64L), "Layout switch must dirty UBO at " + i);
            assertTrue(cache.isSamplerChanged(1, 0x99L, tex, 1), "Layout switch must dirty sampler at " + i);
            cache.recordUniformBuffer(0, ubo, 0L, 64L);
            cache.recordSampler(1, 0x99L, tex, 1);
        }
        assertEquals(0L, VulkanFastPathConfig.STAT_CB_STATE_ELIDED.get());
    }

    @Test
    void uniformListPoolReusesClearsAndRespectsCaps() {
        ReferenceArrayList<Object> list1 = RenderPassUniformListPool.borrow();
        list1.add("ubo0");
        list1.add("tex1");
        RenderPassUniformListPool.recycle(list1);

        ReferenceArrayList<Object> list2 = RenderPassUniformListPool.borrow();
        assertSame(list1, list2, "Pool should return recycled ReferenceArrayList instance");
        assertTrue(list2.isEmpty(), "Recycled list must be cleared");

        // Oversized list (>128 elements) must be cleared and dropped instead of retained
        ReferenceArrayList<Object> huge = new ReferenceArrayList<>(200);
        for (int i = 0; i < 150; i++) {
            huge.add(i);
        }
        RenderPassUniformListPool.recycle(huge);
        assertTrue(huge.isEmpty());
        assertNotSame(huge, RenderPassUniformListPool.borrow());
    }

    @Test
    void tracksAndElidesTexelBufferBindingsAcrossPassesAndOscillation() {
        CommandBufferStateCache cache = new CommandBufferStateCache();
        long cb1 = 0x6000L;
        long layout1 = 0xCAFE1L;

        cache.prepareDescriptorDiff(cb1, layout1);
        assertTrue(cache.isTexelBufferChanged(4, 0x7E01L));
        cache.recordTexelBuffer(4, 0x7E01L);

        // Same view across consecutive passes elides
        cache.prepareDescriptorDiff(cb1, layout1);
        assertFalse(cache.isTexelBufferChanged(4, 0x7E01L));

        // Different view handle dirties binding
        assertTrue(cache.isTexelBufferChanged(4, 0x7E02L));

        // Null view handle (0L) never elides and never pollutes cached slot
        assertTrue(cache.isTexelBufferChanged(4, 0L));
        cache.recordTexelBuffer(4, 0L);
        assertFalse(cache.isTexelBufferChanged(4, 0x7E01L));

        // Descriptor kind switch on same binding dirties cleanly
        assertTrue(cache.isUniformBufferChanged(4, 0x7E01L, 0L, 0L));
        cache.recordUniformBuffer(4, 0x7E01L, 0L, 64L);
        assertTrue(cache.isTexelBufferChanged(4, 0x7E01L));
        cache.recordTexelBuffer(4, 0x7E01L);
        assertFalse(cache.isTexelBufferChanged(4, 0x7E01L));

        // Layout switch invalidates texel buffer slot
        cache.prepareDescriptorDiff(cb1, 0xCAFE2L);
        assertTrue(cache.isTexelBufferChanged(4, 0x7E01L));
        cache.recordTexelBuffer(4, 0x7E01L);

        // Command buffer switch invalidates texel buffer slot
        cache.prepareDescriptorDiff(0x7000L, 0xCAFE2L);
        assertTrue(cache.isTexelBufferChanged(4, 0x7E01L));

        // Adversarial contrasting workload: 500 alternating texel buffer views never false-hit
        for (int i = 0; i < 500; i++) {
            long view = (i & 1) == 0 ? 0x7E10L : 0x7E20L;
            assertTrue(cache.isTexelBufferChanged(4, view), "Oscillating texel view must dirty at " + i);
            cache.recordTexelBuffer(4, view);
        }
    }
}
