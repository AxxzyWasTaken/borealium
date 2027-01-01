package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import org.aurora.borealium.shader.CutoutGreedyTracker;

import java.util.Arrays;
import java.util.Iterator;

/**
 * Reusable flat struct-of-arrays (SoA) draw list for a single {@link TerrainRenderPass}
 * inside {@code DefaultChunkRenderer.render()}.
 *
 * <p>Eliminates per-frame {@code ChunkRenderListIterable} iterator traversal, per-region
 * {@code Map.get} lookups for {@code SectionRenderDataStorage} and {@code cachedBatches},
 * and per-region {@code GpuBuffer.slice()} allocations on steady frames while remaining
 * 100% immune to {@code ArenaAggregator} buffer resizes (by checking {@code GpuBuffer}
 * identity against {@link #cachedGeomBufs} before reusing {@link #cachedGeomSlices}).</p>
 */
public final class PreparedPassDraws {
    private static final int INITIAL_CAPACITY = 64;

    private RenderRegion.DeviceResources[] resources = new RenderRegion.DeviceResources[INITIAL_CAPACITY];
    private GpuBuffer[] cachedGeomBufs = new GpuBuffer[INITIAL_CAPACITY];
    private GpuBufferSlice[] cachedGeomSlices = new GpuBufferSlice[INITIAL_CAPACITY];
    private MultiDrawBatch[] batches = new MultiDrawBatch[INITIAL_CAPACITY];
    private int[] originX = new int[INITIAL_CAPACITY];
    private int[] originY = new int[INITIAL_CAPACITY];
    private int[] originZ = new int[INITIAL_CAPACITY];
    private long[] creationTime = new long[INITIAL_CAPACITY];
    private int[] regionId = new int[INITIAL_CAPACITY];
    private boolean[] cleanCutout = new boolean[INITIAL_CAPACITY];

    private int count;
    private int cleanCutoutCount;
    private int slimRegionCount;
    private int mixedRegionCount;
    private int greedyRegionCount;
    private int highWaterMark;

    // Cache validation key
    private Object cachedRenderLists;
    private long cachedPrepareSeq = Long.MIN_VALUE;
    private long cachedBatchEpoch = Long.MIN_VALUE;
    private long cachedCutoutEpoch = Long.MIN_VALUE;
    private boolean cachedUseTranslucentSorting;
    private boolean valid;

    public int count() {
        return count;
    }

    public int cleanCutoutCount() {
        return cleanCutoutCount;
    }

    public int slimRegionCount() {
        return slimRegionCount;
    }

    public int mixedRegionCount() {
        return mixedRegionCount;
    }

    public int greedyRegionCount() {
        return greedyRegionCount;
    }

    public boolean allCleanCutout() {
        return count > 0 && cleanCutoutCount == count;
    }

    public boolean noneCleanCutout() {
        return cleanCutoutCount == 0;
    }

    public boolean isValidFor(
            Object renderLists,
            long prepareSeq,
            long batchEpoch,
            boolean useTranslucentSorting) {
        return isValidFor(renderLists, prepareSeq, batchEpoch, 0L, useTranslucentSorting);
    }

    public boolean isValidFor(
            Object renderLists,
            long prepareSeq,
            long batchEpoch,
            long cutoutEpoch,
            boolean useTranslucentSorting) {
        return valid
                && cachedRenderLists == renderLists
                && cachedPrepareSeq == prepareSeq
                && cachedBatchEpoch == batchEpoch
                && cachedCutoutEpoch == cutoutEpoch
                && cachedUseTranslucentSorting == useTranslucentSorting;
    }

    /**
     * Populates this SoA from Sodium's active {@link ChunkRenderListIterable}, filtering down
     * to regions with non-null storage, non-null device resources, and non-empty cached batches.
     */
    public void rebuildFrom(
            ChunkRenderListIterable renderLists,
            TerrainRenderPass pass,
            long prepareSeq,
            long batchEpoch,
            boolean useTranslucentSorting) {
        rebuildFrom(renderLists, pass, prepareSeq, batchEpoch, 0L, false, useTranslucentSorting);
    }

