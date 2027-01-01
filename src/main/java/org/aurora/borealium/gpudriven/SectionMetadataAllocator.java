package org.aurora.borealium.gpudriven;

import java.util.Arrays;

/**
 * O(1) incremental CPU mirror and dirty-patch allocator for the persistent GPU-resident
 * {@code SectionMetadata} SSBO ({@code 65,536} section slots x {@code 80 B} = 5 MiB) and dense
 * region slots ({@code 1,024} regions x {@code 2} non-translucent passes = {@code 2,048} buckets).
 *
 * <p>Guarantees zero per-frame full-world rebuild: only sections that load, unload, remesh, or
 * move during a geometry-arena resize/defragmentation are marked dirty and exported as sorted
 * ascending slot patches (coalesced into minimal {@code vkCmdCopyBuffer} ranges in native C).</p>
 */
public final class SectionMetadataAllocator {
    public static final int MAX_SECTIONS = GpuDrivenCullMath.MAX_SECTIONS;
    public static final int MAX_REGION_SLOTS = GpuDrivenCullMath.MAX_REGION_SLOTS;
    public static final int PASSES_PER_REGION = GpuDrivenCullMath.PASSES_PER_REGION;
    public static final int MAX_BUCKETS = GpuDrivenCullMath.MAX_BUCKETS;
    public static final int SECTIONS_PER_REGION = 256;
    public static final int WORDS_PER_SECTION = GpuDrivenCullMath.WORDS_PER_SECTION;

    private final int[] sectionWords = new int[MAX_SECTIONS * WORDS_PER_SECTION];
    private final boolean[] slotOccupied = new boolean[MAX_SECTIONS];
    private final int[] slotTotalVertices = new int[MAX_SECTIONS];

    // O(1) direct lookup from (regionSlot, passIndex, localSectionIdx) -> global section slot (-1 if absent).
    private final int[] localToGlobal = new int[MAX_BUCKETS * SECTIONS_PER_REGION];

    // Global section free-list stack + high-water mark.
    private final int[] freeSectionSlots = new int[MAX_SECTIONS];
    private int freeSectionTop;
    private int nextFreshSectionSlot;
    private int sectionHighWater;
    private int activeSectionCount;

    // Dense region slot pool + active region list (O(1) add/swap-remove).
    private final int[] freeRegionSlots = new int[MAX_REGION_SLOTS];
    private int freeRegionTop;
    private int nextFreshRegionSlot;
    private final boolean[] regionSlotAllocated = new boolean[MAX_REGION_SLOTS];
    private final int[] activeRegionSlots = new int[MAX_REGION_SLOTS];
    private final int[] regionPosInActive = new int[MAX_REGION_SLOTS];
    private int activeRegionCount;

    // Per-bucket and per-pass active section counts + dense per-bucket global-slot list
    // (O(1) append, O(1) swap-remove) for compact active-section GPU compute dispatch.
    private final int[] bucketActiveCount = new int[MAX_BUCKETS];
    private final int[] bucketActiveSlots = new int[MAX_BUCKETS * SECTIONS_PER_REGION];
    private final int[] slotPosInBucket = new int[MAX_SECTIONS];
    private final int[] passActiveCount = new int[PASSES_PER_REGION];

    // Per-region global section slot high-water mark (exclusive) for tight Phase 1 compute dispatch.
    private final int[] regionMaxSlotPlusOne = new int[MAX_REGION_SLOTS];
    private final boolean[] regionMaxSlotDirty = new boolean[MAX_REGION_SLOTS];

    // Incremental dirty-slot bitset and flat list.
    private final long[] dirtyBitset = new long[MAX_SECTIONS >>> 6];
    private final int[] dirtySlotList = new int[MAX_SECTIONS];
    private int dirtyCount;

    // Maximum total vertices in any single active section (bounds SharedQuadIndexBuffer capacity).
    private int maxSectionVertices;
    private boolean maxVerticesDirty;

    // Sticky capacity-overflow guard (falls back seamlessly to CPU until clean world reset).
    private boolean overflowed;

    public SectionMetadataAllocator() {
        Arrays.fill(localToGlobal, -1);
        Arrays.fill(regionPosInActive, -1);
        Arrays.fill(slotPosInBucket, -1);
    }

    public boolean isOverflowed() {
        return overflowed;
    }

    public int sectionHighWater() {
        return sectionHighWater;
    }

