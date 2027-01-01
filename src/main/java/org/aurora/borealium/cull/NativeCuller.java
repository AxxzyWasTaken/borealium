package org.aurora.borealium.cull;

import org.aurora.borealium.api.BorealiumNative;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * JNI bridge to {@code borealium_cull_and_sort_sections} and {@code borealium_radix_sort_front_to_back}
 * in {@code libborealium_native.so}, with a zero-allocation bit-exact pure-Java fallback when
 * the native library is unavailable.
 */
public final class NativeCuller {
    private static final boolean NATIVE_READY;
    private static final boolean NEON_ACTIVE;

    private static final class FallbackScratch {
        final float[] pa = new float[6];
        final float[] pb = new float[6];
        final float[] pc = new float[6];
        final float[] pd = new float[6];
        final boolean[] pxPos = new boolean[6];
        final boolean[] pyPos = new boolean[6];
        final boolean[] pzPos = new boolean[6];
        final int[] histLo = new int[256];
        final int[] histHi = new int[256];
    }

    private static final ThreadLocal<FallbackScratch> FALLBACK_SCRATCH =
            ThreadLocal.withInitial(FallbackScratch::new);

    static {
        boolean loaded = BorealiumNative.ensureLoaded();
        boolean ready = false;
        boolean neon = false;
        if (loaded) {
            try {
                neon = nativeIsNeonEnabled() != 0;
                ready = true;
            } catch (UnsatisfiedLinkError ignored) {
                ready = false;
                neon = false;
            }
        }
        NATIVE_READY = ready;
        NEON_ACTIVE = neon;
    }

    private NativeCuller() {}

    public static boolean isNativeAvailable() {
        return NATIVE_READY;
    }

    public static boolean isNeonEnabled() {
        return NEON_ACTIVE;
    }

    public static int requiredScratchBytes(int maxSections) {
        return Math.max(0, maxSections) * 16;
    }

    /**
     * Exact Java mirror of {@code borealium_quantize_dist_sq(float)} in {@code borealium_cull.h}.
     */
    public static int quantizeDistSq(float distSq) {
        if (!(distSq > 0.0f)) {
            return (distSq == 0.0f) ? 0 : 0xFFFF;
        }
        return (Float.floatToRawIntBits(distSq) >>> 15) & 0xFFFF;
    }

    /**
     * Executes batch tight-AABB frustum + cylindrical fog + optional Hi-Z culling and
     * strict front-to-back 2-pass 8-bit O(N) radix sort using off-heap direct buffers.
     *
     * @return number of visible sections written to {@code outSortedIndices}, or {@code -1} on invalid args
     */
    public static int cullAndSortDirect(
            int count,
            ByteBuffer minX, ByteBuffer minY, ByteBuffer minZ,
            ByteBuffer maxX, ByteBuffer maxY, ByteBuffer maxZ,
            ByteBuffer frustumPlanes,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            ByteBuffer hizBitset,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch,
            ByteBuffer outStats
    ) {
        return cullAndSortDirect(
                count,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                frustumPlanes,
                camX, camY, camZ,
                fogCutoffDist,
                0.0f,
                hizBitset,
                outSortedIndices,
                scratch,
                outStats
        );
    }

    /**
     * Extended overload adding horizontal (XZ-only, Y-unbounded) circular render-distance culling.
     * Pass {@code circularRdCutoffDist <= 0.0f} (or non-finite) to disable.
     */
    public static int cullAndSortDirect(
            int count,
            ByteBuffer minX, ByteBuffer minY, ByteBuffer minZ,
            ByteBuffer maxX, ByteBuffer maxY, ByteBuffer maxZ,
            ByteBuffer frustumPlanes,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            float circularRdCutoffDist,
            ByteBuffer hizBitset,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch,
            ByteBuffer outStats
    ) {
        if (NATIVE_READY) {
            return nativeCullAndSortDirectEx(
                    count,
                    minX, minY, minZ,
                    maxX, maxY, maxZ,
                    frustumPlanes,
                    camX, camY, camZ,
                    fogCutoffDist,
                    circularRdCutoffDist,
                    hizBitset,
                    outSortedIndices,
                    scratch,
                    outStats
            );
        }
        return javaFallbackCullAndSortDirect(
                count,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                frustumPlanes,
                camX, camY, camZ,
                fogCutoffDist,
                circularRdCutoffDist,
                hizBitset,
                outSortedIndices,
                scratch,
                outStats
        );
    }

    public static int radixSortFrontToBackDirect(
            int count,
            ByteBuffer distSq,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch
    ) {
        if (NATIVE_READY) {
            return nativeRadixSortDirect(count, distSq, outSortedIndices, scratch);
        }
        return javaFallbackRadixSortDirect(count, distSq, outSortedIndices, scratch);
    }

    /* ==================== Native JNI declarations ==================== */

    private static native int nativeIsNeonEnabled();

