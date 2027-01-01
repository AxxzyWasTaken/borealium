package org.aurora.borealium.hiz2;

import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.util.iterator.ByteIterator;
import org.aurora.borealium.mixin.t5.ChunkRenderListAccessor;

import java.util.Arrays;
import java.util.Iterator;

/**
 * Per-{@link RenderRegion} 256-bit ({@code long[4]}) visibility mask delta tracker.
 *
 * <p>Solves Sodium's stale cached {@code MultiDrawBatch} hole bug while preserving 100% of
 * Track 7 indirect draw coalescing: triggers {@code region.clearCachedBatchFor(pass)} ONLY
 * for regions whose 256-bit section visibility mask actually changed since the previous frame.
 *
 * <p>Zero per-frame heap allocations: uses an open-addressed primitive map keyed by
 * {@code RenderRegion.key(rx, ry, rz)} with automatic stale-entry reclamation.
 */
public final class RegionVisibilityDiffTracker {
    @FunctionalInterface
    public interface SectionVisibilityQuery {
        boolean isSectionVisible(int sectionX, int sectionY, int sectionZ);
    }

    @FunctionalInterface
    public interface RegionBatchInvalidator {
        void invalidateRegion(long regionKey);
    }

    private static final long EMPTY_KEY = Long.MIN_VALUE;
    private static final int INITIAL_CAPACITY = 256;
    private static final int PRUNE_INTERVAL_FRAMES = 512;
    private static final int STALE_REGION_AGE_FRAMES = 600;

    private long[] keys;
    private long[] masks; /* 4 longs per slot */
    private int[] lastSeenFrame;
    private int size = 0;
    private int resizeThreshold;
    private int frameCounter = 0;

    private long lastRegionsChecked = 0L;
    private long lastRegionsInvalidated = 0L;

    public RegionVisibilityDiffTracker() {
        allocate(INITIAL_CAPACITY);
    }

    private void allocate(int capacity) {
        this.keys = new long[capacity];
        Arrays.fill(this.keys, EMPTY_KEY);
        this.masks = new long[capacity << 2];
        this.lastSeenFrame = new int[capacity];
        this.size = 0;
        this.resizeThreshold = (capacity * 2) / 3;
    }

    public void reset() {
        Arrays.fill(this.keys, EMPTY_KEY);
        this.size = 0;
        this.frameCounter = 0;
        this.lastRegionsChecked = 0L;
        this.lastRegionsInvalidated = 0L;
    }

    public int trackedRegionCount() {
        return size;
    }

    public long lastRegionsChecked() {
        return lastRegionsChecked;
    }

    public long lastRegionsInvalidated() {
        return lastRegionsInvalidated;
    }

    /**
     * Compares a region's 256-bit visibility mask against its previously cached mask and
     * updates the stored state. Unseen regions default to all-visible ({@code -1L, -1L, -1L, -1L})
     * so regions with zero culled sections incur zero invalidations.
     *
     * @return {@code true} iff at least one bit in the 256-bit mask changed
     */
    public boolean updateAndCheckChanged(long regionKey, long m0, long m1, long m2, long m3) {
        long safeKey = (regionKey == EMPTY_KEY) ? 0L : regionKey;
        if (size >= resizeThreshold) {
            rehash(keys.length << 1);
        }
        int mask = keys.length - 1;
        int idx = slotFor(safeKey, mask);
        while (true) {
            long k = keys[idx];
            if (k == safeKey) {
                int base = idx << 2;
                long diff = (masks[base] ^ m0)
                        | (masks[base + 1] ^ m1)
                        | (masks[base + 2] ^ m2)
                        | (masks[base + 3] ^ m3);
                boolean allVisible = (m0 & m1 & m2 & m3) == -1L;
                if (allVisible) {
                    removeSlot(idx);
                    return diff != 0L;
                }
                lastSeenFrame[idx] = frameCounter;
                if (diff != 0L) {
                    masks[base] = m0;
                    masks[base + 1] = m1;
                    masks[base + 2] = m2;
                    masks[base + 3] = m3;
                    return true;
                }
                return false;
            }
            if (k == EMPTY_KEY) {
                /* First observation: Sodium's cached batch assumes all 256 sections visible (~0L). */
                boolean changed = ((m0 & m1 & m2 & m3) != -1L);
                if (changed) {
                    keys[idx] = safeKey;
                    int base = idx << 2;
                    masks[base] = m0;
                    masks[base + 1] = m1;
                    masks[base + 2] = m2;
                    masks[base + 3] = m3;
                    lastSeenFrame[idx] = frameCounter;
                    size++;
                }
                return changed;
            }
            idx = (idx + 1) & mask;
        }
    }

