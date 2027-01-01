package org.aurora.borealium.gpudriven;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SectionMetadataAllocatorTest {

    @Test
    void incrementalUpsertRemeshRemoveResizeAndFreeListReuse() {
        SectionMetadataAllocator alloc = new SectionMetadataAllocator();
        int r0 = alloc.allocateRegionSlot();
        assertEquals(0, r0);
        assertEquals(1, alloc.activeRegionCount());

        // Insert section at (r0, SOLID=0, local=5)
        int s0 = alloc.upsertSection(
                r0, 0, 5,
                10, 2, -4,
                1000, 0, 0x06050403020100L, 0x7F,
                40, 20, 0, 0, 0, 0, 12,
                0.5f, 1.0f, 0.25f, 15.5f, 14.0f, 15.75f
        );
        assertEquals(0, s0);
        assertEquals(1, alloc.sectionHighWater());
        assertEquals(1, alloc.activeSectionCount());
        assertEquals(72, alloc.maxSectionVertices());
        assertTrue(alloc.hasActiveSectionsForPass(0));
        assertFalse(alloc.hasActiveSectionsForPass(1));
        assertEquals(1, alloc.dirtyCount());

        // Insert second section in CUTOUT=1
        int s1 = alloc.upsertSection(
                r0, 1, 12,
                11, 2, -4,
                2000, 0, 0x06050403020100L, 0x41,
                120, 0, 0, 0, 0, 0, 40,
                0.0f, 0.0f, 0.0f, 16.0f, 16.0f, 16.0f
        );
        assertEquals(1, s1);
        assertEquals(2, alloc.sectionHighWater());
        assertEquals(160, alloc.maxSectionVertices());
        assertTrue(alloc.hasActiveSectionsForPass(1));

        // Remesh s0 in-place: reuses global slot 0, deduplicates dirty flag
        int s0Remesh = alloc.upsertSection(
                r0, 0, 5,
                10, 2, -4,
                1500, 0, 0x06050403020100L, 0x01,
                80, 0, 0, 0, 0, 0, 0,
                1.0f, 2.0f, 3.0f, 12.0f, 13.0f, 14.0f
        );
        assertEquals(s0, s0Remesh);
        assertEquals(2, alloc.dirtyCount());

        // Export patches without acknowledging: patches MUST remain pending for retry!
        int[] patchSlots = new int[16];
        int[] patchWords = new int[16 * SectionMetadataAllocator.WORDS_PER_SECTION];
        int exported = alloc.exportDirtyPatches(patchSlots, patchWords);
        assertEquals(2, exported);
        assertEquals(0, patchSlots[0]);
        assertEquals(1, patchSlots[1]);
        assertEquals(1500, patchWords[4]); // updated baseVertex for slot 0
        assertEquals(2, alloc.dirtyCount(), "Dirty patches must stay pending until acknowledged");

        // Acknowledge clears dirty list
        alloc.acknowledgeDirtyPatches(exported, patchSlots);
        assertEquals(0, alloc.dirtyCount());

        // Arena resize: no-op if baseVertex unchanged, marks dirty if changed
        assertFalse(alloc.updateSectionBaseVertex(r0, 0, 5, 1500));
        assertEquals(0, alloc.dirtyCount());
        assertTrue(alloc.updateSectionBaseVertex(r0, 0, 5, 4096));
        assertEquals(1, alloc.dirtyCount());

        int[] slotWords = new int[SectionMetadataAllocator.WORDS_PER_SECTION];
        alloc.copySlotWords(s0, slotWords);
        assertEquals(4096, slotWords[4]);

        // Remove tail section s1 (160 verts): shrinks sectionHighWater and lazily recomputes maxSectionVertices -> 80!
        assertTrue(alloc.removeSection(r0, 1, 12));
        assertEquals(1, alloc.sectionHighWater());
        assertEquals(1, alloc.activeSectionCount());
        assertEquals(80, alloc.maxSectionVertices());
        assertFalse(alloc.hasActiveSectionsForPass(1));

        // Verify removed slot s1 was zeroed (active bit = 0) in mirror
        alloc.copySlotWords(s1, slotWords);
        assertEquals(0, slotWords[3]);

        // Next insert reuses freed global slot s1 = 1!
        int sReuse = alloc.upsertSection(
                r0, 0, 99,
                12, 2, -4,
                5000, 0, 0x06050403020100L, 0x01,
                24, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 16, 16, 16
        );
        assertEquals(s1, sReuse);
        assertEquals(2, alloc.sectionHighWater());
    }

    @Test
    void dirtyPatchesAreSortedAscendingForContiguousCopyCoalescing() {
        SectionMetadataAllocator alloc = new SectionMetadataAllocator();
        int r0 = alloc.allocateRegionSlot();
        for (int i = 0; i < 10; i++) {
            alloc.upsertSection(r0, 0, i, i, 0, 0, i * 100, 0, 0L, 1, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        }
        int[] slots = new int[16];
        int[] words = new int[16 * SectionMetadataAllocator.WORDS_PER_SECTION];
        int n = alloc.exportDirtyPatches(slots, words);
        alloc.acknowledgeDirtyPatches(n, slots);

        // Dirty slots out of order: 8, 2, 7, 1, 3
        alloc.updateSectionBaseVertex(r0, 0, 8, 999);
        alloc.updateSectionBaseVertex(r0, 0, 2, 999);
        alloc.updateSectionBaseVertex(r0, 0, 7, 999);
        alloc.updateSectionBaseVertex(r0, 0, 1, 999);
        alloc.updateSectionBaseVertex(r0, 0, 3, 999);

        int n2 = alloc.exportDirtyPatches(slots, words);
        assertEquals(5, n2);
        assertEquals(1, slots[0]);
        assertEquals(2, slots[1]);
        assertEquals(3, slots[2]);
        assertEquals(7, slots[3]);
        assertEquals(8, slots[4]);
    }

    @Test
    void regionReleaseAndWorldUnloadZeroGhostSlotsAndRecoverFromOverflow() {
        SectionMetadataAllocator alloc = new SectionMetadataAllocator();
        int[] regions = new int[SectionMetadataAllocator.MAX_REGION_SLOTS];
        for (int i = 0; i < SectionMetadataAllocator.MAX_REGION_SLOTS; i++) {
            regions[i] = alloc.allocateRegionSlot();
            assertEquals(i, regions[i]);
        }
        assertFalse(alloc.isOverflowed());

        // 1025th region triggers sticky overflow for seamless CPU fallback
        assertEquals(-1, alloc.allocateRegionSlot());
        assertTrue(alloc.isOverflowed());

        // Insert sections in region 0, then release region 0
        alloc.upsertSection(0, 0, 1, 0, 0, 0, 10, 0, 0L, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        alloc.upsertSection(0, 1, 2, 0, 0, 1, 20, 0, 0L, 1, 12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        assertEquals(2, alloc.activeSectionCount());

        alloc.releaseRegionSlot(0);
        assertEquals(0, alloc.activeSectionCount());
        assertEquals(0, alloc.sectionHighWater());
        assertEquals(SectionMetadataAllocator.MAX_REGION_SLOTS - 1, alloc.activeRegionCount());

        // clearAll resets overflow cleanly and marks active slots dirty with 0
        alloc.upsertSection(1, 0, 3, 1, 0, 0, 30, 0, 0L, 1, 16, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        int[] slots = new int[SectionMetadataAllocator.MAX_SECTIONS];
        int[] words = new int[SectionMetadataAllocator.MAX_SECTIONS * SectionMetadataAllocator.WORDS_PER_SECTION];
        int preClear = alloc.exportDirtyPatches(slots, words);
        alloc.acknowledgeDirtyPatches(preClear, slots);

        alloc.clearAll();
        assertFalse(alloc.isOverflowed());
        assertEquals(0, alloc.activeRegionCount());
        assertEquals(0, alloc.activeSectionCount());
        assertEquals(0, alloc.sectionHighWater());
        assertEquals(1, alloc.dirtyCount(), "Previously occupied slot must be queued with active=0");
        int afterClear = alloc.exportDirtyPatches(slots, words);
        assertEquals(1, afterClear);
        assertEquals(0, words[3], "Cleared slot meta word must have active=0");
    }

    @Test
    void packsVerifiedBoundsBitLocalIndexAndForcesConservativeAabbWhenUnverified() {
        assertEquals(1024, SectionMetadataAllocator.MAX_REGION_SLOTS);
        assertEquals(2048, SectionMetadataAllocator.MAX_BUCKETS);

        SectionMetadataAllocator alloc = new SectionMetadataAllocator();
        int r0 = alloc.allocateRegionSlot();
        int localVerified = 173;
        int sVerified = alloc.upsertSection(
                r0, 1, localVerified,
                3, 4, 5,
                200, 0, 0x06050403020100L, 0x15,
                16, 0, 8, 0, 4, 0, 0,
                true,
                2.0f, 3.0f, 4.0f, 10.0f, 11.0f, 12.0f
        );
        int[] words = new int[SectionMetadataAllocator.WORDS_PER_SECTION];
        alloc.copySlotWords(sVerified, words);
        int metaV = words[3];
        assertNotEquals(0, metaV & GpuDrivenCullMath.META_ACTIVE_BIT);
        assertNotEquals(0, metaV & GpuDrivenCullMath.META_BOUNDS_BIT, "Verified bounds must set META_BOUNDS_BIT");
        assertEquals(localVerified, (metaV >>> GpuDrivenCullMath.META_LOCAL_SHIFT) & GpuDrivenCullMath.META_LOCAL_MASK);
        assertTrue(GpuDrivenCullMath.dequantCoord(words[8] & 0xFFFF) <= 2.0f);
        assertTrue(GpuDrivenCullMath.dequantCoord((words[9] >>> 16) & 0xFFFF) >= 10.0f);

        int localUnverified = 42;
        int sUnverified = alloc.upsertSection(
                r0, 0, localUnverified,
                3, 4, 6,
                300, 0, 0x06050403020100L, 0x7F,
                16, 0, 0, 0, 0, 0, 0,
                false,
                2.0f, 3.0f, 4.0f, 10.0f, 11.0f, 12.0f
        );
        alloc.copySlotWords(sUnverified, words);
        int metaU = words[3];
        assertNotEquals(0, metaU & GpuDrivenCullMath.META_ACTIVE_BIT);
        assertEquals(0, metaU & GpuDrivenCullMath.META_BOUNDS_BIT, "Unverified bounds must clear META_BOUNDS_BIT");
        assertEquals(localUnverified, (metaU >>> GpuDrivenCullMath.META_LOCAL_SHIFT) & GpuDrivenCullMath.META_LOCAL_MASK);
        // Unverified bounds must force full conservative [-4, 20] quantized to [0..65535]
        assertEquals(0, words[8] & 0xFFFF);
        assertEquals(0, (words[8] >>> 16) & 0xFFFF);
        assertEquals(0, words[9] & 0xFFFF);
        assertEquals(65535, (words[9] >>> 16) & 0xFFFF);
        assertEquals(65535, words[10] & 0xFFFF);
        assertEquals(65535, (words[10] >>> 16) & 0xFFFF);
    }

    @Test
    void regionSectionHighWaterTracksPerRegionBoundAndRecomputesLazilyOnRemove() {
        SectionMetadataAllocator alloc = new SectionMetadataAllocator();
        int rVis = alloc.allocateRegionSlot();
        int rFar = alloc.allocateRegionSlot();

        assertEquals(0, alloc.regionSectionHighWater(-1));
        assertEquals(0, alloc.regionSectionHighWater(SectionMetadataAllocator.MAX_REGION_SLOTS));
        assertEquals(0, alloc.regionSectionHighWater(rVis));
        assertEquals(0, alloc.regionSectionHighWater(rFar));

        // Allocate low slots [0..3] in visible region, then 200 high slots [4..203] in offscreen region
        for (int i = 0; i < 4; i++) {
            alloc.upsertSection(rVis, 0, i, i, 0, 0, i * 16, 0, 0L, 1, 16, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        }
        for (int i = 0; i < 200; i++) {
            alloc.upsertSection(rFar, 0, i, 100 + i, 0, 0, i * 16, 0, 0L, 1, 16, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        }

        // Global sectionHighWater covers offscreen region (204), while visible region only needs [0..4)!
        assertEquals(204, alloc.sectionHighWater());
        assertEquals(4, alloc.regionSectionHighWater(rVis));
        assertEquals(204, alloc.regionSectionHighWater(rFar));

        // Removing a non-max slot in rVis keeps high-water at 4 without breaking
        assertTrue(alloc.removeSection(rVis, 0, 1));
        assertEquals(4, alloc.regionSectionHighWater(rVis));

        // Removing the max slot (local=3, global=3) shrinks rVis high-water lazily to 3 (slot 2 + 1)
        assertTrue(alloc.removeSection(rVis, 0, 3));
        assertEquals(3, alloc.regionSectionHighWater(rVis));

        // Releasing rFar drops both global high-water and rFar's per-region high-water cleanly
        alloc.releaseRegionSlot(rFar);
        assertEquals(0, alloc.regionSectionHighWater(rFar));
        assertEquals(3, alloc.regionSectionHighWater(rVis));
        assertEquals(3, alloc.sectionHighWater());

        // clearAll resets every region's high-water to 0
        alloc.clearAll();
        assertEquals(0, alloc.regionSectionHighWater(rVis));
        assertEquals(0, alloc.sectionHighWater());
    }

    @Test
    void bucketActiveSlotListsTrackExactGlobalSlotsAcrossUpsertRemoveAndClear() {
        SectionMetadataAllocator alloc = new SectionMetadataAllocator();
        int r0 = alloc.allocateRegionSlot();
        int r1 = alloc.allocateRegionSlot();

        int s0 = alloc.upsertSection(r0, 0, 1, 0, 0, 0, 10, 0, 0L, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        int s1 = alloc.upsertSection(r0, 0, 2, 1, 0, 0, 20, 0, 0L, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        int s2 = alloc.upsertSection(r0, 0, 3, 2, 0, 0, 30, 0, 0L, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        int c0 = alloc.upsertSection(r0, 1, 4, 3, 0, 0, 40, 0, 0L, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);
        int r1s0 = alloc.upsertSection(r1, 0, 7, 4, 0, 0, 50, 0, 0L, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16);

        // In-place remesh must NOT duplicate slot in bucketActiveSlots
        assertEquals(s1, alloc.upsertSection(r0, 0, 2, 1, 0, 0, 25, 0, 0L, 1, 12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 16, 16));

        int[] out = new int[16];
        int n = alloc.copyBucketActiveSlots(r0, 0, out, 0);
        assertEquals(3, n);
        assertEquals(java.util.Set.of(s0, s1, s2), java.util.Set.of(out[0], out[1], out[2]));

        // Remove middle element s1 -> O(1) swap-remove keeps exact remaining set {s0, s2}
        assertTrue(alloc.removeSection(r0, 0, 2));
        n = alloc.copyBucketActiveSlots(r0, 0, out, 0);
        assertEquals(2, n);
        assertEquals(java.util.Set.of(s0, s2), java.util.Set.of(out[0], out[1]));

        // Append multiple buckets contiguously via dstOffset
        int total = alloc.copyBucketActiveSlots(r0, 0, out, 0);
        total += alloc.copyBucketActiveSlots(r0, 1, out, total);
        total += alloc.copyBucketActiveSlots(r1, 0, out, total);
        assertEquals(4, total);
        assertEquals(java.util.Set.of(s0, s2, c0, r1s0),
                java.util.Set.of(out[0], out[1], out[2], out[3]));

        // removePassStorage clears only that pass bucket
        alloc.removePassStorage(r0, 1);
        assertEquals(0, alloc.copyBucketActiveSlots(r0, 1, out, 0));
        assertEquals(2, alloc.copyBucketActiveSlots(r0, 0, out, 0));

        // releaseRegionSlot clears all passes of r0 while preserving r1
        alloc.releaseRegionSlot(r0);
        assertEquals(0, alloc.copyBucketActiveSlots(r0, 0, out, 0));
        assertEquals(1, alloc.copyBucketActiveSlots(r1, 0, out, 0));
        assertEquals(r1s0, out[0]);

        // clearAll empties every bucket cleanly
        alloc.clearAll();
        assertEquals(0, alloc.copyBucketActiveSlots(r1, 0, out, 0));
    }
}