    private static native int nativeCullAndSortDirect(
            int count,
            ByteBuffer minX, ByteBuffer minY, ByteBuffer minZ,
            ByteBuffer maxX, ByteBuffer maxY, ByteBuffer maxZ,
            ByteBuffer frustumPlanes,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            ByteBuffer hizBitset,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch,
            ByteBuffer outStats
    );

    private static native int nativeCullAndSortDirectEx(
            int count,
            ByteBuffer minX, ByteBuffer minY, ByteBuffer minZ,
            ByteBuffer maxX, ByteBuffer maxY, ByteBuffer maxZ,
            ByteBuffer frustumPlanes,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            float circularRdCutoffDist,
            ByteBuffer hizBitset,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch,
            ByteBuffer outStats
    );

    private static native int nativeRadixSortDirect(
            int count,
            ByteBuffer distSq,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch
    );

    /* ==================== Zero-allocation bit-exact pure-Java fallback ==================== */

    static int javaFallbackCullAndSortDirect(
            int count,
            ByteBuffer minX, ByteBuffer minY, ByteBuffer minZ,
            ByteBuffer maxX, ByteBuffer maxY, ByteBuffer maxZ,
            ByteBuffer frustumPlanes,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            ByteBuffer hizBitset,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch,
            ByteBuffer outStats
    ) {
        return javaFallbackCullAndSortDirect(
                count,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                frustumPlanes,
                camX, camY, camZ,
                fogCutoffDist,
                0.0f,
                hizBitset,
                outSortedIndices,
                scratch,
                outStats
        );
    }

    static int javaFallbackCullAndSortDirect(
            int count,
            ByteBuffer minX, ByteBuffer minY, ByteBuffer minZ,
            ByteBuffer maxX, ByteBuffer maxY, ByteBuffer maxZ,
            ByteBuffer frustumPlanes,
            float camX, float camY, float camZ,
            float fogCutoffDist,
            float circularRdCutoffDist,
            ByteBuffer hizBitset,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch,
            ByteBuffer outStats
    ) {
        if (count < 0) return -1;
        if (count == 0) {
            if (outStats != null) {
                for (int k = 0; k < 5; k++) outStats.putInt(k << 2, 0);
            }
            return 0;
        }
        if (minX == null || minY == null || minZ == null ||
                maxX == null || maxY == null || maxZ == null ||
                outSortedIndices == null || scratch == null ||
                scratch.capacity() < count * 16) {
            return -1;
        }

        boolean doFrustum = frustumPlanes != null;
        boolean doFog = fogCutoffDist > 0.0f && Float.isFinite(fogCutoffDist);
        boolean doCircularRd = circularRdCutoffDist > 0.0f && Float.isFinite(circularRdCutoffDist);
        float fogDistSq = doFog ? fogCutoffDist * fogCutoffDist : 0.0f;
        float circularRdSq = doCircularRd ? circularRdCutoffDist * circularRdCutoffDist : 0.0f;

        FallbackScratch fs = FALLBACK_SCRATCH.get();
        float[] pa = fs.pa;
        float[] pb = fs.pb;
        float[] pc = fs.pc;
        float[] pd = fs.pd;
        boolean[] pxPos = fs.pxPos;
        boolean[] pyPos = fs.pyPos;
        boolean[] pzPos = fs.pzPos;
        if (doFrustum) {
            for (int p = 0; p < 6; p++) {
                int base = p * 16;
                pa[p] = frustumPlanes.getFloat(base);
                pb[p] = frustumPlanes.getFloat(base + 4);
                pc[p] = frustumPlanes.getFloat(base + 8);
                pd[p] = frustumPlanes.getFloat(base + 12);
                pxPos[p] = pa[p] >= 0.0f;
                pyPos[p] = pb[p] >= 0.0f;
                pzPos[p] = pc[p] >= 0.0f;
            }
        }

        int[] histLo = fs.histLo;
        int[] histHi = fs.histHi;
        Arrays.fill(histLo, 0);
        Arrays.fill(histHi, 0);

        int frustumCulled = 0;
        int fogCulled = 0;
        int hizCulled = 0;
        int visCount = 0;

        for (int i = 0; i < count; i++) {
            int off = i << 2;
            float x0 = minX.getFloat(off);
            float y0 = minY.getFloat(off);
            float z0 = minZ.getFloat(off);
            float x1 = maxX.getFloat(off);
            float y1 = maxY.getFloat(off);
            float z1 = maxZ.getFloat(off);

            boolean inFrustum = (x0 <= x1 && y0 <= y1 && z0 <= z1);
            if (inFrustum && doFrustum) {
                for (int p = 0; p < 6; p++) {
                    float vx = pxPos[p] ? x1 : x0;
                    float vy = pyPos[p] ? y1 : y0;
                    float vz = pzPos[p] ? z1 : z0;
                    float dot = ((pd[p] + pa[p] * vx) + pb[p] * vy) + pc[p] * vz;
                    if (!(dot >= 0.0f)) {
                        inFrustum = false;
                        break;
                    }
                }
            }
            if (!inFrustum) {
                frustumCulled++;
                continue;
            }

            if (doCircularRd) {
                float dxRd = Math.max(0.0f, Math.max(x0 - camX, camX - x1));
                float dzRd = Math.max(0.0f, Math.max(z0 - camZ, camZ - z1));
                if (!((dxRd * dxRd + dzRd * dzRd) <= circularRdSq)) {
                    fogCulled++;
                    continue;
                }
            }

            if (doFog) {
                float dx = Math.max(0.0f, Math.max(x0 - camX, camX - x1));
                float dy = Math.max(0.0f, Math.max(y0 - camY, camY - y1));
                float dz = Math.max(0.0f, Math.max(z0 - camZ, camZ - z1));
                float horizSq = dx * dx + dz * dz;
                if (!(horizSq <= fogDistSq && dy <= fogCutoffDist)) {
                    fogCulled++;
                    continue;
                }
            }

            if (hizBitset != null) {
                long word = hizBitset.getLong((i >>> 6) << 3);
                if (((word >>> (i & 63)) & 1L) == 0L) {
                    hizCulled++;
                    continue;
                }
            }

            float cx = (x0 + x1) * 0.5f - camX;
            float cy = (y0 + y1) * 0.5f - camY;
            float cz = (z0 + z1) * 0.5f - camZ;
            float d2 = (cx * cx + cy * cy) + cz * cz;
            int key = quantizeDistSq(d2);
            long packed = (((long) key) << 32) | (i & 0xFFFFFFFFL);
            scratch.putLong(visCount << 3, packed);
            visCount++;
            histLo[key & 0xFF]++;
            histHi[(key >>> 8) & 0xFF]++;
        }

        radixSortScratch2Pass(visCount, count, scratch, histLo, histHi, outSortedIndices);

        if (outStats != null) {
            outStats.putInt(0, count);
            outStats.putInt(4, frustumCulled);
            outStats.putInt(8, fogCulled);
            outStats.putInt(12, hizCulled);
            outStats.putInt(16, visCount);
        }
        return visCount;
    }