    /**
     * Evaluates every active {@link RenderRegion} in {@code renderLists} and calls
     * {@code region.clearCachedBatchFor(pass)} ONLY for regions whose 256-bit visibility
     * mask actually changed since the last frame.
     *
     * @return number of regions invalidated this frame
     */
    public int invalidateChangedRegions(
            ChunkRenderListIterable renderLists,
            TerrainRenderPass[] passes,
            SectionVisibilityQuery visQuery
    ) {
        if (renderLists == null || passes == null || passes.length == 0 || visQuery == null) {
            return 0;
        }
        frameCounter++;
        int checked = 0;
        int invalidated = 0;

        Iterator<ChunkRenderList> it = renderLists.iterator(false);
        while (it.hasNext()) {
            ChunkRenderList list = it.next();
            if (list == null) continue;
            int geomCount = list.getSectionsWithGeometryCount();
            if (geomCount <= 0) continue;

            RenderRegion region = list.getRegion();
            if (region == null) continue;

            checked++;
            long m0 = -1L, m1 = -1L, m2 = -1L, m3 = -1L;

            int regChunkX = region.getChunkX();
            int regChunkY = region.getChunkY();
            int regChunkZ = region.getChunkZ();

            if ((Object) list instanceof ChunkRenderListAccessor acc) {
                byte[] secBytes = acc.borealium$getSectionsWithGeometry();
                for (int i = 0; i < geomCount; i++) {
                    int localIdx = secBytes[i] & 0xFF;
                    int sx = regChunkX + LocalSectionIndex.unpackX(localIdx);
                    int sy = regChunkY + LocalSectionIndex.unpackY(localIdx);
                    int sz = regChunkZ + LocalSectionIndex.unpackZ(localIdx);
                    if (!visQuery.isSectionVisible(sx, sy, sz)) {
                        long bit = 1L << (localIdx & 63);
                        switch (localIdx >>> 6) {
                            case 0 -> m0 &= ~bit;
                            case 1 -> m1 &= ~bit;
                            case 2 -> m2 &= ~bit;
                            default -> m3 &= ~bit;
                        }
                    }
                }
            } else {
                ByteIterator secIt = list.sectionsWithGeometryIterator(false);
                while (secIt != null && secIt.hasNext()) {
                    int localIdx = secIt.nextByteAsInt();
                    int sx = regChunkX + LocalSectionIndex.unpackX(localIdx);
                    int sy = regChunkY + LocalSectionIndex.unpackY(localIdx);
                    int sz = regChunkZ + LocalSectionIndex.unpackZ(localIdx);
                    if (!visQuery.isSectionVisible(sx, sy, sz)) {
                        long bit = 1L << (localIdx & 63);
                        switch (localIdx >>> 6) {
                            case 0 -> m0 &= ~bit;
                            case 1 -> m1 &= ~bit;
                            case 2 -> m2 &= ~bit;
                            default -> m3 &= ~bit;
                        }
                    }
                }
            }

            long regionKey = RenderRegion.key(region.getX(), region.getY(), region.getZ());
            if (updateAndCheckChanged(regionKey, m0, m1, m2, m3)) {
                for (TerrainRenderPass pass : passes) {
                    if (pass != null) {
                        region.clearCachedBatchFor(pass);
                    }
                }
                invalidated++;
            }
        }

        lastRegionsChecked = checked;
        lastRegionsInvalidated = invalidated;
        maybePruneStaleEntries();
        return invalidated;
    }

    /**
     * Fast O(regions) healing pass used when Hi-Z culling is inactive ({@code SLEEP},
     * {@code COOLDOWN}, rapid-rotation bypass, or disabled): restores any previously-culled
     * {@link RenderRegion} cached batches to all-visible without touching per-section arrays,
     * and deletes healed entries immediately so {@link #trackedRegionCount()} drops to {@code 0}.
     */
    public int healAllVisibleRegions(
            ChunkRenderListIterable renderLists,
            TerrainRenderPass[] passes
    ) {
        if (size == 0 || renderLists == null || passes == null || passes.length == 0) {
            return 0;
        }
        frameCounter++;
        int checked = 0;
        int invalidated = 0;

        Iterator<ChunkRenderList> it = renderLists.iterator(false);
        while (it.hasNext() && size > 0) {
            ChunkRenderList list = it.next();
            if (list == null || list.getSectionsWithGeometryCount() <= 0) {
                continue;
            }
            RenderRegion region = list.getRegion();
            if (region == null) {
                continue;
            }
            checked++;
            long regionKey = RenderRegion.key(region.getX(), region.getY(), region.getZ());
            if (updateAndCheckChanged(regionKey, -1L, -1L, -1L, -1L)) {
                for (TerrainRenderPass pass : passes) {
                    if (pass != null) {
                        region.clearCachedBatchFor(pass);
                    }
                }
                invalidated++;
            }
        }

        lastRegionsChecked = checked;
        lastRegionsInvalidated = invalidated;
        maybePruneStaleEntries();
        return invalidated;
    }