    public void rebuildFrom(
            ChunkRenderListIterable renderLists,
            TerrainRenderPass pass,
            long prepareSeq,
            long batchEpoch,
            long cutoutEpoch,
            boolean trackCutoutCleanliness,
            boolean useTranslucentSorting) {
        beginRebuild();

        boolean translucent = pass.isTranslucent();
        boolean isCutoutPass = !translucent && pass.supportsFragmentDiscard();
        Iterator<ChunkRenderList> it = renderLists.iterator(translucent);
        while (it.hasNext()) {
            ChunkRenderList list = it.next();
            RenderRegion region = list.getRegion();
            SectionRenderDataStorage storage = region.getStorage(pass);
            if (storage == null) {
                continue;
            }
            RenderRegion.DeviceResources res = region.getResources();
            if (res == null) {
                continue;
            }
            boolean isSplitRegion = isCutoutPass
                    && region instanceof CutoutSplitRegionAccess splitAccess
                    && splitAccess.renderopt$isCutoutSplitActive();
            if (isSplitRegion) {
                MultiDrawBatch slimBatch = ((CutoutSplitRegionAccess) region).renderopt$getSlimCutoutBatch();
                MultiDrawBatch greedyBatch = region.getCachedBatch(pass);
                boolean hasSlim = slimBatch != null && !slimBatch.isEmpty();
                boolean hasGreedy = greedyBatch != null && !greedyBatch.isEmpty();
                if (!hasSlim && !hasGreedy) {
                    continue;
                }
                GpuBuffer geomBuf = res.getGeometryBuffer();
                GpuBufferSlice geomSlice = geomBuf != null ? geomBuf.slice() : null;
                int ox = region.getOriginX();
                int oy = region.getOriginY();
                int oz = region.getOriginZ();
                long createdMs = region.getCreationTime();
                int regId = region.getId();
                if (hasSlim) {
                    appendEntry(res, geomBuf, geomSlice, slimBatch, ox, oy, oz, createdMs, regId, trackCutoutCleanliness);
                }
                if (hasGreedy) {
                    appendEntry(res, geomBuf, geomSlice, greedyBatch, ox, oy, oz, createdMs, regId, false);
                }
                if (trackCutoutCleanliness) {
                    if (hasSlim && hasGreedy) {
                        this.mixedRegionCount++;
                    } else if (hasSlim) {
                        this.slimRegionCount++;
                    } else {
                        this.greedyRegionCount++;
                    }
                } else {
                    this.greedyRegionCount++;
                }
                continue;
            }

            MultiDrawBatch batch = region.getCachedBatch(pass);
            if (batch == null || batch.isEmpty()) {
                continue;
            }
            GpuBuffer geomBuf = res.getGeometryBuffer();
            GpuBufferSlice geomSlice = geomBuf != null ? geomBuf.slice() : null;
            int regId = region.getId();
            boolean isCleanCutout = trackCutoutCleanliness
                    && CutoutGreedyTracker.classifyRenderList(regId, list, storage) == CutoutGreedyTracker.CLASS_ALL_CLEAN;
            appendEntry(
                    res,
                    geomBuf,
                    geomSlice,
                    batch,
                    region.getOriginX(),
                    region.getOriginY(),
                    region.getOriginZ(),
                    region.getCreationTime(),
                    regId,
                    isCleanCutout);
            if (isCleanCutout) {
                this.slimRegionCount++;
            } else {
                this.greedyRegionCount++;
            }
        }

        finishRebuild(renderLists, prepareSeq, batchEpoch, cutoutEpoch, useTranslucentSorting);
    }

