package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 6B Cause #2: race-free UMA ring-sliced direct buffer uploads
 * ({@link DirectUmaUploads} and {@link DirectUmaSlotRing}).
 */
final class DirectUmaUploadsTest {

    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        DirectUmaUploads.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        DirectUmaUploads.resetForTesting();
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    @Test
    void policyDefaultsToMode2OnlyAndRespectsExplicitFlag() {
        for (String unset : new String[] {null, "", "  "}) {
            assertTrue(DirectUmaUploads.isConfigured(unset, true, true), "Mode 2 default ON");
            assertFalse(DirectUmaUploads.isConfigured(unset, true, false), "Mode 1 default OFF");
            assertFalse(DirectUmaUploads.isConfigured(unset, false, false), "Standalone default OFF");
        }
        assertFalse(DirectUmaUploads.isConfigured("false", true, true), "Explicit false disables Mode 2 for A/B");
        assertTrue(DirectUmaUploads.isConfigured("true", false, false), "Explicit true enables standalone");
        assertFalse(DirectUmaUploads.isConfigured("true", true, false), "Mode 1 never enables direct UMA uploads");
        assertFalse(DirectUmaUploads.isConfigured("on", true, true));

        DirectUmaUploads.setConfiguredForTesting(true);
        DirectUmaUploads.setSafeUmaOverrideForTesting(false);
        assertFalse(DirectUmaUploads.isActive(), "Must stay inactive on non-UMA GPUs");
        DirectUmaUploads.setSafeUmaOverrideForTesting(true);
        assertTrue(DirectUmaUploads.isActive());

        DirectUmaUploads.recordDirectUpload();
        DirectUmaUploads.recordDirectUpload();
        assertEquals("umaDirect=ON (2, fallbacks=0)", DirectUmaUploads.statusText());

        DirectUmaUploads.recordRingExhaustion();
        assertEquals(1L, DirectUmaUploads.ringExhaustions());
        assertEquals(1L, DirectUmaUploads.fallbacks());
        assertEquals("umaDirect=ON (2, fallbacks=1)", DirectUmaUploads.statusText());

        VulkanFastPathConfig.directUmaUploads = false;
        assertFalse(DirectUmaUploads.isActive());
        assertEquals("umaDirect=off", DirectUmaUploads.statusText());
    }

