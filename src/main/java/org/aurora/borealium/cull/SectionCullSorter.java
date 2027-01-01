package org.aurora.borealium.cull;

import org.aurora.borealium.ffm.NativeFfmBridge;
import org.lwjgl.system.MemoryUtil;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Reusable zero-allocation off-heap workspace for batch tight-AABB frustum/fog/Hi-Z culling
 * and strict front-to-back O(N) radix sorting via Java 25 Panama FFM {@code critical(false)}
 * (with automatic JNI / pure-Java fallback).
 *
 * <p>All SoA arrays, frustum planes, stats, Hi-Z bitset, output indices, scratch, and the
 * 128-byte {@code BorealiumCullJob} descriptor live inside a single 128-byte-aligned off-heap
 * {@link MemorySegment} slab so Apple M4 cache lines never split across regions and FFM calls
 * pass a single pointer argument.</p>
 */
public final class SectionCullSorter {
    private static final int INITIAL_CAPACITY = 4096;
    private static final long CACHE_LINE = 128L;

    private static final long OFF_JOB     = 0L;                                          // 128 B
    private static final long OFF_FRUSTUM = OFF_JOB + NativeFfmBridge.CULL_JOB_SIZE;     // 128 B (96 B used)
    private static final long OFF_STATS   = OFF_FRUSTUM + CACHE_LINE;                    // 128 B (20 B used)
    private static final long OFF_ARRAYS  = OFF_STATS + CACHE_LINE;                      // 384 B

    private int capacity;
    private Arena slabArena;
    private MemorySegment slab;
    private MemorySegment jobSeg;
    private MemorySegment minXSeg;
    private MemorySegment outSortedSeg;
    private MemorySegment scratchSeg;

    private ByteBuffer minX;
    private ByteBuffer minY;
    private ByteBuffer minZ;
    private ByteBuffer maxX;
    private ByteBuffer maxY;
    private ByteBuffer maxZ;
    private ByteBuffer hizBitset;
    private ByteBuffer outSortedIndices;
    private ByteBuffer scratch;
    private ByteBuffer frustumPlanes;
    private ByteBuffer statsBuf;

    private long jobAddr;
    private long frustumPlanesAddr;
    private long statsBufAddr;
    private long minXAddr;
    private long minYAddr;
    private long minZAddr;
    private long maxXAddr;
    private long maxYAddr;
    private long maxZAddr;
    private long hizBitsetAddr;
    private long outSortedAddr;
    private long scratchAddr;
    private long scratchBytes;

    private final CullStats lastStats = new CullStats();

    public SectionCullSorter() {
        this(INITIAL_CAPACITY);
    }

    public SectionCullSorter(int initialCapacity) {
        ensureCapacity(Math.max(64, initialCapacity));
    }

    private static long align128(long bytes) {
        return (bytes + (CACHE_LINE - 1L)) & ~(CACHE_LINE - 1L);
    }

    private static ByteBuffer sliceBuffer(MemorySegment slab, long offset, long size) {
        return slab.asSlice(offset, size).asByteBuffer().order(ByteOrder.nativeOrder());
    }

