package org.aurora.borealium.batch;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

final class IndirectRingSizingAndFastPathTest {

    @AfterEach
    void restoreDefaultConfig() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    @Test
    void presizesRingToGenerous16KiBAlignedUmaSize() {
        int defaultBytes = IndirectRingSizing.initialRingBytes();
        assertEquals(IndirectRingSizing.DEFAULT_INITIAL_RING_BYTES, defaultBytes);
        assertEquals(0, defaultBytes % IndirectRingSizing.PAGE_ALIGN_BYTES,
            "Ring size must be aligned to Apple Silicon 16 KiB VM page size");
        assertTrue(defaultBytes >= IndirectRingSizing.SODIUM_DEFAULT_INITIAL_BYTES * 4,
            "Pre-sized ring should provide at least 4x Sodium's 512 KB initial size");

        // Scales smoothly with larger stagingRingMiB and clamps cleanly
        assertEquals(2 * 1024 * 1024, IndirectRingSizing.initialRingBytesForStagingMiB(32));
        assertEquals(2 * 1024 * 1024, IndirectRingSizing.initialRingBytesForStagingMiB(64));
        assertEquals(4 * 1024 * 1024, IndirectRingSizing.initialRingBytesForStagingMiB(128));
        assertEquals(8 * 1024 * 1024, IndirectRingSizing.initialRingBytesForStagingMiB(256));
        assertEquals(8 * 1024 * 1024, IndirectRingSizing.initialRingBytesForStagingMiB(1024));
    }

    @Test
    void respectsDisabledConfigFlag() {
        BorealiumServices.setConfig(new BorealiumConfigView() {
            @Override public boolean enabled() { return true; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return true; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return false; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return true; }
            @Override public boolean indirectBatchConsolidation() { return false; }
            @Override public boolean pCoreThreadPinning() { return true; }
            @Override public int chunkBuilderThreadsOverride() { return 0; }
            @Override public boolean entityParticleOpt() { return true; }
            @Override public boolean f3TelemetryOverlay() { return true; }
        });

        assertEquals(IndirectRingSizing.SODIUM_DEFAULT_INITIAL_BYTES, IndirectRingSizing.initialRingBytes());
    }

    @Test
    void avoidsExactFitReallocationAndGrowsSmoothlyWithoutCascading() {
        int currentSize = IndirectRingSizing.DEFAULT_INITIAL_RING_BYTES; // 2 MiB

        // Exact fit: offset + size == currentSize must NOT reallocate (fixes Sodium's >= check)
        assertFalse(IndirectRingSizing.needsReallocation(currentSize, currentSize));
        assertTrue(IndirectRingSizing.needsReallocation(currentSize + 20L, currentSize));

        // Simulate a heavy 32-chunk render distance frame: 60,000 indirect commands = 1.2 MiB
        // Must incur ZERO reallocations on the pre-sized 2 MiB ring
        int offset = 0;
        int reallocs = 0;
        for (int region = 0; region < 300; region++) {
            int regionCmdBytes = 200 * IndirectRingSizing.VK_INDIRECT_COMMAND_BYTES; // 4 KB/region
            long required = (long) offset + regionCmdBytes;
            if (IndirectRingSizing.needsReallocation(required, currentSize)) {
                currentSize = IndirectRingSizing.computeGrowthBytes(required, currentSize);
                reallocs++;
            }
            offset = (int) required;
        }
        assertEquals(0, reallocs, "60,000 indirect commands should fit with zero reallocations");

        // Now push past 2 MiB with a huge jump (e.g. 5 MiB total); growth must leave >= 50% headroom
        long bigRequired = 5L * 1024L * 1024L;
        int grown = IndirectRingSizing.computeGrowthBytes(bigRequired, currentSize);
        assertTrue(grown >= bigRequired + IndirectRingSizing.MIN_GROWTH_HEADROOM_BYTES);
        assertEquals(0, grown % IndirectRingSizing.PAGE_ALIGN_BYTES);
        // Immediate follow-up region writes after growth must NOT trigger cascading reallocations
        assertFalse(IndirectRingSizing.needsReallocation(bigRequired + 36_000L, grown));
    }

    @Test
    void growthHandlesExtremeSizesWithoutIntOverflow() {
        int nearMax = IndirectRingSizing.computeGrowthBytes(
            IndirectRingSizing.MAX_RING_BYTES - 1024L,
            IndirectRingSizing.MAX_RING_BYTES / 2
        );
        assertTrue(nearMax >= IndirectRingSizing.MAX_RING_BYTES);
        assertEquals(0, nearMax % IndirectRingSizing.PAGE_ALIGN_BYTES);

        int huge = IndirectRingSizing.computeGrowthBytes(Integer.MAX_VALUE - 4096L, 128 * 1024 * 1024);
        assertTrue(huge > 0, "Growth must never overflow signed 32-bit int");
        assertEquals(0, huge % IndirectRingSizing.PAGE_ALIGN_BYTES);
    }

    @Test
    void pushConstantsMatchSodiumStd430LayoutBitForBit() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer buf = stack.malloc(RegionRenderFastPath.PUSH_CONSTANT_BYTES);
            long addr = MemoryUtil.memAddress(buf);

            int regionOriginX = -1024;
            int regionOriginY = 64;
            int regionOriginZ = 2048;
            int camIntX = -1000;
            int camIntY = 70;
            int camIntZ = 2000;
            float camFracX = 0.25f;
            float camFracY = 0.75f;
            float camFracZ = 0.125f;
            long frameTimeMs = 1_700_000_123_456L;
            long creationTimeMs = 1_700_000_120_000L;
            int regionId = 42;

            RegionRenderFastPath.writeRegionPushConstants(
                addr,
                regionOriginX, regionOriginY, regionOriginZ,
                camIntX, camIntY, camIntZ,
                camFracX, camFracY, camFracZ,
                frameTimeMs, creationTimeMs, regionId
            );

            assertEquals((float) (regionOriginX - camIntX) - camFracX, MemoryUtil.memGetFloat(addr));
            assertEquals((float) (regionOriginY - camIntY) - camFracY, MemoryUtil.memGetFloat(addr + 4L));
            assertEquals((float) (regionOriginZ - camIntZ) - camFracZ, MemoryUtil.memGetFloat(addr + 8L));
            assertEquals(3456, MemoryUtil.memGetInt(addr + 12L));
            assertEquals(42, MemoryUtil.memGetInt(addr + 16L));
        }
    }

    @Test
    void emptyRegionAndRedundantBindFastPathPredicates() {
        assertTrue(RegionRenderFastPath.isRegionListEmpty(0));
        assertTrue(RegionRenderFastPath.isRegionListEmpty(-1));
        assertFalse(RegionRenderFastPath.isRegionListEmpty(1));

        Object sharedArenaBufA = new Object();
        Object dedicatedArenaBufB = new Object();

        // First bind always triggers
        assertTrue(RegionRenderFastPath.needsBufferBind(sharedArenaBufA, null));
        // Consecutive region sharing the exact same SharedBufferArena skips redundant bind
        assertFalse(RegionRenderFastPath.needsBufferBind(sharedArenaBufA, sharedArenaBufA));
        // Switching to a different GpuBuffer triggers a bind
        assertTrue(RegionRenderFastPath.needsBufferBind(dedicatedArenaBufB, sharedArenaBufA));
        // Null buffer never triggers a bind
        assertFalse(RegionRenderFastPath.needsBufferBind(null, sharedArenaBufA));
    }
}