    @Test
    void eligibilityFiltersSizeAndUsageFlagsStrictly() {
        int uboCopyDst = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST;
        int vbCopyDst = GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST;
        int ibCopyDst = GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST;
        int texelCopyDst = GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST;
        int modelInstancingUsage =
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST;
        assertEquals(296, modelInstancingUsage, "ModelInstancing usage mask must match 296");

        assertTrue(DirectUmaUploads.isEligibleBuffer(uboCopyDst, 1));
        assertTrue(DirectUmaUploads.isEligibleBuffer(uboCopyDst, 256));
        assertTrue(DirectUmaUploads.isEligibleBuffer(vbCopyDst, 4096));
        assertTrue(DirectUmaUploads.isEligibleBuffer(ibCopyDst, DirectUmaUploads.MAX_DIRECT_BYTES));
        assertEquals(128L * 1024L, DirectUmaUploads.MAX_DIRECT_BYTES);

        // USAGE_UNIFORM_TEXEL_BUFFER enabled by default (including ModelInstancing usage = 296)
        assertTrue(DirectUmaUploads.isTexelBuffersEnabled(null));
        assertTrue(DirectUmaUploads.isTexelBuffersEnabled(""));
        assertTrue(DirectUmaUploads.isTexelBuffersEnabled("true"));
        assertFalse(DirectUmaUploads.isTexelBuffersEnabled("false"));
        assertFalse(DirectUmaUploads.isTexelBuffersEnabled(" FALSE "));
        assertTrue(DirectUmaUploads.isEligibleBuffer(texelCopyDst, 4096));
        assertTrue(DirectUmaUploads.isEligibleBuffer(modelInstancingUsage, 7300));
        assertTrue(DirectUmaUploads.isEligibleBuffer(modelInstancingUsage, DirectUmaUploads.MAX_DIRECT_BYTES));

        // -Dborealium.directUmaTexelBuffers=false disables BOTH pure texel (264) and combined (296)
        DirectUmaUploads.setTexelBuffersEnabledForTesting(false);
        assertFalse(DirectUmaUploads.isTexelBuffersEnabled());
        assertFalse(DirectUmaUploads.isEligibleBuffer(texelCopyDst, 4096));
        assertFalse(DirectUmaUploads.isEligibleBuffer(modelInstancingUsage, 7300));
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, 256));
        assertTrue(DirectUmaUploads.isEligibleBuffer(uboCopyDst, 256), "UBO remains eligible when texel gate is off");
        assertTrue(DirectUmaUploads.isEligibleBuffer(vbCopyDst, 4096), "Plain VB remains eligible when texel gate is off");
        DirectUmaUploads.setTexelBuffersEnabledForTesting(true);

        // Size bounds
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst, 0));
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst, -16));
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst, DirectUmaUploads.MAX_DIRECT_BYTES + 1));

        // Must have COPY_DST + a supported bind usage
        assertFalse(DirectUmaUploads.isEligibleBuffer(GpuBuffer.USAGE_UNIFORM, 256));
        assertFalse(DirectUmaUploads.isEligibleBuffer(GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, 256));
        assertFalse(DirectUmaUploads.isEligibleBuffer(GpuBuffer.USAGE_COPY_DST, 256));

        // Disallowed usages (mappable, copy_src, indirect parameters)
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst | GpuBuffer.USAGE_MAP_READ, 256));
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst | GpuBuffer.USAGE_MAP_WRITE, 256));
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst | GpuBuffer.USAGE_COPY_SRC, 256));
        assertFalse(DirectUmaUploads.isEligibleBuffer(uboCopyDst | GpuBuffer.USAGE_INDIRECT_PARAMETERS, 256));
        assertFalse(DirectUmaUploads.isEligibleBuffer(modelInstancingUsage | GpuBuffer.USAGE_MAP_WRITE, 4096));

        // VkBufferUsageFlags mapping includes TRANSFER_SRC and UNIFORM_TEXEL_BUFFER_BIT
        int vkUbo = DirectUmaUploads.toVkBufferUsageFlags(uboCopyDst);
        assertNotEquals(0, vkUbo & VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
        assertNotEquals(0, vkUbo & VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        assertEquals(0, vkUbo & VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        assertEquals(0, vkUbo & VK10.VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT);

        int vkInstancing = DirectUmaUploads.toVkBufferUsageFlags(modelInstancingUsage);
        assertNotEquals(0, vkInstancing & VK10.VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT);
        assertNotEquals(0, vkInstancing & VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        assertNotEquals(0, vkInstancing & VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        assertEquals(0, vkInstancing & VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
    }

    @Test
    void slotAlignmentStrideAndCountSatisfyDeviceLimits() {
        assertEquals(256L, DirectUmaUploads.computeSlotAlignment(0L));
        assertEquals(256L, DirectUmaUploads.computeSlotAlignment(64L));
        assertEquals(256L, DirectUmaUploads.computeSlotAlignment(256L));
        assertEquals(512L, DirectUmaUploads.computeSlotAlignment(512L));
        assertEquals(512L, DirectUmaUploads.computeSlotAlignment(300L));

        // minTexelBufferOffsetAlignment dominance + power-of-two rounding
        assertEquals(256L, DirectUmaUploads.computeSlotAlignment(64L, 16L));
        assertEquals(512L, DirectUmaUploads.computeSlotAlignment(64L, 512L));
        assertEquals(1024L, DirectUmaUploads.computeSlotAlignment(256L, 600L));
        assertEquals(1024L, DirectUmaUploads.computeSlotAlignment(1024L, 256L));

        assertEquals(256L, DirectUmaUploads.computeSlotStride(16L, 64L));
        assertEquals(512L, DirectUmaUploads.computeSlotStride(300L, 256L));
        assertEquals(1024L, DirectUmaUploads.computeSlotStride(600L, 512L));
        assertEquals(1024L, DirectUmaUploads.computeSlotStride(300L, 64L, 1024L));
        assertEquals(2048L, DirectUmaUploads.computeSlotStride(1200L, 256L, 600L));

        assertEquals(16, DirectUmaUploads.computeSlotCount(256L));
        assertEquals(16, DirectUmaUploads.computeSlotCount(4096L));
        assertEquals(12, DirectUmaUploads.computeSlotCount(8192L));
        assertEquals(12, DirectUmaUploads.computeSlotCount(16384L));
        assertEquals(8, DirectUmaUploads.computeSlotCount(16385L));
        assertEquals(8, DirectUmaUploads.computeSlotCount(65536L));
        assertEquals(8, DirectUmaUploads.computeSlotCount(131072L));
    }

    @Test
    void eightSlotMediumLargeRingSustainsTwoToThreeWritesPerFrameAcrossThreeFramesInFlightWithZeroFallbacks() {
        final long bufSize = 65536L;
        final long stride = DirectUmaUploads.computeSlotStride(bufSize, 256L, 256L);
        final int slots = DirectUmaUploads.computeSlotCount(bufSize);
        assertEquals(8, slots);

        long mem = MemoryUtil.nmemCalloc(slots, stride);
        try {
            DirectUmaSlotRing ring = new DirectUmaSlotRing(0xBEEF0088L, 0L, mem, bufSize, stride, slots);
            ByteBuffer payload = filledDirectBuffer(4096, (byte) 0x5C);

            // Simulate 50 steady frames with 3 frames in flight (completed = submit - 3)
            // and 2 writes/frame (plus every 3rd frame bursting to 3 writes/frame: 2+2+3 = 7 <= 8 slots!).
            int fallbacks = 0;
            for (long submit = 1; submit <= 50; submit++) {
                long completed = Math.max(0L, submit - 3L);
                int writesThisFrame = (submit % 3 == 0) ? 3 : 2;
                for (int w = 0; w < writesThisFrame; w++) {
                    if (!ring.writePrefix(payload, submit, completed)) {
                        fallbacks++;
                    } else {
                        ring.markBound(submit);
                    }
                }
            }
            assertEquals(0, fallbacks, "8-slot ring must handle 2-3 writes/frame across 3 in-flight frames with 0 fallbacks");
        } finally {
            MemoryUtil.nmemFree(mem);
        }

        // Also verify 12-slot ring for (4 KiB, 16 KiB] sustains 4 writes/frame across 3 frames in flight (4*3 = 12)
        final long medSize = 12288L;
        final long medStride = DirectUmaUploads.computeSlotStride(medSize, 256L, 256L);
        final int medSlots = DirectUmaUploads.computeSlotCount(medSize);
        assertEquals(12, medSlots);
        long medMem = MemoryUtil.nmemCalloc(medSlots, medStride);
        try {
            DirectUmaSlotRing medRing = new DirectUmaSlotRing(0xBEEF0089L, 0L, medMem, medSize, medStride, medSlots);
            ByteBuffer payload = filledDirectBuffer(1024, (byte) 0x3A);
            int fallbacks = 0;
            for (long submit = 1; submit <= 40; submit++) {
                long completed = Math.max(0L, submit - 3L);
                for (int w = 0; w < 4; w++) {
                    if (!medRing.writePrefix(payload, submit, completed)) {
                        fallbacks++;
                    } else {
                        medRing.markBound(submit);
                    }
                }
            }
            assertEquals(0, fallbacks, "12-slot ring must handle 4 writes/frame across 3 in-flight frames with 0 fallbacks");
        } finally {
            MemoryUtil.nmemFree(medMem);
        }
    }

    @Test
    void ringEnforcesCrossFrameAndIntraFrameSafetyWithoutOverwritingInFlightSlots() {
        final long bufSize = 64L;
        final long stride = 256L;
        final int slots = 4;
        long mem = MemoryUtil.nmemCalloc(slots, stride);
        try {
            DirectUmaSlotRing ring = new DirectUmaSlotRing(0xBEEF0001L, 0L, mem, bufSize, stride, slots);
            assertFalse(ring.isActive());

            // Submit 1 (completed = 0): two writes in the SAME submit (Pass 1 & Pass 2) must get distinct slots!
            ByteBuffer pass1Data = filledDirectBuffer((int) bufSize, (byte) 0x11);
            pass1Data.position(0);
            assertTrue(ring.writeFull(pass1Data, 1L, 0L));
            assertEquals(0, pass1Data.position(), "ByteBuffer position must be preserved");
            assertEquals(bufSize, pass1Data.remaining(), "ByteBuffer limit must be preserved");
            int slotPass1 = ring.activeSlot();
            assertEquals(0, slotPass1);
            assertEquals(0L, ring.activeOffset());

            ByteBuffer pass2Data = filledHeapBuffer((int) bufSize, (byte) 0x22);
            assertTrue(ring.writeFull(pass2Data, 1L, 0L));
            assertEquals(0, pass2Data.position(), "Heap ByteBuffer position must be preserved");
            int slotPass2 = ring.activeSlot();
            assertNotEquals(slotPass1, slotPass2, "Intra-frame overwrite MUST use a distinct slot");
            assertEquals(stride, ring.activeOffset());

            // Verify Pass 1's slot is STILL 0x11 intact!
            assertSlotFilled(mem, slotPass1, stride, bufSize, (byte) 0x11);
            assertSlotFilled(mem, slotPass2, stride, bufSize, (byte) 0x22);

            // Submit 2 & 3 (completed still 0): consume remaining 2 slots
            assertTrue(ring.writeFull(filledDirectBuffer((int) bufSize, (byte) 0x33), 2L, 0L));
            assertEquals(2, ring.activeSlot());
            assertTrue(ring.writeFull(filledDirectBuffer((int) bufSize, (byte) 0x44), 3L, 0L));
            assertEquals(3, ring.activeSlot());

            // All 4 slots now belong to submits 1..3 while completed == 0 -> must refuse to overwrite!
            assertFalse(ring.writeFull(filledDirectBuffer((int) bufSize, (byte) 0x55), 3L, 0L));
            assertSlotFilled(mem, 0, stride, bufSize, (byte) 0x11);

            // Once submit 1 completes (completed = 1), slots 0 and 1 become safely reusable on submit 4!
            assertTrue(ring.writeFull(filledDirectBuffer((int) bufSize, (byte) 0x55), 4L, 1L));
            assertEquals(0, ring.activeSlot());
            assertSlotFilled(mem, 0, stride, bufSize, (byte) 0x55);
            // Submits 2 & 3 slots are still untouched
            assertSlotFilled(mem, 2, stride, bufSize, (byte) 0x33);
            assertSlotFilled(mem, 3, stride, bufSize, (byte) 0x44);
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void persistentUnchangedBufferStaysPinnedAcrossFramesViaMarkBound() {
        final long bufSize = 64L;
        final long stride = 256L;
        final int slots = 2;
        long mem = MemoryUtil.nmemCalloc(slots, stride);
        try {
            DirectUmaSlotRing ring = new DirectUmaSlotRing(0xBEEF0002L, 0L, mem, bufSize, stride, slots);

            // Frame 1: write projection matrix to slot 0
            assertTrue(ring.writeFull(filledHeapBuffer((int) bufSize, (byte) 0xAA), 1L, 0L));
            assertEquals(0, ring.activeSlot());

            // Frame 2..5: NO write, but render pass binds slot 0 each frame -> markBound pins slot 0!
            ring.markBound(2L);
            ring.markBound(3L);
            ring.markBound(4L);
            ring.markBound(5L);
            assertEquals(5L, ring.slotLastSubmit(0));

            // Frame 6 (completed = 4): camera moves, writes new projection -> slot 0 is STILL in flight
            // for submit 5 (> completed 4), so ring MUST pick slot 1 and leave slot 0 intact!
            assertTrue(ring.writeFull(filledHeapBuffer((int) bufSize, (byte) 0xBB), 6L, 4L));
            assertEquals(1, ring.activeSlot());
            assertSlotFilled(mem, 0, stride, bufSize, (byte) 0xAA);
            assertSlotFilled(mem, 1, stride, bufSize, (byte) 0xBB);

            // Another write in submit 6 while completed is still 4: both slots busy (5 and 6 > 4) -> false!
            assertFalse(ring.writeFull(filledHeapBuffer((int) bufSize, (byte) 0xCC), 6L, 4L));

            // Once submit 5 completes (completed = 5), slot 0 is safely reclaimed on submit 7!
            assertTrue(ring.writeFull(filledHeapBuffer((int) bufSize, (byte) 0xCC), 7L, 5L));
            assertEquals(0, ring.activeSlot());
            assertSlotFilled(mem, 0, stride, bufSize, (byte) 0xCC);
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void partialWriteClonesActiveSlotAndOverlaysRangeWithoutMutatingPreviousSlot() {
        final long bufSize = 64L;
        final long stride = 256L;
        final int slots = 3;
        long mem = MemoryUtil.nmemCalloc(slots, stride);
        try {
            DirectUmaSlotRing ring = new DirectUmaSlotRing(0xBEEF0003L, 0L, mem, bufSize, stride, slots);

            // Partial write on inactive ring must be rejected
            assertFalse(ring.writePartial(8L, filledHeapBuffer(16, (byte) 0x77), 1L, 0L));

            // Initial full write fills [0..64) with 0x10
            assertTrue(ring.writeFull(filledHeapBuffer((int) bufSize, (byte) 0x10), 1L, 0L));
            assertEquals(0, ring.activeSlot());

            // Partial write overlays [16..32) with 0x99 in a new slot (slot 1)
            ByteBuffer patch = filledHeapBuffer(16, (byte) 0x99);
            assertTrue(ring.writePartial(16L, patch, 1L, 0L));
            assertEquals(1, ring.activeSlot());
            assertEquals(0, patch.position());

            // Slot 0 remains 100% 0x10 (in-flight Pass 1 untouched)
            assertSlotFilled(mem, 0, stride, bufSize, (byte) 0x10);

            // Slot 1 has 0x10 in [0..16), 0x99 in [16..32), 0x10 in [32..64)
            long slot1Base = mem + stride;
            for (int i = 0; i < bufSize; i++) {
                byte expected = (i >= 16 && i < 32) ? (byte) 0x99 : (byte) 0x10;
                assertEquals(expected, MemoryUtil.memGetByte(slot1Base + i), "Mismatch at byte " + i);
            }

            // Deactivation disengages activeSlot while preserving slotLastSubmit protection
            ring.deactivate();
            assertFalse(ring.isActive());
            assertEquals(1L, ring.slotLastSubmit(0));
            assertEquals(1L, ring.slotLastSubmit(1));

            // Reactivation on a full write in submit 1 uses free slot 2 (does NOT clobber in-flight 0 or 1!)
            assertTrue(ring.writeFull(filledHeapBuffer((int) bufSize, (byte) 0x5A), 1L, 0L));
            assertEquals(2, ring.activeSlot());
            assertSlotFilled(mem, 2, stride, bufSize, (byte) 0x5A);
            assertTrue(ring.hasSubRangeWrites(), "offset > 0 partial write must mark sub-range tracking");
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void writePrefixAdvancesSlotsWithGpuFenceSafetyAndSkipsStaleTailCopy() {
        final long bufSize = 128L;
        final long stride = 256L;
        final int slots = 3;
        long mem = MemoryUtil.nmemCalloc(slots, stride);
        try {
            // Pre-fill slot 1 with sentinel 0x7E so we prove writePrefix does NOT copy stale tail bytes
            // from slot 0 into slot 1's [len..bufSize).
            for (int i = 0; i < bufSize; i++) {
                MemoryUtil.memPutByte(mem + stride + i, (byte) 0x7E);
            }

            DirectUmaSlotRing ring = new DirectUmaSlotRing(0xBEEF0004L, 0L, mem, bufSize, stride, slots);
            assertFalse(ring.isActive());
            assertFalse(ring.hasSubRangeWrites());

            // Bounds checks: null, empty, and > bufSize must be rejected
            assertFalse(ring.writePrefix(null, 1L, 0L));
            assertFalse(ring.writePrefix(ByteBuffer.allocate(0), 1L, 0L));
            assertFalse(ring.writePrefix(filledHeapBuffer((int) bufSize + 1, (byte) 0x01), 1L, 0L));

            // Frame 1 (submit 1, completed 0): prefix write of 48 bytes (< 128 bucket size) activates slot 0
            ByteBuffer frame1 = filledDirectBuffer(48, (byte) 0x31);
            assertTrue(ring.writePrefix(frame1, 1L, 0L));
            assertEquals(0, frame1.position(), "Direct ByteBuffer position must be preserved");
            assertEquals(48, frame1.remaining(), "Direct ByteBuffer limit must be preserved");
            assertTrue(ring.isActive());
            assertEquals(0, ring.activeSlot());
            assertEquals(0L, ring.activeOffset());
            assertFalse(ring.hasSubRangeWrites());
            assertSlotFilled(mem, 0, stride, 48L, (byte) 0x31);

            // Pin slot 0 as bound in submit 2 (persistent texel bind)
            ring.markBound(2L);
            assertEquals(2L, ring.slotLastSubmit(0));

            // Frame 2 (submit 2, completed 1): second prefix write of 32 bytes MUST advance to slot 1
            // and copy ONLY [0..32) without cloning slot 0's [32..128) tail.
            ByteBuffer frame2 = filledHeapBuffer(32, (byte) 0x42);
            assertTrue(ring.writePrefix(frame2, 2L, 1L));
            assertEquals(0, frame2.position(), "Heap ByteBuffer position must be preserved");
            assertEquals(1, ring.activeSlot());
            assertEquals(stride, ring.activeOffset());
            assertSlotFilled(mem, 0, stride, 48L, (byte) 0x31);
            assertSlotFilled(mem, 1, stride, 32L, (byte) 0x42);
            for (int i = 32; i < bufSize; i++) {
                assertEquals((byte) 0x7E, MemoryUtil.memGetByte(mem + stride + i),
                        "writePrefix must not clone stale tail bytes at offset " + i);
            }

            // Frame 3 (submit 3, completed 1): consumes slot 2
            assertTrue(ring.writePrefix(filledDirectBuffer(64, (byte) 0x53), 3L, 1L));
            assertEquals(2, ring.activeSlot());
            assertEquals(2L * stride, ring.activeOffset());

            // All 3 slots now belong to submits 2..3 while completed == 1 -> must refuse overwrite!
            assertFalse(ring.writePrefix(filledDirectBuffer(16, (byte) 0x64), 3L, 1L));
            assertSlotFilled(mem, 0, stride, 48L, (byte) 0x31);
            assertSlotFilled(mem, 1, stride, 32L, (byte) 0x42);

            // Once submit 2 completes (completed == 2), slot 0 becomes safely reusable on submit 4!
            assertTrue(ring.writePrefix(filledDirectBuffer(24, (byte) 0x64), 4L, 2L));
            assertEquals(0, ring.activeSlot());
            assertSlotFilled(mem, 0, stride, 24L, (byte) 0x64);
            assertSlotFilled(mem, 2, stride, 64L, (byte) 0x53);

            // After deactivate(), writePrefix reactivates into a free slot (slot 1, since completed == 2)
            ring.deactivate();
            assertFalse(ring.isActive());
            assertTrue(ring.writePrefix(filledHeapBuffer(16, (byte) 0x75), 4L, 2L));
            assertTrue(ring.isActive());
            assertEquals(1, ring.activeSlot());
            assertSlotFilled(mem, 1, stride, 16L, (byte) 0x75);
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void texelBufferViewCacheHitsActiveRingSlotsAndEvictsBeforeRingDestroy() {
        final long ringHandle = 0xCAFE0100L;
        final long unrelatedHandle = 0xCAFE0200L;
        final long bufSize = 1024L;
        final long stride = 1024L;
        final int slots = 4;
        final int vkFormat = VK10.VK_FORMAT_R32G32B32A32_SFLOAT;
        long mem = MemoryUtil.nmemCalloc(slots, stride);
        try {
            DirectUmaSlotRing ring = new DirectUmaSlotRing(ringHandle, 0L, mem, bufSize, stride, slots);
            DirectUmaBufferAccess fakeDirectBuf = new DirectUmaBufferAccess() {
                @Override
                public DirectUmaSlotRing vk2$directUmaRing() {
                    return ring;
                }

                @Override
                public void vk2$setDirectUmaRing(DirectUmaSlotRing r) {
                }

                @Override
                public boolean vk2$directUmaAllocFailed() {
                    return false;
                }

                @Override
                public void vk2$markDirectUmaAllocFailed() {
                }
            };

            // Inactive ring must not be treated as an active persistent direct buffer
            assertFalse(DirectUmaUploads.isPersistentDirectVkBuffer(fakeDirectBuf, ringHandle));

            // Activate ring across 2 slots via writePrefix (ModelInstancing matrixBuffer pattern)
            assertTrue(ring.writePrefix(filledDirectBuffer(256, (byte) 0x11), 1L, 0L));
            assertTrue(DirectUmaUploads.isPersistentDirectVkBuffer(fakeDirectBuf, ringHandle));
            assertFalse(DirectUmaUploads.isPersistentDirectVkBuffer(fakeDirectBuf, unrelatedHandle));
            assertFalse(DirectUmaUploads.isPersistentDirectVkBuffer(fakeDirectBuf, 0L));

            TexelBufferViewCache cache = new TexelBufferViewCache(16);
            AtomicInteger createdCount = new AtomicInteger();
            List<Long> destroyedViews = new ArrayList<>();

            // Slot 0 miss -> create, then second lookup hits cache (0 extra creates)
            long slot0Offset = DirectUmaUploads.resolveOffset(fakeDirectBuf, 0L);
            assertEquals(0L, slot0Offset);
            long viewSlot0 = cache.getOrCreate(
                    ringHandle, slot0Offset, bufSize, vkFormat,
                    (b, o, r, f) -> 0x1000L + createdCount.incrementAndGet(),
                    destroyedViews::add);
            assertEquals(0x1001L, viewSlot0);
            assertEquals(viewSlot0, cache.get(ringHandle, slot0Offset, bufSize, vkFormat));
            assertEquals(1, createdCount.get());

            // Advance to slot 1 -> distinct offset caches second VkBufferView
            assertTrue(ring.writePrefix(filledDirectBuffer(128, (byte) 0x22), 2L, 0L));
            long slot1Offset = DirectUmaUploads.resolveOffset(fakeDirectBuf, 0L);
            assertEquals(stride, slot1Offset);
            long viewSlot1 = cache.getOrCreate(
                    ringHandle, slot1Offset, bufSize, vkFormat,
                    (b, o, r, f) -> 0x1000L + createdCount.incrementAndGet(),
                    destroyedViews::add);
            assertEquals(0x1002L, viewSlot1);
            assertEquals(viewSlot1, cache.get(ringHandle, slot1Offset, bufSize, vkFormat));

            // Insert an unrelated buffer view to verify eviction is scoped strictly to ringHandle
            long unrelatedView = cache.getOrCreate(
                    unrelatedHandle, 0L, 512L, vkFormat,
                    (b, o, r, f) -> 0x9999L,
                    destroyedViews::add);
            assertEquals(0x9999L, unrelatedView);
            assertEquals(3, cache.size());

            // Evict + destroy via DirectUmaUploads.destroyRingAfterEvictingViews:
            // assert ring.isDestroyed() is STILL false while vk2$invalidateBufferViews runs!
            AtomicBoolean ringWasAliveDuringEviction = new AtomicBoolean(false);
            VulkanDeviceVk2Access fakeDevice = new VulkanDeviceVk2Access() {
                @Override
                public int vk2$vendorId() {
                    return 0;
                }

                @Override
                public boolean vk2$meshShaderEnabled() {
                    return false;
                }

                @Override
                public TexelBufferViewCache vk2$bufferViewCache() {
                    return cache;
                }

                @Override
                public void vk2$invalidateBufferViews(long vkBuffer) {
                    if (vkBuffer == ringHandle) {
                        ringWasAliveDuringEviction.set(!ring.isDestroyed());
                    }
                    cache.invalidateBuffer(vkBuffer, destroyedViews::add);
                }

                @Override
                public TileLocalOitRuntime vk2$tileLocalOitRuntime() {
                    return null;
                }
            };

            DirectUmaUploads.destroyRingAfterEvictingViews(ring, fakeDevice, 0L);

            assertTrue(ringWasAliveDuringEviction.get(),
                    "TexelBufferViewCache MUST evict ring.vkBuffer() BEFORE ring.destroy(vma)");
            assertTrue(ring.isDestroyed());
            assertFalse(ring.isActive());
            assertFalse(DirectUmaUploads.isPersistentDirectVkBuffer(fakeDirectBuf, ringHandle));
            assertEquals(List.of(viewSlot0, viewSlot1), destroyedViews);
            assertEquals(0L, cache.get(ringHandle, slot0Offset, bufSize, vkFormat));
            assertEquals(0L, cache.get(ringHandle, slot1Offset, bufSize, vkFormat));
            assertEquals(unrelatedView, cache.get(unrelatedHandle, 0L, 512L, vkFormat),
                    "Unrelated buffer views must remain cached");
            assertEquals(1, cache.size());
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void zeroDollarInnerClassesUnderMixinPackage() throws IOException {
        Path mixinClassesDir = Path.of("build/classes/java/main/org/aurora/borealium/mixin");
        assertTrue(Files.isDirectory(mixinClassesDir), "Expected compiled mixin classes at " + mixinClassesDir);
        List<String> offending = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(mixinClassesDir)) {
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".class"))
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        if (name.contains("$")) {
                            offending.add(mixinClassesDir.relativize(p).toString());
                        }
                    });
        }
        assertTrue(offending.isEmpty(), "Found forbidden '$' inner classes under mixin package: " + offending);
    }

    private static ByteBuffer filledDirectBuffer(int len, byte value) {
        ByteBuffer bb = ByteBuffer.allocateDirect(len);
        for (int i = 0; i < len; i++) {
            bb.put(i, value);
        }
        return bb;
    }

    private static ByteBuffer filledHeapBuffer(int len, byte value) {
        byte[] arr = new byte[len];
        java.util.Arrays.fill(arr, value);
        return ByteBuffer.wrap(arr);
    }

    private static void assertSlotFilled(long memBase, int slot, long stride, long len, byte expected) {
        long base = memBase + (slot * stride);
        for (int i = 0; i < len; i++) {
            assertEquals(expected, MemoryUtil.memGetByte(base + i), "Slot " + slot + " byte " + i);
        }
    }
}