    /**
     * Returns the exclusive upper bound on global section slots currently occupied by
     * {@code regionSlot} across both non-translucent passes ({@code SOLID} and {@code CUTOUT}),
     * or {@code 0} if the region has no active sections. Recomputes lazily in O(512) only after
     * a region's highest-indexed slot is removed, allowing Phase 1 compute dispatch to span only
     * up to the highest global slot belonging to currently visible regions.
     */
    public int regionSectionHighWater(int regionSlot) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS || !regionSlotAllocated[regionSlot]) {
            return 0;
        }
        int solidBucket = regionSlot << 1;
        if (bucketActiveCount[solidBucket] == 0 && bucketActiveCount[solidBucket | 1] == 0) {
            regionMaxSlotPlusOne[regionSlot] = 0;
            regionMaxSlotDirty[regionSlot] = false;
            return 0;
        }
        if (regionMaxSlotDirty[regionSlot]) {
            int maxPlusOne = 0;
            int baseKey = solidBucket << 8;
            int endKey = baseKey + (PASSES_PER_REGION * SECTIONS_PER_REGION);
            for (int k = baseKey; k < endKey; k++) {
                int gs = localToGlobal[k];
                if (gs >= 0 && gs + 1 > maxPlusOne) {
                    maxPlusOne = gs + 1;
                }
            }
            regionMaxSlotPlusOne[regionSlot] = maxPlusOne;
            regionMaxSlotDirty[regionSlot] = false;
        }
        return regionMaxSlotPlusOne[regionSlot];
    }

    public int activeSectionCount() {
        return activeSectionCount;
    }

    public int activeRegionCount() {
        return activeRegionCount;
    }

    public int activeRegionSlotAt(int index) {
        return activeRegionSlots[index];
    }

    public int bucketActiveCount(int regionSlot, int passIndex) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS || (passIndex & ~1) != 0) {
            return 0;
        }
        return bucketActiveCount[(regionSlot << 1) | passIndex];
    }

    /**
     * Copies all active global section slot indices for {@code (regionSlot, passIndex)} into
     * {@code dst[dstOffset .. dstOffset + count)} via a single {@link System#arraycopy}.
     * Returns the number of slots copied (0 if bucket empty or out of bounds).
     */
    public int copyBucketActiveSlots(int regionSlot, int passIndex, int[] dst, int dstOffset) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS || (passIndex & ~1) != 0 || dst == null) {
            return 0;
        }
        int bucket = (regionSlot << 1) | passIndex;
        int count = bucketActiveCount[bucket];
        if (count <= 0 || dstOffset < 0 || dstOffset + count > dst.length) {
            return 0;
        }
        System.arraycopy(bucketActiveSlots, bucket << 8, dst, dstOffset, count);
        return count;
    }

    public boolean hasActiveSectionsForPass(int passIndex) {
        return (passIndex & ~1) == 0 && passActiveCount[passIndex] > 0;
    }

    public int dirtyCount() {
        return dirtyCount;
    }

    public int maxSectionVertices() {
        if (maxVerticesDirty) {
            int max = 0;
            int hw = sectionHighWater;
            for (int i = 0; i < hw; i++) {
                if (slotOccupied[i] && slotTotalVertices[i] > max) {
                    max = slotTotalVertices[i];
                }
            }
            maxSectionVertices = max;
            maxVerticesDirty = false;
        }
        return maxSectionVertices;
    }

    public int allocateRegionSlot() {
        int slot;
        if (freeRegionTop > 0) {
            slot = freeRegionSlots[--freeRegionTop];
        } else if (nextFreshRegionSlot < MAX_REGION_SLOTS) {
            slot = nextFreshRegionSlot++;
        } else {
            overflowed = true;
            return -1;
        }
        regionSlotAllocated[slot] = true;
        regionMaxSlotPlusOne[slot] = 0;
        regionMaxSlotDirty[slot] = false;
        regionPosInActive[slot] = activeRegionCount;
        activeRegionSlots[activeRegionCount++] = slot;
        return slot;
    }

    public void releaseRegionSlot(int regionSlot) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS || !regionSlotAllocated[regionSlot]) {
            return;
        }
        removePassStorage(regionSlot, 0);
        removePassStorage(regionSlot, 1);

        regionSlotAllocated[regionSlot] = false;
        regionMaxSlotPlusOne[regionSlot] = 0;
        regionMaxSlotDirty[regionSlot] = false;
        int pos = regionPosInActive[regionSlot];
        if (pos >= 0 && pos < activeRegionCount) {
            int lastSlot = activeRegionSlots[--activeRegionCount];
            if (pos < activeRegionCount) {
                activeRegionSlots[pos] = lastSlot;
                regionPosInActive[lastSlot] = pos;
            }
        }
        regionPosInActive[regionSlot] = -1;
        freeRegionSlots[freeRegionTop++] = regionSlot;
    }

    /**
     * Convenience overload assuming verified bounds (retained for existing tests).
     */
    public int upsertSection(
            int regionSlot,
            int passIndex,
            int localIdx,
            int sx,
            int sy,
            int sz,
            int baseVertex,
            int firstIndex,
            long facingList,
            int sliceMask,
            int vc0, int vc1, int vc2, int vc3, int vc4, int vc5, int vc6,
            float localMinX, float localMinY, float localMinZ,
            float localMaxX, float localMaxY, float localMaxZ
    ) {
        return upsertSection(
                regionSlot, passIndex, localIdx, sx, sy, sz,
                baseVertex, firstIndex, facingList, sliceMask,
                vc0, vc1, vc2, vc3, vc4, vc5, vc6,
                true,
                localMinX, localMinY, localMinZ, localMaxX, localMaxY, localMaxZ
        );
    }

    /**
     * Incrementally inserts or updates a single section's GPU metadata.
     *
     * <p>When {@code boundsValid == false}, packs conservative full overhang bounds
     * ({@code [-4, 20]}) and clears {@link GpuDrivenCullMath#META_BOUNDS_BIT} so the compute
     * shader NEVER Hi-Z culls a section with unverified bounds.</p>
     */
    public int upsertSection(
            int regionSlot,
            int passIndex,
            int localIdx,
            int sx,
            int sy,
            int sz,
            int baseVertex,
            int firstIndex,
            long facingList,
            int sliceMask,
            int vc0, int vc1, int vc2, int vc3, int vc4, int vc5, int vc6,
            boolean boundsValid,
            float localMinX, float localMinY, float localMinZ,
            float localMaxX, float localMaxY, float localMaxZ
    ) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS
                || (passIndex & ~1) != 0
                || localIdx < 0 || localIdx >= SECTIONS_PER_REGION) {
            return -1;
        }
        if (!regionSlotAllocated[regionSlot]) {
            return -1;
        }

        int totalVerts = vc0 + vc1 + vc2 + vc3 + vc4 + vc5 + vc6;
        int effectiveSliceMask = sliceMask & GpuDrivenCullMath.META_SLICE_MASK;
        if (effectiveSliceMask == 0 || totalVerts <= 0) {
            removeSection(regionSlot, passIndex, localIdx);
            return -1;
        }

        int bucket = (regionSlot << 1) | passIndex;
        int key = (bucket << 8) | localIdx;
        int globalSlot = localToGlobal[key];
        if (globalSlot < 0) {
            globalSlot = allocateSectionSlot();
            if (globalSlot < 0) {
                return -1;
            }
            localToGlobal[key] = globalSlot;
            slotOccupied[globalSlot] = true;
            activeSectionCount++;
            int bPos = bucketActiveCount[bucket];
            bucketActiveSlots[(bucket << 8) | bPos] = globalSlot;
            slotPosInBucket[globalSlot] = bPos;
            bucketActiveCount[bucket] = bPos + 1;
            passActiveCount[passIndex]++;
            if (globalSlot + 1 > sectionHighWater) {
                sectionHighWater = globalSlot + 1;
            }
            if (!regionMaxSlotDirty[regionSlot] && globalSlot + 1 > regionMaxSlotPlusOne[regionSlot]) {
                regionMaxSlotPlusOne[regionSlot] = globalSlot + 1;
            }
        } else {
            int prevVerts = slotTotalVertices[globalSlot];
            if (prevVerts == maxSectionVertices && totalVerts < prevVerts) {
                maxVerticesDirty = true;
            }
        }

        slotTotalVertices[globalSlot] = totalVerts;
        if (totalVerts > maxSectionVertices) {
            maxSectionVertices = totalVerts;
        }

        boolean verified = boundsValid
                && Float.isFinite(localMinX) && Float.isFinite(localMinY) && Float.isFinite(localMinZ)
                && Float.isFinite(localMaxX) && Float.isFinite(localMaxY) && Float.isFinite(localMaxZ)
                && localMinX <= localMaxX && localMinY <= localMaxY && localMinZ <= localMaxZ;

        int qMinX, qMinY, qMinZ, qMaxX, qMaxY, qMaxZ;
        if (verified) {
            qMinX = GpuDrivenCullMath.quantizeMin(localMinX);
            qMinY = GpuDrivenCullMath.quantizeMin(localMinY);
            qMinZ = GpuDrivenCullMath.quantizeMin(localMinZ);
            qMaxX = GpuDrivenCullMath.quantizeMax(localMaxX);
            qMaxY = GpuDrivenCullMath.quantizeMax(localMaxY);
            qMaxZ = GpuDrivenCullMath.quantizeMax(localMaxZ);
        } else {
            // Unverified bounds: full [-4, +20] conservative overhang envelope + Hi-Z bypass bit=0.
            qMinX = 0;
            qMinY = 0;
            qMinZ = 0;
            qMaxX = 65535;
            qMaxY = 65535;
            qMaxZ = 65535;
        }

        int off = globalSlot * WORDS_PER_SECTION;
        sectionWords[off] = sx;
        sectionWords[off + 1] = sy;
        sectionWords[off + 2] = sz;
        sectionWords[off + 3] = GpuDrivenCullMath.packMetaWord(
                regionSlot, passIndex, true, effectiveSliceMask, verified, localIdx);
        sectionWords[off + 4] = baseVertex;
        sectionWords[off + 5] = firstIndex;
        sectionWords[off + 6] = (int) facingList;
        sectionWords[off + 7] = (int) (facingList >>> 32);
        sectionWords[off + 8] = GpuDrivenCullMath.packU16Pair(qMinX, qMinY);
        sectionWords[off + 9] = GpuDrivenCullMath.packU16Pair(qMinZ, qMaxX);
        sectionWords[off + 10] = GpuDrivenCullMath.packU16Pair(qMaxY, qMaxZ);
        sectionWords[off + 11] = vc0;
        sectionWords[off + 12] = vc1;
        sectionWords[off + 13] = vc2;
        sectionWords[off + 14] = vc3;
        sectionWords[off + 15] = vc4;
        sectionWords[off + 16] = vc5;
        sectionWords[off + 17] = vc6;
        sectionWords[off + 18] = 0;
        sectionWords[off + 19] = 0;

        markDirty(globalSlot);
        return globalSlot;
    }

    public boolean updateSectionBaseVertex(int regionSlot, int passIndex, int localIdx, int newBaseVertex) {
        int globalSlot = lookupGlobalSlot(regionSlot, passIndex, localIdx);
        if (globalSlot < 0) {
            return false;
        }
        int off = globalSlot * WORDS_PER_SECTION;
        if (sectionWords[off + 4] == newBaseVertex) {
            return false;
        }
        sectionWords[off + 4] = newBaseVertex;
        markDirty(globalSlot);
        return true;
    }

    public boolean removeSection(int regionSlot, int passIndex, int localIdx) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS
                || (passIndex & ~1) != 0
                || localIdx < 0 || localIdx >= SECTIONS_PER_REGION) {
            return false;
        }
        int bucket = (regionSlot << 1) | passIndex;
        int key = (bucket << 8) | localIdx;
        int globalSlot = localToGlobal[key];
        if (globalSlot < 0) {
            return false;
        }
        localToGlobal[key] = -1;
        deactivateGlobalSlot(globalSlot, bucket, passIndex);
        return true;
    }

    public void removePassStorage(int regionSlot, int passIndex) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS || (passIndex & ~1) != 0) {
            return;
        }
        int bucket = (regionSlot << 1) | passIndex;
        if (bucketActiveCount[bucket] == 0) {
            return;
        }
        int baseKey = bucket << 8;
        for (int localIdx = 0; localIdx < SECTIONS_PER_REGION; localIdx++) {
            int globalSlot = localToGlobal[baseKey + localIdx];
            if (globalSlot >= 0) {
                localToGlobal[baseKey + localIdx] = -1;
                deactivateGlobalSlot(globalSlot, bucket, passIndex);
            }
        }
    }

    public int lookupGlobalSlot(int regionSlot, int passIndex, int localIdx) {
        if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS
                || (passIndex & ~1) != 0
                || localIdx < 0 || localIdx >= SECTIONS_PER_REGION) {
            return -1;
        }
        return localToGlobal[(((regionSlot << 1) | passIndex) << 8) | localIdx];
    }

    public void copySlotWords(int globalSlot, int[] out20) {
        System.arraycopy(sectionWords, globalSlot * WORDS_PER_SECTION, out20, 0, WORDS_PER_SECTION);
    }

    public void markAllOccupiedDirty() {
        int hw = sectionHighWater;
        for (int i = 0; i < hw; i++) {
            if (slotOccupied[i]) {
                markDirty(i);
            }
        }
    }

    public int exportDirtyPatches(int[] outSlotIds, int[] outWords20) {
        int count = dirtyCount;
        if (count == 0) {
            return 0;
        }
        if (count > 1) {
            Arrays.sort(dirtySlotList, 0, count);
        }
        for (int i = 0; i < count; i++) {
            int slot = dirtySlotList[i];
            outSlotIds[i] = slot;
            System.arraycopy(
                    sectionWords,
                    slot * WORDS_PER_SECTION,
                    outWords20,
                    i * WORDS_PER_SECTION,
                    WORDS_PER_SECTION
            );
        }
        return count;
    }

    public void acknowledgeDirtyPatches(int exportedCount, int[] exportedSlotIds) {
        for (int i = 0; i < exportedCount; i++) {
            int slot = exportedSlotIds[i];
            if (slot >= 0 && slot < MAX_SECTIONS) {
                dirtyBitset[slot >>> 6] &= ~(1L << (slot & 63));
            }
        }
        dirtyCount = 0;
    }

    public void clearAll() {
        int hw = sectionHighWater;
        for (int i = 0; i < hw; i++) {
            if (slotOccupied[i]) {
                int off = i * WORDS_PER_SECTION;
                Arrays.fill(sectionWords, off, off + WORDS_PER_SECTION, 0);
                slotOccupied[i] = false;
                slotTotalVertices[i] = 0;
                markDirty(i);
            }
        }
        Arrays.fill(localToGlobal, -1);
        Arrays.fill(bucketActiveCount, 0);
        Arrays.fill(slotPosInBucket, -1);
        Arrays.fill(passActiveCount, 0);
        Arrays.fill(regionMaxSlotPlusOne, 0);
        Arrays.fill(regionMaxSlotDirty, false);
        Arrays.fill(regionSlotAllocated, false);
        Arrays.fill(regionPosInActive, -1);

        freeSectionTop = 0;
        nextFreshSectionSlot = 0;
        sectionHighWater = 0;
        activeSectionCount = 0;
        freeRegionTop = 0;
        nextFreshRegionSlot = 0;
        activeRegionCount = 0;
        maxSectionVertices = 0;
        maxVerticesDirty = false;
        overflowed = false;
    }

    private int allocateSectionSlot() {
        if (freeSectionTop > 0) {
            return freeSectionSlots[--freeSectionTop];
        }
        if (nextFreshSectionSlot < MAX_SECTIONS) {
            return nextFreshSectionSlot++;
        }
        overflowed = true;
        return -1;
    }

    private void deactivateGlobalSlot(int globalSlot, int bucket, int passIndex) {
        if (!slotOccupied[globalSlot]) {
            return;
        }
        int prevVerts = slotTotalVertices[globalSlot];
        slotOccupied[globalSlot] = false;
        slotTotalVertices[globalSlot] = 0;
        if (prevVerts > 0 && prevVerts == maxSectionVertices) {
            maxVerticesDirty = true;
        }

        int off = globalSlot * WORDS_PER_SECTION;
        Arrays.fill(sectionWords, off, off + WORDS_PER_SECTION, 0);
        markDirty(globalSlot);

        activeSectionCount = Math.max(0, activeSectionCount - 1);
        int bBase = bucket << 8;
        int bCount = bucketActiveCount[bucket];
        int pos = slotPosInBucket[globalSlot];
        if (pos >= 0 && pos < bCount) {
            int lastCount = bCount - 1;
            int lastSlot = bucketActiveSlots[bBase + lastCount];
            if (pos < lastCount) {
                bucketActiveSlots[bBase + pos] = lastSlot;
                slotPosInBucket[lastSlot] = pos;
            }
            bucketActiveCount[bucket] = lastCount;
        } else {
            bucketActiveCount[bucket] = Math.max(0, bCount - 1);
        }
        slotPosInBucket[globalSlot] = -1;
        passActiveCount[passIndex] = Math.max(0, passActiveCount[passIndex] - 1);
        int regionSlot = bucket >>> 1;
        if (bucketActiveCount[regionSlot << 1] == 0 && bucketActiveCount[(regionSlot << 1) | 1] == 0) {
            regionMaxSlotPlusOne[regionSlot] = 0;
            regionMaxSlotDirty[regionSlot] = false;
        } else if (globalSlot + 1 == regionMaxSlotPlusOne[regionSlot]) {
            regionMaxSlotDirty[regionSlot] = true;
        }
        freeSectionSlots[freeSectionTop++] = globalSlot;

        while (sectionHighWater > 0 && !slotOccupied[sectionHighWater - 1]) {
            sectionHighWater--;
        }
    }

    private void markDirty(int globalSlot) {
        int word = globalSlot >>> 6;
        long bit = 1L << (globalSlot & 63);
        if ((dirtyBitset[word] & bit) == 0L) {
            dirtyBitset[word] |= bit;
            dirtySlotList[dirtyCount++] = globalSlot;
        }
    }
}
