package org.aurora.borealium.hiz2;

import org.aurora.borealium.api.BorealiumNative;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * JNI bridge to Phase 2 Wave 2E's Apple Silicon E-core NEON {@code 256x144} Reverse-Z
 * Software Hi-Z engine in {@code libborealium_native.so}.
 *
 * <p>All hot-path occluder, AABB, and visibility-bitset staging buffers are exposed as
 * zero-copy off-heap {@link ByteBuffer} views via {@code NewDirectByteBuffer} (zero JNI
 * array copies per frame).
 */
public final class SoftwareHiZNative {
    public static final int WIDTH = 256;
    public static final int HEIGHT = 144;
    public static final int SLOT_COUNT = 2;
    public static final int MAX_BOXES_PER_SECTION = 3;
    public static final int MAX_OCCLUDERS = 1024;
    public static final int MAX_SECTIONS = 65536;
    public static final int VIS_WORDS = MAX_SECTIONS / 32;

    private static final boolean NATIVE_READY;
    private static final boolean NEON_ENABLED;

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
        NEON_ENABLED = neon;
    }

    private SoftwareHiZNative() {}

    public static boolean isNativeAvailable() {
        return NATIVE_READY;
    }

    public static boolean isNeonEnabled() {
        return NEON_ENABLED;
    }

    /**
     * Packs local section box {@code [minX..maxXExcl) x [minY..maxYExcl) x [minZ..maxZExcl)}
     * (all coordinates in {@code [0..16]}) into 24 bits matching {@code borealium_pack_inscribed_box}.
     */
    public static int packBox(int minX, int minY, int minZ, int maxXExcl, int maxYExcl, int maxZExcl) {
        return (minX & 0xF)
                | ((minY & 0xF) << 4)
                | ((minZ & 0xF) << 8)
                | (((maxXExcl - 1) & 0xF) << 12)
                | (((maxYExcl - 1) & 0xF) << 16)
                | (((maxZExcl - 1) & 0xF) << 20);
    }

    public static int unpackMinX(int packed) { return packed & 0xF; }
    public static int unpackMinY(int packed) { return (packed >>> 4) & 0xF; }
    public static int unpackMinZ(int packed) { return (packed >>> 8) & 0xF; }
    public static int unpackMaxX(int packed) { return ((packed >>> 12) & 0xF) + 1; }
    public static int unpackMaxY(int packed) { return ((packed >>> 16) & 0xF) + 1; }
    public static int unpackMaxZ(int packed) { return ((packed >>> 20) & 0xF) + 1; }

    /**
     * Extracts up to 3 strictly inscribed solid AABBs from a 16x16x16 solid-only block mask
     * ({@code index = x | (z << 4) | (y << 8)}). Uses native C/SWAR when loaded, with a
     * bit-exact pure-Java fallback otherwise.
     */
    public static int extractInscribedBoxes(long[] mask64, int[] outBoxes3) {
        if (mask64 == null || mask64.length < 64 || outBoxes3 == null || outBoxes3.length < 3) {
            return 0;
        }
        if (NATIVE_READY) {
            return nativeExtractInscribedBoxes(mask64, outBoxes3);
        }
        return extractInscribedBoxesJava(mask64, outBoxes3);
    }

    public static long createContext() {
        return NATIVE_READY ? nativeCreate() : 0L;
    }

    public static void destroyContext(long ctxPtr) {
        if (NATIVE_READY && ctxPtr != 0L) {
            nativeDestroy(ctxPtr);
        }
    }

    public static ByteBuffer getOccluderBuffer(long ctxPtr, int slot) {
        if (!NATIVE_READY || ctxPtr == 0L) return null;
        ByteBuffer buf = nativeGetOccluderBuffer(ctxPtr, slot);
        return buf != null ? buf.order(ByteOrder.nativeOrder()) : null;
    }

    public static ByteBuffer getAabbBuffer(long ctxPtr, int slot) {
        if (!NATIVE_READY || ctxPtr == 0L) return null;
        ByteBuffer buf = nativeGetAabbBuffer(ctxPtr, slot);
        return buf != null ? buf.order(ByteOrder.nativeOrder()) : null;
    }

    public static ByteBuffer getVisBuffer(long ctxPtr, int slot) {
        if (!NATIVE_READY || ctxPtr == 0L) return null;
        ByteBuffer buf = nativeGetVisBuffer(ctxPtr, slot);
        return buf != null ? buf.order(ByteOrder.nativeOrder()) : null;
    }

    public static boolean submitAsync(
            long ctxPtr,
            int slot,
            float[] viewProj16,
            int occluderCount,
            int sectionCount,
            float expandMargin,
            float depthBias
    ) {
        if (!NATIVE_READY || ctxPtr == 0L) return false;
        return nativeSubmitAsync(ctxPtr, slot, viewProj16, occluderCount, sectionCount, expandMargin, depthBias);
    }

    public static int runSync(
            long ctxPtr,
            int slot,
            float[] viewProj16,
            int occluderCount,
            int sectionCount,
            float expandMargin,
            float depthBias
    ) {
        if (!NATIVE_READY || ctxPtr == 0L) return 0;
        return nativeRunSync(ctxPtr, slot, viewProj16, occluderCount, sectionCount, expandMargin, depthBias);
    }

    public static boolean isBusy(long ctxPtr) {
        return NATIVE_READY && ctxPtr != 0L && nativeIsBusy(ctxPtr);
    }

    public static boolean waitIdle(long ctxPtr, int timeoutMs) {
        if (!NATIVE_READY || ctxPtr == 0L) {
            return true;
        }
        return nativeWaitIdle(ctxPtr, Math.max(0, timeoutMs));
    }

    public static long completedGen(long ctxPtr) {
        return (NATIVE_READY && ctxPtr != 0L) ? nativeCompletedGen(ctxPtr) : 0L;
    }

    public static int completedSlot(long ctxPtr) {
        return (NATIVE_READY && ctxPtr != 0L) ? nativeCompletedSlot(ctxPtr) : -1;
    }

    public static int completedSections(long ctxPtr) {
        return (NATIVE_READY && ctxPtr != 0L) ? nativeCompletedSections(ctxPtr) : 0;
    }

    public static int completedCulled(long ctxPtr) {
        return (NATIVE_READY && ctxPtr != 0L) ? nativeCompletedCulled(ctxPtr) : 0;
    }

    public static long lastElapsedNs(long ctxPtr) {
        return (NATIVE_READY && ctxPtr != 0L) ? nativeLastElapsedNs(ctxPtr) : 0L;
    }

    /* ==================== Native JNI declarations ==================== */

    private static native int nativeIsNeonEnabled();

    private static native int nativeExtractInscribedBoxes(long[] mask64, int[] outBoxes3);

    private static native long nativeCreate();

    private static native void nativeDestroy(long ctxPtr);

    private static native ByteBuffer nativeGetOccluderBuffer(long ctxPtr, int slot);

    private static native ByteBuffer nativeGetAabbBuffer(long ctxPtr, int slot);

    private static native ByteBuffer nativeGetVisBuffer(long ctxPtr, int slot);

    private static native boolean nativeSubmitAsync(
            long ctxPtr, int slot, float[] viewProj16,
            int occluderCount, int sectionCount,
            float expandMargin, float depthBias);

    private static native int nativeRunSync(
            long ctxPtr, int slot, float[] viewProj16,
            int occluderCount, int sectionCount,
            float expandMargin, float depthBias);

    private static native boolean nativeIsBusy(long ctxPtr);

    private static native boolean nativeWaitIdle(long ctxPtr, int timeoutMs);

    private static native long nativeCompletedGen(long ctxPtr);

    private static native int nativeCompletedSlot(long ctxPtr);

    private static native int nativeCompletedSections(long ctxPtr);

    private static native int nativeCompletedCulled(long ctxPtr);

    private static native long nativeLastElapsedNs(long ctxPtr);

    /* ==================== Bit-exact pure-Java extractor fallback ==================== */

    static int extractInscribedBoxesJava(long[] mask, int[] outBoxes) {
        long orAll = 0L;
        long andAll = -1L;
        for (int i = 0; i < 64; i++) {
            orAll |= mask[i];
            andAll &= mask[i];
        }
        if (orAll == 0L) return 0;
        if (andAll == -1L) {
            outBoxes[0] = packBox(0, 0, 0, 16, 16, 16);
            return 1;
        }

        int[][] slices = new int[16][16];
        int totalSolid = 0;
        for (int y = 0; y < 16; y++) {
            for (int q = 0; q < 4; q++) {
                long w = mask[y * 4 + q];
                slices[y][q * 4] = (int) (w & 0xFFFFL);
                slices[y][q * 4 + 1] = (int) ((w >>> 16) & 0xFFFFL);
                slices[y][q * 4 + 2] = (int) ((w >>> 32) & 0xFFFFL);
                slices[y][q * 4 + 3] = (int) ((w >>> 48) & 0xFFFFL);
                totalSolid += Long.bitCount(w);
            }
        }
        if (totalSolid < 24) return 0;

        int[] acc = new int[16];
        int[] heights = new int[16];
        int[] stack = new int[17];
        int boxCount = 0;

        for (int iter = 0; iter < MAX_BOXES_PER_SECTION; iter++) {
            if (totalSolid < 24) break;
            int bestScore = 0;
            int bx0 = 0, bx1 = 0, by0 = 0, by1 = 0, bz0 = 0, bz1 = 0;

            for (int y0 = 0; y0 < 16; y0++) {
                int accBits = 0;
                for (int z = 0; z < 16; z++) {
                    acc[z] = slices[y0][z];
                    accBits += Integer.bitCount(acc[z]);
                }
                if (accBits == 0) continue;

                for (int y1 = y0; y1 < 16; y1++) {
                    if (y1 > y0) {
                        accBits = 0;
                        for (int z = 0; z < 16; z++) {
                            acc[z] &= slices[y1][z];
                            accBits += Integer.bitCount(acc[z]);
                        }
                        if (accBits == 0) break;
                    }
                    int dy = y1 - y0 + 1;
                    int maxVol = dy * accBits;
                    int maxF = Math.max(accBits, 16 * dy);
                    if (maxVol < 32 && maxF < 24) continue;
                    if (maxVol + 2 * maxF <= bestScore) continue;

                    if (y1 + 1 < 16) {
                        boolean subNext = true;
                        for (int z = 0; z < 16; z++) {
                            if ((acc[z] & slices[y1 + 1][z]) != acc[z]) {
                                subNext = false;
                                break;
                            }
                        }
                        if (subNext) continue;
                    }
                    if (y0 > 0) {
                        boolean subPrev = true;
                        for (int z = 0; z < 16; z++) {
                            if ((acc[z] & slices[y0 - 1][z]) != acc[z]) {
                                subPrev = false;
                                break;
                            }
                        }
                        if (subPrev) continue;
                    }

                    Arrays.fill(heights, 0);
                    for (int z = 0; z < 16; z++) {
                        int row = acc[z];
                        if (row == 0) {
                            Arrays.fill(heights, 0);
                            continue;
                        }
                        for (int x = 0; x < 16; x++) {
                            heights[x] = (((row >>> x) & 1) != 0) ? (heights[x] + 1) : 0;
                        }
                        int top = 0;
                        for (int x = 0; x <= 16; x++) {
                            int curH = (x < 16) ? heights[x] : 0;
                            while (top > 0 && heights[stack[top - 1]] > curH) {
                                int dz = heights[stack[--top]];
                                int x0 = (top == 0) ? 0 : (stack[top - 1] + 1);
                                int x1 = x - 1;
                                int dx = x1 - x0 + 1;
                                int vol = dx * dy * dz;
                                int maxFace = Math.max(dx * dy, Math.max(dx * dz, dy * dz));
                                if (vol >= 32 || maxFace >= 24) {
                                    int score = vol + 2 * maxFace;
                                    if (score > bestScore) {
                                        bestScore = score;
                                        bx0 = x0; bx1 = x1;
                                        by0 = y0; by1 = y1;
                                        bz0 = z + 1 - dz; bz1 = z;
                                    }
                                }
                            }
                            stack[top++] = x;
                        }
                    }
                }
            }

            if (bestScore == 0) break;
            outBoxes[boxCount++] = packBox(bx0, by0, bz0, bx1 + 1, by1 + 1, bz1 + 1);
            int dx = bx1 - bx0 + 1;
            int xMask = (dx == 16) ? 0xFFFF : (((1 << dx) - 1) << bx0);
            int invMask = (~xMask) & 0xFFFF;
            totalSolid = Math.max(0, totalSolid - dx * (by1 - by0 + 1) * (bz1 - bz0 + 1));
            for (int y = by0; y <= by1; y++) {
                for (int z = bz0; z <= bz1; z++) {
                    slices[y][z] &= invMask;
                }
            }
        }
        return boxCount;
    }
}