    static int javaFallbackRadixSortDirect(
            int count,
            ByteBuffer distSq,
            ByteBuffer outSortedIndices,
            ByteBuffer scratch
    ) {
        if (count < 0) return -1;
        if (count == 0) return 0;
        if (distSq == null || outSortedIndices == null || scratch == null ||
                scratch.capacity() < count * 16) {
            return -1;
        }
        FallbackScratch fs = FALLBACK_SCRATCH.get();
        int[] histLo = fs.histLo;
        int[] histHi = fs.histHi;
        Arrays.fill(histLo, 0);
        Arrays.fill(histHi, 0);
        for (int i = 0; i < count; i++) {
            int key = quantizeDistSq(distSq.getFloat(i << 2));
            long packed = (((long) key) << 32) | (i & 0xFFFFFFFFL);
            scratch.putLong(i << 3, packed);
            histLo[key & 0xFF]++;
            histHi[(key >>> 8) & 0xFF]++;
        }
        radixSortScratch2Pass(count, count, scratch, histLo, histHi, outSortedIndices);
        return count;
    }

    private static void radixSortScratch2Pass(
            int n,
            int totalCapacityCount,
            ByteBuffer scratch,
            int[] histLo,
            int[] histHi,
            ByteBuffer outSortedIndices
    ) {
        if (n == 0) return;
        if (n == 1) {
            outSortedIndices.putInt(0, (int) scratch.getLong(0));
            return;
        }
        boolean skipLo = false;
        boolean skipHi = false;
        int sumLo = 0;
        int sumHi = 0;
        for (int b = 0; b < 256; b++) {
            int cLo = histLo[b];
            if (cLo == n) skipLo = true;
            histLo[b] = sumLo;
            sumLo += cLo;

            int cHi = histHi[b];
            if (cHi == n) skipHi = true;
            histHi[b] = sumHi;
            sumHi += cHi;
        }
        if (skipLo && skipHi) {
            for (int i = 0; i < n; i++) {
                outSortedIndices.putInt(i << 2, (int) scratch.getLong(i << 3));
            }
            return;
        }
        int baseB = totalCapacityCount << 3;
        int pass2Base = 0;
        if (!skipLo) {
            if (skipHi) {
                for (int i = 0; i < n; i++) {
                    long p = scratch.getLong(i << 3);
                    int bucket = (int) ((p >>> 32) & 0xFFL);
                    int dst = histLo[bucket]++;
                    outSortedIndices.putInt(dst << 2, (int) p);
                }
                return;
            }
            for (int i = 0; i < n; i++) {
                long p = scratch.getLong(i << 3);
                int bucket = (int) ((p >>> 32) & 0xFFL);
                int dst = histLo[bucket]++;
                scratch.putLong(baseB + (dst << 3), p);
            }
            pass2Base = baseB;
        }
        for (int i = 0; i < n; i++) {
            long p = scratch.getLong(pass2Base + (i << 3));
            int bucket = (int) ((p >>> 40) & 0xFFL);
            int dst = histHi[bucket]++;
            outSortedIndices.putInt(dst << 2, (int) p);
        }
    }
}