    /**
     * Package-visible low-level builder entrypoint used by both {@link #rebuildFrom} and unit tests.
     */
    public void beginRebuild() {
        this.count = 0;
        this.cleanCutoutCount = 0;
        this.slimRegionCount = 0;
        this.mixedRegionCount = 0;
        this.greedyRegionCount = 0;
        this.valid = false;
    }

    /**
     * Appends a per-section-split region's non-empty slim and/or greedy {@link MultiDrawBatch}
     * slices sharing the exact same region resources, geometry buffer/slice, origin, creation
     * time, and region ID.
     */
    public void appendSplitRegion(
            RenderRegion.DeviceResources res,
            GpuBuffer geomBuf,
            GpuBufferSlice geomSlice,
            MultiDrawBatch slimBatch,
            MultiDrawBatch greedyBatch,
            int ox,
            int oy,
            int oz,
            long createdMs,
            int id,
            boolean routeSlimToSlimPipeline) {
        boolean hasSlim = slimBatch != null && !slimBatch.isEmpty();
        boolean hasGreedy = greedyBatch != null && !greedyBatch.isEmpty();
        if (!hasSlim && !hasGreedy) {
            return;
        }
        if (hasSlim) {
            appendEntry(res, geomBuf, geomSlice, slimBatch, ox, oy, oz, createdMs, id, routeSlimToSlimPipeline);
        }
        if (hasGreedy) {
            appendEntry(res, geomBuf, geomSlice, greedyBatch, ox, oy, oz, createdMs, id, false);
        }
        if (routeSlimToSlimPipeline) {
            if (hasSlim && hasGreedy) {
                this.mixedRegionCount++;
            } else if (hasSlim) {
                this.slimRegionCount++;
            } else {
                this.greedyRegionCount++;
            }
        } else {
            this.greedyRegionCount++;
        }
    }

    public void appendEntry(
            RenderRegion.DeviceResources res,
            GpuBuffer geomBuf,
            GpuBufferSlice geomSlice,
            MultiDrawBatch batch,
            int ox,
            int oy,
            int oz,
            long createdMs,
            int id) {
        appendEntry(res, geomBuf, geomSlice, batch, ox, oy, oz, createdMs, id, false);
    }

    public void appendEntry(
            RenderRegion.DeviceResources res,
            GpuBuffer geomBuf,
            GpuBufferSlice geomSlice,
            MultiDrawBatch batch,
            int ox,
            int oy,
            int oz,
            long createdMs,
            int id,
            boolean isCleanCutout) {
        int idx = this.count;
        if (idx >= this.resources.length) {
            grow(idx + 1);
        }
        this.resources[idx] = res;
        this.cachedGeomBufs[idx] = geomBuf;
        this.cachedGeomSlices[idx] = geomSlice;
        this.batches[idx] = batch;
        this.originX[idx] = ox;
        this.originY[idx] = oy;
        this.originZ[idx] = oz;
        this.creationTime[idx] = createdMs;
        this.regionId[idx] = id;
        this.cleanCutout[idx] = isCleanCutout;
        if (isCleanCutout) {
            this.cleanCutoutCount++;
        }
        this.count = idx + 1;
    }

    public void finishRebuild(
            Object renderLists,
            long prepareSeq,
            long batchEpoch,
            boolean useTranslucentSorting) {
        finishRebuild(renderLists, prepareSeq, batchEpoch, 0L, useTranslucentSorting);
    }

    public void finishRebuild(
            Object renderLists,
            long prepareSeq,
            long batchEpoch,
            long cutoutEpoch,
            boolean useTranslucentSorting) {
        // Null out trailing references from larger previous frames so deleted regions can be GC'd.
        if (this.highWaterMark > this.count) {
            Arrays.fill(this.resources, this.count, this.highWaterMark, null);
            Arrays.fill(this.cachedGeomBufs, this.count, this.highWaterMark, null);
            Arrays.fill(this.cachedGeomSlices, this.count, this.highWaterMark, null);
            Arrays.fill(this.batches, this.count, this.highWaterMark, null);
        }
        this.highWaterMark = this.count;
        this.cachedRenderLists = renderLists;
        this.cachedPrepareSeq = prepareSeq;
        this.cachedBatchEpoch = batchEpoch;
        this.cachedCutoutEpoch = cutoutEpoch;
        this.cachedUseTranslucentSorting = useTranslucentSorting;
        this.valid = true;
    }

