package org.aurora.borealium.batch;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkDrawIndexedIndirectCommand;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

final class IndirectDrawCoalescerBoundsTest {

    private static final class BoundedSpyBatch extends MultiDrawBatch {
        final int capacity;
        int putCalls;
        int maxSlotWritten = -1;

        BoundedSpyBatch(int capacity) {
            this.capacity = capacity;
        }

        @Override
        public void put(int slot, int indexCount, int baseVertex, long firstIndex) {
            if (slot < 0 || slot >= this.capacity) {
                throw new AssertionError("OOB MultiDrawBatch.put at slot " + slot + " >= " + this.capacity);
            }
            this.putCalls++;
            if (slot > this.maxSlotWritten) {
                this.maxSlotWritten = slot;
            }
            updateMaxElementCount(indexCount);
        }

        @Override
        public void draw(DrawContext context) {}

        @Override
        public void delete() {}
    }

    @Test
    void max1792SlicesIncludingOversizedTripledSlicesNeverExceeds1793SlotBatch() throws Exception {
        final int capacity = IndirectDrawCoalescer.DEFAULT_MAX_BATCH_CAPACITY;
        assertEquals(1793, capacity);

        final int totalSlices = 1792;
        final int oversizedVertices = 262_144 * 3; // 3x default 65,536-quad cap = 786,432 vertices
        final int oversizedIndices = (oversizedVertices >>> 2) * 6;

        VKIndirectDrawBatch batch = new VKIndirectDrawBatch(capacity);
        try {
            IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
            coalescer.beginBatch(batch, true, capacity);

            long cursor = 0L;
            for (int i = 0; i < totalSlices; i++) {
                // Mix oversized slices (262,144 * 3 vertices) with normal fragmented slices so
                // zero draws merge — worst-case 1:1 emission across all 1,792 region slices.
                long verts = (i % 16 == 0) ? oversizedVertices : 16L;
                coalescer.submitVertexRange(verts, cursor, 0L);
                // Add an 8-vertex gap after every slice to prevent coalescing
                cursor += verts + 8L;
            }

            int emitted = coalescer.finishBatch();
            assertEquals(totalSlices, emitted);
            assertEquals(totalSlices, batch.size);
            assertTrue(emitted <= 1792 && emitted < capacity,
                "Emitted draws must remain strictly <= 1792 < 1793, got " + emitted);
            assertEquals(totalSlices, coalescer.lastInputCount());
            assertEquals(totalSlices, coalescer.lastEmittedCount());
            assertEquals(oversizedIndices, batch.getMaxElementCount());

            Field pCommandsField = VKIndirectDrawBatch.class.getDeclaredField("pCommands");
            pCommandsField.setAccessible(true);
            long pCommands = pCommandsField.getLong(batch);

            // Verify first oversized slice (slot 0) wrote exact unsplit index count
            assertEquals(oversizedIndices, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.INDEXCOUNT));
            assertEquals(1, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.INSTANCECOUNT));
            assertEquals(0, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.VERTEXOFFSET));

            // Verify final sentinel slot 1792 was never touched (zero OOB writes)
            long sentinelSlot = pCommands + (long) (capacity - 1) * VkDrawIndexedIndirectCommand.SIZEOF;
            assertEquals(0, MemoryUtil.memGetInt(sentinelSlot + VkDrawIndexedIndirectCommand.INDEXCOUNT));
            assertEquals(1, MemoryUtil.memGetInt(sentinelSlot + VkDrawIndexedIndirectCommand.INSTANCECOUNT));
            assertEquals(0, MemoryUtil.memGetInt(sentinelSlot + VkDrawIndexedIndirectCommand.VERTEXOFFSET));
        } finally {
            batch.delete();
        }
    }

    @Test
    void overflowingCapacityThrowsIllegalStateExceptionBeforeAnyOutOfBoundsPut() {
        final int capacity = 8;
        BoundedSpyBatch spy = new BoundedSpyBatch(capacity);
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();

        coalescer.beginBatch(spy, true, capacity);
        // Submit 8 fragmented draws (each with a gap). The 8th stays pending until flushed.
        for (int i = 0; i < capacity; i++) {
            coalescer.submitVertices(4, i * 16, 0L);
        }
        // Submitting a 9th fragmented draw flushes slot 7 (valid, emittedCount -> 8), then holds 9th pending
        coalescer.submitVertices(4, capacity * 16, 0L);
        assertEquals(capacity, spy.putCalls);
        assertEquals(capacity - 1, spy.maxSlotWritten);

        // Flushing the 9th draw must throw IllegalStateException BEFORE spy.put(8, ...) runs
        IllegalStateException ex = assertThrows(IllegalStateException.class, coalescer::finishBatch);
        assertTrue(ex.getMessage().contains("MultiDrawBatch capacity overflow"),
            "Unexpected exception message: " + ex.getMessage());
        assertEquals(capacity, spy.putCalls, "put() must never be invoked at slot >= capacity");
        assertEquals(capacity - 1, spy.maxSlotWritten);
        assertEquals(capacity, spy.size);
        assertFalse(coalescer.isBatchActive(), "finishBatch() must clean up active batch state on overflow");
    }

    @Test
    void oversizedSliceOverflowThrowsImmediatelyBeforePutAndRejectsInvalidCapacity() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer(10 * 6);
        BoundedSpyBatch spy = new BoundedSpyBatch(2);

        assertThrows(IllegalArgumentException.class, () -> coalescer.beginBatch(spy, true, 0));
        assertThrows(IllegalArgumentException.class, () -> coalescer.beginBatch(spy, true, -1));

        // Pre-filled batch.size == capacity must immediately throw on first emitted draw
        spy.size = 2;
        coalescer.beginBatch(spy, true, 2);
        IllegalStateException ex = assertThrows(
            IllegalStateException.class,
            () -> coalescer.submitVertexRange(262_144L * 3L, 0L, 0L)
        );
        assertTrue(ex.getMessage().contains("MultiDrawBatch capacity overflow"));
        assertEquals(0, spy.putCalls);
        // Clean up active state cleanly (hasPending is false)
        assertEquals(2, coalescer.finishBatch());
        assertFalse(coalescer.isBatchActive());
    }
}