    /**
     * Testable variant without Sodium {@link RenderRegion} instances: takes flat region keys
     * and 4-long masks, invoking {@code invalidator} ONLY for changed regions.
     */
    public int diffBatch(long[] regionKeys, long[] masks4, int regionCount, RegionBatchInvalidator invalidator) {
        frameCounter++;
        int invalidated = 0;
        for (int r = 0; r < regionCount; r++) {
            int base = r << 2;
            if (updateAndCheckChanged(regionKeys[r], masks4[base], masks4[base + 1], masks4[base + 2], masks4[base + 3])) {
                invalidated++;
                if (invalidator != null) {
                    invalidator.invalidateRegion(regionKeys[r]);
                }
            }
        }
        lastRegionsChecked = regionCount;
        lastRegionsInvalidated = invalidated;
        maybePruneStaleEntries();
        return invalidated;
    }

    private void removeSlot(int removeIdx) {
        int mask = keys.length - 1;
        int hole = removeIdx;
        int scan = (hole + 1) & mask;
        while (keys[scan] != EMPTY_KEY) {
            int home = slotFor(keys[scan], mask);
            if (((hole - home) & mask) < ((scan - home) & mask)) {
                keys[hole] = keys[scan];
                int hb = hole << 2;
                int sb = scan << 2;
                masks[hb] = masks[sb];
                masks[hb + 1] = masks[sb + 1];
                masks[hb + 2] = masks[sb + 2];
                masks[hb + 3] = masks[sb + 3];
                lastSeenFrame[hole] = lastSeenFrame[scan];
                hole = scan;
            }
            scan = (scan + 1) & mask;
        }
        keys[hole] = EMPTY_KEY;
        size--;
    }

    private void maybePruneStaleEntries() {
        if ((frameCounter & (PRUNE_INTERVAL_FRAMES - 1)) != 0 || size == 0) {
            return;
        }
        int cap = keys.length;
        int minFrame = frameCounter - STALE_REGION_AGE_FRAMES;
        long[] oldKeys = this.keys;
        long[] oldMasks = this.masks;
        int[] oldSeen = this.lastSeenFrame;

        long[] newKeys = new long[cap];
        Arrays.fill(newKeys, EMPTY_KEY);
        long[] newMasks = new long[cap << 2];
        int[] newSeen = new int[cap];
        int mask = cap - 1;
        int kept = 0;

        for (int i = 0; i < cap; i++) {
            long k = oldKeys[i];
            if (k == EMPTY_KEY) continue;
            if (oldSeen[i] < minFrame) {
                continue;
            }
            int ob = i << 2;
            int idx = slotFor(k, mask);
            while (newKeys[idx] != EMPTY_KEY) {
                idx = (idx + 1) & mask;
            }
            newKeys[idx] = k;
            int nb = idx << 2;
            newMasks[nb] = oldMasks[ob];
            newMasks[nb + 1] = oldMasks[ob + 1];
            newMasks[nb + 2] = oldMasks[ob + 2];
            newMasks[nb + 3] = oldMasks[ob + 3];
            newSeen[idx] = oldSeen[i];
            kept++;
        }
        this.keys = newKeys;
        this.masks = newMasks;
        this.lastSeenFrame = newSeen;
        this.size = kept;
    }

    private void rehash(int newCap) {
        long[] oldKeys = this.keys;
        long[] oldMasks = this.masks;
        int[] oldSeen = this.lastSeenFrame;

        long[] newKeys = new long[newCap];
        Arrays.fill(newKeys, EMPTY_KEY);
        long[] newMasks = new long[newCap << 2];
        int[] newSeen = new int[newCap];
        int mask = newCap - 1;

        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k != EMPTY_KEY) {
                int idx = slotFor(k, mask);
                while (newKeys[idx] != EMPTY_KEY) {
                    idx = (idx + 1) & mask;
                }
                newKeys[idx] = k;
                int ob = i << 2;
                int nb = idx << 2;
                newMasks[nb] = oldMasks[ob];
                newMasks[nb + 1] = oldMasks[ob + 1];
                newMasks[nb + 2] = oldMasks[ob + 2];
                newMasks[nb + 3] = oldMasks[ob + 3];
                newSeen[idx] = oldSeen[i];
            }
        }
        this.keys = newKeys;
        this.masks = newMasks;
        this.lastSeenFrame = newSeen;
        this.resizeThreshold = (newCap * 2) / 3;
    }

    private static int slotFor(long key, int mask) {
        long z = (key ^ (key >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (int) ((z ^ (z >>> 31)) & mask);
    }
}