    public RenderRegion.DeviceResources resourcesAt(int i) {
        return resources[i];
    }

    public MultiDrawBatch batchAt(int i) {
        return batches[i];
    }

    public int originXAt(int i) {
        return originX[i];
    }

    public int originYAt(int i) {
        return originY[i];
    }

    public int originZAt(int i) {
        return originZ[i];
    }

    public long creationTimeAt(int i) {
        return creationTime[i];
    }

    public int regionIdAt(int i) {
        return regionId[i];
    }

    public boolean isCleanCutoutAt(int i) {
        return cleanCutout[i];
    }

    public GpuBuffer cachedGeomBufAt(int i) {
        return cachedGeomBufs[i];
    }

    public GpuBufferSlice cachedGeomSliceAt(int i) {
        return cachedGeomSlices[i];
    }

    /**
     * Resolves the current geometry {@link GpuBufferSlice} for slot {@code i}, reusing the
     * cached slice whenever the underlying {@link GpuBuffer} object has not changed (and
     * transparently refreshing if an {@code ArenaAggregator} resize swapped the buffer).
     */
    public GpuBufferSlice resolveGeometrySlice(int i, GpuBuffer currentGeomBuf) {
        GpuBufferSlice slice = cachedGeomSlices[i];
        if (currentGeomBuf != cachedGeomBufs[i] || slice == null) {
            cachedGeomBufs[i] = currentGeomBuf;
            slice = currentGeomBuf != null ? currentGeomBuf.slice() : null;
            cachedGeomSlices[i] = slice;
        }
        return slice;
    }

    /**
     * Clears all object references and invalidates the cache (e.g. on renderer deletion or disable).
     */
    public void invalidateAndClear() {
        int clearEnd = Math.max(this.count, this.highWaterMark);
        if (clearEnd > 0) {
            int limit = Math.min(clearEnd, this.resources.length);
            Arrays.fill(this.resources, 0, limit, null);
            Arrays.fill(this.cachedGeomBufs, 0, limit, null);
            Arrays.fill(this.cachedGeomSlices, 0, limit, null);
            Arrays.fill(this.batches, 0, limit, null);
        }
        this.count = 0;
        this.cleanCutoutCount = 0;
        this.slimRegionCount = 0;
        this.mixedRegionCount = 0;
        this.greedyRegionCount = 0;
        this.highWaterMark = 0;
        this.cachedRenderLists = null;
        this.cachedPrepareSeq = Long.MIN_VALUE;
        this.cachedBatchEpoch = Long.MIN_VALUE;
        this.cachedCutoutEpoch = Long.MIN_VALUE;
        this.cachedUseTranslucentSorting = false;
        this.valid = false;
    }

    public int capacity() {
        return resources.length;
    }

    private void grow(int minCapacity) {
        int newCap = Math.max(minCapacity, resources.length << 1);
        resources = Arrays.copyOf(resources, newCap);
        cachedGeomBufs = Arrays.copyOf(cachedGeomBufs, newCap);
        cachedGeomSlices = Arrays.copyOf(cachedGeomSlices, newCap);
        batches = Arrays.copyOf(batches, newCap);
        originX = Arrays.copyOf(originX, newCap);
        originY = Arrays.copyOf(originY, newCap);
        originZ = Arrays.copyOf(originZ, newCap);
        creationTime = Arrays.copyOf(creationTime, newCap);
        regionId = Arrays.copyOf(regionId, newCap);
        cleanCutout = Arrays.copyOf(cleanCutout, newCap);
    }
}