    public void ensureCapacity(int requiredSections) {
        if (requiredSections <= capacity) {
            return;
        }
        int newCap = Math.max(capacity == 0 ? INITIAL_CAPACITY : capacity, 64);
        while (newCap < requiredSections) {
            newCap <<= 1;
        }

        long floatBytes = (long) newCap * Float.BYTES;
        long floatStride = align128(floatBytes);
        long bitsetBytes = Math.max((long) Long.BYTES, ((long) ((newCap + 63) >>> 6)) * Long.BYTES);
        long bitsetStride = align128(bitsetBytes);
        long outBytes = (long) newCap * Integer.BYTES;
        long outStride = align128(outBytes);
        long reqScratch = NativeCuller.requiredScratchBytes(newCap);
        long scratchStride = align128(reqScratch);

        long offMinX = OFF_ARRAYS;
        long offMinY = offMinX + floatStride;
        long offMinZ = offMinY + floatStride;
        long offMaxX = offMinZ + floatStride;
        long offMaxY = offMaxX + floatStride;
        long offMaxZ = offMaxY + floatStride;
        long offHiz  = offMaxZ + floatStride;
        long offOut  = offHiz + bitsetStride;
        long offScr  = offOut + outStride;
        long totalBytes = offScr + scratchStride;

        Arena nextArena = Arena.ofAuto();
        MemorySegment nextSlab = nextArena.allocate(totalBytes, CACHE_LINE);

        // Preserve any previously written frustum planes across capacity growth.
        if (this.slab != null) {
            MemorySegment.copy(this.slab, OFF_FRUSTUM, nextSlab, OFF_FRUSTUM, 24L * Float.BYTES);
        }

        this.capacity = newCap;
        this.slabArena = nextArena;
        this.slab = nextSlab;
        this.jobSeg = nextSlab.asSlice(OFF_JOB, NativeFfmBridge.CULL_JOB_SIZE);
        this.minXSeg = nextSlab.asSlice(offMinX, floatBytes);
        this.outSortedSeg = nextSlab.asSlice(offOut, outBytes);
        this.scratchSeg = nextSlab.asSlice(offScr, reqScratch);

        this.frustumPlanes = sliceBuffer(nextSlab, OFF_FRUSTUM, 24L * Float.BYTES);
        this.statsBuf = sliceBuffer(nextSlab, OFF_STATS, 5L * Integer.BYTES);
        this.minX = sliceBuffer(nextSlab, offMinX, floatBytes);
        this.minY = sliceBuffer(nextSlab, offMinY, floatBytes);
        this.minZ = sliceBuffer(nextSlab, offMinZ, floatBytes);
        this.maxX = sliceBuffer(nextSlab, offMaxX, floatBytes);
        this.maxY = sliceBuffer(nextSlab, offMaxY, floatBytes);
        this.maxZ = sliceBuffer(nextSlab, offMaxZ, floatBytes);
        this.hizBitset = sliceBuffer(nextSlab, offHiz, bitsetBytes);
        this.outSortedIndices = sliceBuffer(nextSlab, offOut, outBytes);
        this.scratch = sliceBuffer(nextSlab, offScr, reqScratch);

        long base = nextSlab.address();
        this.jobAddr = base + OFF_JOB;
        this.frustumPlanesAddr = base + OFF_FRUSTUM;
        this.statsBufAddr = base + OFF_STATS;
        this.minXAddr = base + offMinX;
        this.minYAddr = base + offMinY;
        this.minZAddr = base + offMinZ;
        this.maxXAddr = base + offMaxX;
        this.maxYAddr = base + offMaxY;
        this.maxZAddr = base + offMaxZ;
        this.hizBitsetAddr = base + offHiz;
        this.outSortedAddr = base + offOut;
        this.scratchAddr = base + offScr;
        this.scratchBytes = reqScratch;

        // Pre-populate invariant off-heap pointers in BorealiumCullJob header.
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_MIN_X, minXAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_MIN_Y, minYAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_MIN_Z, minZAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_MAX_X, maxXAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_MAX_Y, maxYAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_MAX_Z, maxZAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_OUT_INDICES, outSortedAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_SCRATCH, scratchAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_STATS, statsBufAddr);
        MemoryUtil.memPutLong(jobAddr + NativeFfmBridge.CULL_OFF_SCRATCH_BYTES, reqScratch);
        MemoryUtil.memPutInt(jobAddr + NativeFfmBridge.CULL_OFF_FLAGS, 0);
        MemoryUtil.memPutFloat(jobAddr + NativeFfmBridge.CULL_OFF_CIRCULAR_RD, 0.0f);
    }

    public int capacity() {
        return capacity;
    }

    /**
     * Writes one section's AABB into the SoA off-heap buffers at {@code index}.
     * Caller must invoke {@link #ensureCapacity(int)} beforehand.
     */
    public void setSectionBounds(
            int index,
            float x0, float y0, float z0,
            float x1, float y1, float z1
    ) {
        long off = ((long) index) << 2;
        MemoryUtil.memPutFloat(minXAddr + off, x0);
        MemoryUtil.memPutFloat(minYAddr + off, y0);
        MemoryUtil.memPutFloat(minZAddr + off, z0);
        MemoryUtil.memPutFloat(maxXAddr + off, x1);
        MemoryUtil.memPutFloat(maxYAddr + off, y1);
        MemoryUtil.memPutFloat(maxZAddr + off, z1);
    }

    /**
     * Writes one frustum plane {@code [a, b, c, d]} (inside iff {@code a*x + b*y + c*z + d >= 0}).
     */
    public void setFrustumPlane(int planeIndex, float a, float b, float c, float d) {
        long base = frustumPlanesAddr + (((long) planeIndex) << 4);
        MemoryUtil.memPutFloat(base, a);
        MemoryUtil.memPutFloat(base + 4L, b);
        MemoryUtil.memPutFloat(base + 8L, c);
        MemoryUtil.memPutFloat(base + 12L, d);
    }

    /**
     * Bulk-copies 24 floats (6 planes x [a, b, c, d]) into the frustum buffer.
     */
    public void setFrustumPlanes(float[] planes24) {
        long base = frustumPlanesAddr;
        for (int i = 0; i < 24; i++) {
            MemoryUtil.memPutFloat(base + (((long) i) << 2), planes24[i]);
        }
    }

    /**
     * Direct access to the native-endian Hi-Z bitset buffer (bit {@code i} == 1 -> visible).
     */
    public ByteBuffer hizBitsetBuffer() {
        return hizBitset;
    }

    /**
     * Direct access to the sorted output indices buffer after {@link #cullAndSort}.
     */
    public ByteBuffer sortedIndicesBuffer() {
        return outSortedIndices;
    }

    public int getSortedIndex(int position) {
        return MemoryUtil.memGetInt(outSortedAddr + (((long) position) << 2));
    }

    public CullStats lastStats() {
        return lastStats;
    }

    /**
     * Runs native NEON/scalar culling and strict front-to-back radix sort over {@code count} sections.
     * Uses Panama FFM {@code critical(false)} when available, falling back seamlessly to JNI/Java.
     */
    public int cullAndSort(
            int count,
            boolean useFrustum,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            boolean useHizBitset
    ) {
        return cullAndSort(count, useFrustum, camX, camY, camZ, fogCutoffDist, useHizBitset, 0.0f);
    }

    /**
     * Runs native NEON/scalar culling (with optional horizontal circular render-distance cutoff)
     * and strict front-to-back radix sort over {@code count} sections.
     * Uses Panama FFM {@code critical(false)} when available, falling back seamlessly to JNI/Java.
     */
    public int cullAndSort(
            int count,
            boolean useFrustum,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            boolean useHizBitset,
            float circularRdCutoffDist
    ) {
        if (count <= 0) {
            lastStats.reset();
            return 0;
        }
        ensureCapacity(count);

        int visible;
        if (NativeFfmBridge.isCullAvailable()) {
            long jAddr = this.jobAddr;
            MemoryUtil.memPutLong(jAddr + NativeFfmBridge.CULL_OFF_FRUSTUM, useFrustum ? frustumPlanesAddr : 0L);
            MemoryUtil.memPutLong(jAddr + NativeFfmBridge.CULL_OFF_HIZ, useHizBitset ? hizBitsetAddr : 0L);
            MemoryUtil.memPutInt(jAddr + NativeFfmBridge.CULL_OFF_COUNT, count);
            MemoryUtil.memPutFloat(jAddr + NativeFfmBridge.CULL_OFF_CAM_X, camX);
            MemoryUtil.memPutFloat(jAddr + NativeFfmBridge.CULL_OFF_CAM_Y, camY);
            MemoryUtil.memPutFloat(jAddr + NativeFfmBridge.CULL_OFF_CAM_Z, camZ);
            MemoryUtil.memPutFloat(jAddr + NativeFfmBridge.CULL_OFF_FOG_DIST, fogCutoffDist);
            MemoryUtil.memPutFloat(jAddr + NativeFfmBridge.CULL_OFF_CIRCULAR_RD, circularRdCutoffDist);
            visible = NativeFfmBridge.cullAndSortJob(this.jobSeg);
        } else {
            visible = NativeCuller.cullAndSortDirect(
                    count,
                    minX, minY, minZ,
                    maxX, maxY, maxZ,
                    useFrustum ? frustumPlanes : null,
                    camX, camY, camZ,
                    fogCutoffDist,
                    circularRdCutoffDist,
                    useHizBitset ? hizBitset : null,
                    outSortedIndices,
                    scratch,
                    statsBuf
            );
        }

        if (visible < 0) {
            throw new IllegalStateException("Native cullAndSort failed for count=" + count);
        }
        long sAddr = statsBufAddr;
        lastStats.submitted = MemoryUtil.memGetInt(sAddr);
        lastStats.frustumCulled = MemoryUtil.memGetInt(sAddr + 4L);
        lastStats.fogCulled = MemoryUtil.memGetInt(sAddr + 8L);
        lastStats.hizCulled = MemoryUtil.memGetInt(sAddr + 12L);
        lastStats.visible = MemoryUtil.memGetInt(sAddr + 16L);
        return visible;
    }

    /**
     * Convenience front-to-back radix sort for arbitrary float squared distances stored in
     * {@code distSq[0..count-1]}, writing sorted indices to {@link #sortedIndicesBuffer()}.
     */
    public int radixSortFrontToBack(float[] distSq, int count) {
        if (count <= 0) {
            return 0;
        }
        ensureCapacity(count);
        long dst = minXAddr;
        for (int i = 0; i < count; i++) {
            MemoryUtil.memPutFloat(dst + (((long) i) << 2), distSq[i]);
        }
        int res;
        if (NativeFfmBridge.isRadixSortAvailable()) {
            res = NativeFfmBridge.radixSortFrontToBack(count, minXSeg, outSortedSeg, scratchSeg, scratchBytes);
        } else {
            res = NativeCuller.radixSortFrontToBackDirect(count, minX, outSortedIndices, scratch);
        }
        if (res < 0) {
            throw new IllegalStateException("Native radixSort failed for count=" + count);
        }
        return res;
    }

    /**
     * Explicit JNI invocation path sharing this workspace's off-heap slab (used for FFM vs JNI parity tests).
     */
    int cullAndSortViaJni(
            int count,
            boolean useFrustum,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            boolean useHizBitset
    ) {
        return cullAndSortViaJni(count, useFrustum, camX, camY, camZ, fogCutoffDist, useHizBitset, 0.0f);
    }

    int cullAndSortViaJni(
            int count,
            boolean useFrustum,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            boolean useHizBitset,
            float circularRdCutoffDist
    ) {
        if (count <= 0) {
            lastStats.reset();
            return 0;
        }
        ensureCapacity(count);
        int visible = NativeCuller.cullAndSortDirect(
                count,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                useFrustum ? frustumPlanes : null,
                camX, camY, camZ,
                fogCutoffDist,
                circularRdCutoffDist,
                useHizBitset ? hizBitset : null,
                outSortedIndices,
                scratch,
                statsBuf
        );
        if (visible < 0) {
            throw new IllegalStateException("Native JNI cullAndSort failed for count=" + count);
        }
        long sAddr = statsBufAddr;
        lastStats.submitted = MemoryUtil.memGetInt(sAddr);
        lastStats.frustumCulled = MemoryUtil.memGetInt(sAddr + 4L);
        lastStats.fogCulled = MemoryUtil.memGetInt(sAddr + 8L);
        lastStats.hizCulled = MemoryUtil.memGetInt(sAddr + 12L);
        lastStats.visible = MemoryUtil.memGetInt(sAddr + 16L);
        return visible;
    }

    /**
     * Explicit pure-Java fallback path sharing this workspace's off-heap slab (used for native vs Java parity tests).
     */
    int cullAndSortViaJavaFallback(
            int count,
            boolean useFrustum,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            boolean useHizBitset,
            float circularRdCutoffDist
    ) {
        if (count <= 0) {
            lastStats.reset();
            return 0;
        }
        ensureCapacity(count);
        int visible = NativeCuller.javaFallbackCullAndSortDirect(
                count,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                useFrustum ? frustumPlanes : null,
                camX, camY, camZ,
                fogCutoffDist,
                circularRdCutoffDist,
                useHizBitset ? hizBitset : null,
                outSortedIndices,
                scratch,
                statsBuf
        );
        if (visible < 0) {
            throw new IllegalStateException("Java fallback cullAndSort failed for count=" + count);
        }
        long sAddr = statsBufAddr;
        lastStats.submitted = MemoryUtil.memGetInt(sAddr);
        lastStats.frustumCulled = MemoryUtil.memGetInt(sAddr + 4L);
        lastStats.fogCulled = MemoryUtil.memGetInt(sAddr + 8L);
        lastStats.hizCulled = MemoryUtil.memGetInt(sAddr + 12L);
        lastStats.visible = MemoryUtil.memGetInt(sAddr + 16L);
        return visible;
    }
}
