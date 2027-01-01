package org.aurora.borealium.gpudriven;

import org.joml.Matrix4fc;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java math and bit-exact CPU mirror of {@code native/shaders/gpu_driven_cull.comp}.
 *
 * <p>Provides production helpers (conservative tight-AABB quantization, Vulkan {@code [0, 1]}
 * 6-plane frustum extraction for standard-Z / reverse-Z / infinite reverse-Z, metadata packing,
 * region-level frustum tests) alongside exact reference implementations of the two-phase compute
 * shader's culling, slice-coalescing, and subgroup-ballot compaction logic for deterministic testing.</p>
 */
public final class GpuDrivenCullMath {
    public static final int MAX_SECTIONS = 65536;
    public static final int MAX_REGION_SLOTS = 1024;
    public static final int PASSES_PER_REGION = 2;
    public static final int MAX_BUCKETS = MAX_REGION_SLOTS * PASSES_PER_REGION;
    public static final int MAX_DRAWS_PER_BUCKET = 1024;
    public static final int MAX_TOTAL_DRAWS = 262144;
    public static final int MAX_HIZ_DIM = 512;
    public static final int WORDS_PER_SECTION = 20;
    public static final int CAMERA_UBO_WORDS = 80;

    public static final int REGION_VIS_WORDS = MAX_REGION_SLOTS * 8;
    public static final int BUCKET_BASE_WORD_OFFSET = REGION_VIS_WORDS;
    public static final int BUCKET_MAX_WORD_OFFSET = REGION_VIS_WORDS + MAX_BUCKETS;
    public static final int FRAME_VIS_WORDS = REGION_VIS_WORDS + MAX_BUCKETS * 2;

    public static final int META_REGION_MASK = 0xFFF;
    public static final int META_PASS_BIT = 1 << 12;
    public static final int META_ACTIVE_BIT = 1 << 13;
    public static final int META_SLICE_SHIFT = 14;
    public static final int META_SLICE_MASK = 0x7F;
    public static final int META_BOUNDS_BIT = 1 << 21;
    public static final int META_LOCAL_SHIFT = 22;
    public static final int META_LOCAL_MASK = 0xFF;

    public static final float QUANT_MIN = -4.0f;
    public static final float QUANT_SPAN = 24.0f;
    public static final float QUANT_MAX = QUANT_MIN + QUANT_SPAN;
    public static final float INV_U16 = 1.0f / 65535.0f;

    public static final float DEFAULT_FRUSTUM_AABB_MARGIN = 0.25f;
    public static final float DEFAULT_HIZ_EXPAND_MARGIN = 0.25f;
    public static final float DEFAULT_DEPTH_BIAS = 1e-4f;
    public static final float DEFAULT_NEAR_PLANE = 0.05f;

    private static final float PLANE_EPS = 1e-7f;

    private GpuDrivenCullMath() {}

    /**
     * Conservatively quantizes a minimum local section coordinate into {@code [0..65535]} using
     * {@code floor}, guaranteeing {@code dequantCoord(quantizeMin(v)) <= v} for every finite
     * {@code v in [-4.0, 20.0]}. Non-finite values clamp to {@code 0} ({@code -4.0f}).
     */
    public static int quantizeMin(float value) {
        if (!Float.isFinite(value) || value <= QUANT_MIN) {
            return 0;
        }
        if (value >= QUANT_MAX) {
            return 65535;
        }
        double scaled = ((double) value - (double) QUANT_MIN) / (double) QUANT_SPAN * 65535.0;
        int q = (int) Math.floor(scaled);
        if (q < 0) return 0;
        if (q > 65535) return 65535;
        while (q > 0 && dequantCoord(q) > value) {
            q--;
        }
        return q;
    }

    /**
     * Conservatively quantizes a maximum local section coordinate into {@code [0..65535]} using
     * {@code ceil}, guaranteeing {@code dequantCoord(quantizeMax(v)) >= v} for every finite
     * {@code v in [-4.0, 20.0]}. Non-finite values clamp to {@code 65535} ({@code +20.0f}).
     */
    public static int quantizeMax(float value) {
        if (!Float.isFinite(value) || value >= QUANT_MAX) {
            return 65535;
        }
        if (value <= QUANT_MIN) {
            return 0;
        }
        double scaled = ((double) value - (double) QUANT_MIN) / (double) QUANT_SPAN * 65535.0;
        int q = (int) Math.ceil(scaled);
        if (q < 0) return 0;
        if (q > 65535) return 65535;
        while (q < 65535 && dequantCoord(q) < value) {
            q++;
        }
        return q;
    }

    /**
     * Exact Java counterpart of {@code dequantCoord} in {@code gpu_driven_cull.comp}.
     */
    public static float dequantCoord(int q) {
        return QUANT_MIN + ((float) (q & 0xFFFF) * INV_U16) * QUANT_SPAN;
    }

    public static int packMetaWord(
            int regionSlot,
            int passIndex,
            boolean active,
            int sliceMask,
            boolean boundsValid,
            int localIdx
    ) {
        return (regionSlot & META_REGION_MASK)
                | ((passIndex & 1) << 12)
                | (active ? META_ACTIVE_BIT : 0)
                | ((sliceMask & META_SLICE_MASK) << META_SLICE_SHIFT)
                | (boundsValid ? META_BOUNDS_BIT : 0)
                | ((localIdx & META_LOCAL_MASK) << META_LOCAL_SHIFT);
    }

    public static int packU16Pair(int lo, int hi) {
        return (lo & 0xFFFF) | ((hi & 0xFFFF) << 16);
    }

    /**
     * Detects reverse-Z projection matrices (near = 1.0, far = 0.0) in Vulkan {@code [0, 1]} clip
     * space, matching MC 26.3's {@code Projection.java}.
     */
    public static boolean isReverseZ(Matrix4fc projection) {
        if (projection == null) {
            return false;
        }
        return projection.m22() > 0.0f || projection.m32() > 0.0f;
    }

    /**
     * Extracts the perspective near-plane distance cleanly for standard-Z, finite reverse-Z, and
     * infinite reverse-Z Vulkan {@code [0, 1]} projection matrices.
     */
    public static float extractNearPlane(Matrix4fc projection, boolean reverseZ) {
        if (projection == null) {
            return DEFAULT_NEAR_PLANE;
        }
        float m22 = projection.m22();
        float m32 = projection.m32();
        float near;
        if (reverseZ) {
            float denom = 1.0f + m22;
            near = Math.abs(denom) > PLANE_EPS ? (m32 / denom) : DEFAULT_NEAR_PLANE;
        } else {
            near = Math.abs(m22) > PLANE_EPS ? (m32 / m22) : DEFAULT_NEAR_PLANE;
        }
        if (!Float.isFinite(near) || near <= 0.0f) {
            return DEFAULT_NEAR_PLANE;
        }
        if (near < 0.01f) return 0.01f;
        if (near > 2.0f) return 2.0f;
        return near;
    }

    /**
     * Extracts 6 normalized inward-facing clip planes from a Vulkan {@code [0, 1]} depth
     * View-Projection matrix into {@code outPlanes24[0..23]} ({@code [nx, ny, nz, d] * 6}).
     */
    public static void extractFrustumPlanes(Matrix4fc viewProj, float[] outPlanes24) {
        float r0x = viewProj.m00(), r0y = viewProj.m10(), r0z = viewProj.m20(), r0w = viewProj.m30();
        float r1x = viewProj.m01(), r1y = viewProj.m11(), r1z = viewProj.m21(), r1w = viewProj.m31();
        float r2x = viewProj.m02(), r2y = viewProj.m12(), r2z = viewProj.m22(), r2w = viewProj.m32();
        float r3x = viewProj.m03(), r3y = viewProj.m13(), r3z = viewProj.m23(), r3w = viewProj.m33();

        writeNormalizedPlane(outPlanes24, 0,  r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w);
        writeNormalizedPlane(outPlanes24, 4,  r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w);
        writeNormalizedPlane(outPlanes24, 8,  r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w);
        writeNormalizedPlane(outPlanes24, 12, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w);
        writeNormalizedPlane(outPlanes24, 16, r2x,       r2y,       r2z,       r2w);
        writeNormalizedPlane(outPlanes24, 20, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w);
    }

    private static void writeNormalizedPlane(float[] out, int off, float a, float b, float c, float d) {
        if (!Float.isFinite(a) || !Float.isFinite(b) || !Float.isFinite(c) || !Float.isFinite(d)) {
            out[off] = 0.0f;
            out[off + 1] = 0.0f;
            out[off + 2] = 0.0f;
            out[off + 3] = 1.0f;
            return;
        }
        double len = Math.sqrt((double) a * a + (double) b * b + (double) c * c);
        if (len < PLANE_EPS) {
            out[off] = 0.0f;
            out[off + 1] = 0.0f;
            out[off + 2] = 0.0f;
            out[off + 3] = (d >= 0.0f) ? 1.0f : -1.0f;
            return;
        }
        float invLen = (float) (1.0 / len);
        out[off] = a * invLen;
        out[off + 1] = b * invLen;
        out[off + 2] = c * invLen;
        out[off + 3] = d * invLen;
    }

    /**
     * Exact positive-vertex 6-plane frustum AABB test matching {@code testFrustum} in
     * {@code gpu_driven_cull.comp}.
     */
    public static boolean testFrustumAabb(
            float[] planes24,
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ
    ) {
        for (int i = 0; i < 6; i++) {
            int off = i << 2;
            float nx = planes24[off];
            float ny = planes24[off + 1];
            float nz = planes24[off + 2];
            float d = planes24[off + 3];
            float px = nx >= 0.0f ? maxX : minX;
            float py = ny >= 0.0f ? maxY : minY;
            float pz = nz >= 0.0f ? maxZ : minZ;
            if (nx * px + ny * py + nz * pz + d < 0.0f) {
                return false;
            }
        }
        return true;
    }

    /**
     * Exact negative-coordinate-safe within-1-chunk guard matching {@code gpu_driven_cull.comp}.
     */
    public static boolean isWithinOneChunk(
            int sx, int sy, int sz,
            int camIntX, int camIntY, int camIntZ,
            float camFracX, float camFracY, float camFracZ
    ) {
        int camSecX = (camIntX + (int) Math.floor(camFracX)) >> 4;
        int camSecY = (camIntY + (int) Math.floor(camFracY)) >> 4;
        int camSecZ = (camIntZ + (int) Math.floor(camFracZ)) >> 4;
        return Math.abs(sx - camSecX) <= 1
                && Math.abs(sy - camSecY) <= 1
                && Math.abs(sz - camSecZ) <= 1;
    }

    /**
     * Exact 6-direction normal-cone visible-face mask matching Sodium's
     * {@code DefaultChunkRenderer.getVisibleFaces} and {@code computeVisibleFacings} in
     * {@code gpu_driven_cull.comp}.
     */
    public static int computeVisibleFacings(
            int sx, int sy, int sz,
            int camIntX, int camIntY, int camIntZ,
            boolean useBlockFaceCulling
    ) {
        if (!useBlockFaceCulling) {
            return 0x7F;
        }
        int bx0 = sx * 16;
        int by0 = sy * 16;
        int bz0 = sz * 16;
        int bx1 = bx0 + 16;
        int by1 = by0 + 16;
        int bz1 = bz0 + 16;

        int mask = 1 << 6;
        if (camIntX > bx0 - 3) mask |= 1 << 0;
        if (camIntY > by0 - 3) mask |= 1 << 1;
        if (camIntZ > bz0 - 3) mask |= 1 << 2;
        if (camIntX < bx1 + 3) mask |= 1 << 3;
        if (camIntY < by1 + 3) mask |= 1 << 4;
        if (camIntZ < bz1 + 3) mask |= 1 << 5;
        return mask;
    }

    /**
     * Exact CPU mirror of {@code testHiZ} in {@code gpu_driven_cull.comp} (used for both
     * Phase 1 previous-frame Hi-Z and Phase 2 current-frame opaque-only Hi-Z).
     */
    public static boolean testHiZ(
            int sx, int sy, int sz,
            float localMinX, float localMinY, float localMinZ,
            float localMaxX, float localMaxY, float localMaxZ,
            float currMinX, float currMinY, float currMinZ,
            float currMaxX, float currMaxY, float currMaxZ,
            int refCamIntX, int refCamIntY, int refCamIntZ,
            float refCamFracX, float refCamFracY, float refCamFracZ,
            Matrix4fc refViewProj,
            float expand,
            float nearPlaneParam,
            float baseBias,
            boolean reverseZ,
            int hizW,
            int hizH,
            float[][] hizPyramid
    ) {
        // Guard 1: Current camera inside expanded AABB -> visible.
        float cPad = expand + 1.0f;
        if (currMinX - cPad <= 0.0f && currMinY - cPad <= 0.0f && currMinZ - cPad <= 0.0f
                && currMaxX + cPad >= 0.0f && currMaxY + cPad >= 0.0f && currMaxZ + cPad >= 0.0f) {
            return true;
        }

        float refOx = (float) (sx * 16 - refCamIntX) - refCamFracX;
        float refOy = (float) (sy * 16 - refCamIntY) - refCamFracY;
        float refOz = (float) (sz * 16 - refCamIntZ) - refCamFracZ;

        float bMinX = refOx + localMinX - expand;
        float bMinY = refOy + localMinY - expand;
        float bMinZ = refOz + localMinZ - expand;
        float bMaxX = refOx + localMaxX + expand;
        float bMaxY = refOy + localMaxY + expand;
        float bMaxZ = refOz + localMaxZ + expand;

        // Guard 2: Reference camera inside expanded AABB -> visible.
        if (bMinX - 1.0f <= 0.0f && bMinY - 1.0f <= 0.0f && bMinZ - 1.0f <= 0.0f
                && bMaxX + 1.0f >= 0.0f && bMaxY + 1.0f >= 0.0f && bMaxZ + 1.0f >= 0.0f) {
            return true;
        }

        float nearPlane = Math.max(nearPlaneParam, 1e-4f);
        float ndcMinX = 1e9f, ndcMinY = 1e9f;
        float ndcMaxX = -1e9f, ndcMaxY = -1e9f;
        float minZ = 1e9f, maxZ = -1e9f;

        for (int i = 0; i < 8; i++) {
            float cx = ((i & 1) != 0) ? bMaxX : bMinX;
            float cy = ((i & 2) != 0) ? bMaxY : bMinY;
            float cz = ((i & 4) != 0) ? bMaxZ : bMinZ;

            float clipX = refViewProj.m00() * cx + refViewProj.m10() * cy + refViewProj.m20() * cz + refViewProj.m30();
            float clipY = refViewProj.m01() * cx + refViewProj.m11() * cy + refViewProj.m21() * cz + refViewProj.m31();
            float clipZ = refViewProj.m02() * cx + refViewProj.m12() * cy + refViewProj.m22() * cz + refViewProj.m32();
            float clipW = refViewProj.m03() * cx + refViewProj.m13() * cy + refViewProj.m23() * cz + refViewProj.m33();

            // Guard 3: Behind camera, straddling near plane, or NaN -> visible.
            if (!(clipW > nearPlane)) {
                return true;
            }
            if (reverseZ) {
                if (!(clipZ <= clipW)) {
                    return true;
                }
            } else {
                if (!(clipZ >= 0.0f)) {
                    return true;
                }
            }

            float invW = 1.0f / clipW;
            float nx = clipX * invW;
            float ny = clipY * invW;
            float nz = clipZ * invW;
            ndcMinX = Math.min(ndcMinX, nx);
            ndcMinY = Math.min(ndcMinY, ny);
            ndcMaxX = Math.max(ndcMaxX, nx);
            ndcMaxY = Math.max(ndcMaxY, ny);
            minZ = Math.min(minZ, nz);
            maxZ = Math.max(maxZ, nz);
        }

        float uvMinX = ndcMinX * 0.5f + 0.5f;
        float uvMinY = ndcMinY * 0.5f + 0.5f;
        float uvMaxX = ndcMaxX * 0.5f + 0.5f;
        float uvMaxY = ndcMaxY * 0.5f + 0.5f;

        // Guard 4: Offscreen in reference frame or NaN -> visible.
        if (!(uvMinX >= 0.0f && uvMinY >= 0.0f && uvMaxX <= 1.0f && uvMaxY <= 1.0f)) {
            return true;
        }

        int mipCount = hizPyramid != null ? hizPyramid.length : 0;
        if (hizW <= 0 || hizH <= 0 || mipCount <= 0) {
            return true;
        }

        float rectW = (uvMaxX - uvMinX) * (float) hizW;
        float rectH = (uvMaxY - uvMinY) * (float) hizH;
        float maxDim = Math.max(rectW, rectH);
        int mip = clampInt((int) Math.ceil(Math.log(Math.max(maxDim, 1.0f)) / Math.log(2.0)), 0, mipCount - 1);

        int mipW = Math.max(1, hizW >> mip);
        int mipH = Math.max(1, hizH >> mip);
        int tx0 = clampInt((int) Math.floor(uvMinX * mipW) - 1, 0, mipW - 1);
        int ty0 = clampInt((int) Math.floor(uvMinY * mipH) - 1, 0, mipH - 1);
        int tx1 = clampInt((int) Math.floor(uvMaxX * mipW) + 1, 0, mipW - 1);
        int ty1 = clampInt((int) Math.floor(uvMaxY * mipH) + 1, 0, mipH - 1);

        if ((tx1 - tx0) > 3 || (ty1 - ty0) > 3) {
            mip = Math.min(mip + 1, mipCount - 1);
            mipW = Math.max(1, hizW >> mip);
            mipH = Math.max(1, hizH >> mip);
            tx0 = clampInt((int) Math.floor(uvMinX * mipW) - 1, 0, mipW - 1);
            ty0 = clampInt((int) Math.floor(uvMinY * mipH) - 1, 0, mipH - 1);
            tx1 = clampInt((int) Math.floor(uvMaxX * mipW) + 1, 0, mipW - 1);
            ty1 = clampInt((int) Math.floor(uvMaxY * mipH) + 1, 0, mipH - 1);
        }

        float[] mipData = hizPyramid[mip];
        if (reverseZ) {
            float hizFar = 1.0f;
            for (int y = ty0; y <= ty1; y++) {
                int row = y * mipW;
                for (int x = tx0; x <= tx1; x++) {
                    hizFar = Math.min(hizFar, mipData[row + x]);
                }
            }
            float adaptiveBias = Math.min(baseBias, Math.max(hizFar * 1e-3f, 1e-6f));
            float boxClosestZ = clamp01(maxZ);
            return boxClosestZ >= (hizFar - adaptiveBias);
        } else {
            float hizFar = 0.0f;
            for (int y = ty0; y <= ty1; y++) {
                int row = y * mipW;
                for (int x = tx0; x <= tx1; x++) {
                    hizFar = Math.max(hizFar, mipData[row + x]);
                }
            }
            float boxClosestZ = clamp01(minZ);
            return boxClosestZ <= (hizFar + baseBias);
        }
    }

    /**
     * Backward-compatible alias for single-frame prev-Hi-Z testing.
     */
    public static boolean testPrevFrameHiZ(
            int sx, int sy, int sz,
            float localMinX, float localMinY, float localMinZ,
            float localMaxX, float localMaxY, float localMaxZ,
            float currMinX, float currMinY, float currMinZ,
            float currMaxX, float currMaxY, float currMaxZ,
            int prevCamIntX, int prevCamIntY, int prevCamIntZ,
            float prevCamFracX, float prevCamFracY, float prevCamFracZ,
            Matrix4fc prevViewProj,
            float expand,
            float nearPlaneParam,
            float depthBias,
            boolean reverseZ,
            int hizW,
            int hizH,
            float[][] hizPyramid
    ) {
        return testHiZ(
                sx, sy, sz,
                localMinX, localMinY, localMinZ,
                localMaxX, localMaxY, localMaxZ,
                currMinX, currMinY, currMinZ,
                currMaxX, currMaxY, currMaxZ,
                prevCamIntX, prevCamIntY, prevCamIntZ,
                prevCamFracX, prevCamFracY, prevCamFracZ,
                prevViewProj, expand, nearPlaneParam, depthBias, reverseZ,
                hizW, hizH, hizPyramid
        );
    }

    /**
     * Exact CPU simulator of the two-phase GPU occlusion culling pipeline in
     * {@code gpu_driven_cull.comp} (Phase 1 vs prev-frame Hi-Z -> Phase2Queue -> mid-frame
     * opaque-only Hi-Z -> Phase 2 indirect re-test with {@code currViewProj}).
     */
    public static TwoPhaseResult simulateTwoPhaseCull(
            int sx, int sy, int sz,
            float localMinX, float localMinY, float localMinZ,
            float localMaxX, float localMaxY, float localMaxZ,
            boolean boundsValid,
            boolean bfsVisible,
            int sliceMask,
            int currCamIntX, int currCamIntY, int currCamIntZ,
            float currCamFracX, float currCamFracY, float currCamFracZ,
            Matrix4fc currViewProj,
            int prevCamIntX, int prevCamIntY, int prevCamIntZ,
            float prevCamFracX, float prevCamFracY, float prevCamFracZ,
            Matrix4fc prevViewProj,
            boolean prevHiZValid,
            float[][] prevOpaqueHiZ,
            float[][] currOpaqueHiZ,
            int hizW, int hizH,
            boolean reverseZ,
            float nearPlane
    ) {
        if (!bfsVisible || (sliceMask & META_SLICE_MASK) == 0) {
            return new TwoPhaseResult(false, false, false);
        }

        float currOx = (float) (sx * 16 - currCamIntX) - currCamFracX;
        float currOy = (float) (sy * 16 - currCamIntY) - currCamFracY;
        float currOz = (float) (sz * 16 - currCamIntZ) - currCamFracZ;
        float aabbMinX = currOx + localMinX;
        float aabbMinY = currOy + localMinY;
        float aabbMinZ = currOz + localMinZ;
        float aabbMaxX = currOx + localMaxX;
        float aabbMaxY = currOy + localMaxY;
        float aabbMaxZ = currOz + localMaxZ;

        boolean withinOne = isWithinOneChunk(
                sx, sy, sz, currCamIntX, currCamIntY, currCamIntZ, currCamFracX, currCamFracY, currCamFracZ);
        float[] planes = new float[24];
        extractFrustumPlanes(currViewProj, planes);

        if (!withinOne && !testFrustumAabb(
                planes,
                aabbMinX - DEFAULT_FRUSTUM_AABB_MARGIN,
                aabbMinY - DEFAULT_FRUSTUM_AABB_MARGIN,
                aabbMinZ - DEFAULT_FRUSTUM_AABB_MARGIN,
                aabbMaxX + DEFAULT_FRUSTUM_AABB_MARGIN,
                aabbMaxY + DEFAULT_FRUSTUM_AABB_MARGIN,
                aabbMaxZ + DEFAULT_FRUSTUM_AABB_MARGIN)) {
            return new TwoPhaseResult(false, false, false);
        }

        int visFacings = computeVisibleFacings(sx, sy, sz, currCamIntX, currCamIntY, currCamIntZ, true);
        if ((sliceMask & visFacings) == 0) {
            return new TwoPhaseResult(false, false, false);
        }

        if (withinOne || !boundsValid || !prevHiZValid) {
            return new TwoPhaseResult(true, false, false);
        }

        // Phase 1 test against prev-frame Hi-Z
        boolean passP1 = testHiZ(
                sx, sy, sz,
                localMinX, localMinY, localMinZ, localMaxX, localMaxY, localMaxZ,
                aabbMinX, aabbMinY, aabbMinZ, aabbMaxX, aabbMaxY, aabbMaxZ,
                prevCamIntX, prevCamIntY, prevCamIntZ, prevCamFracX, prevCamFracY, prevCamFracZ,
                prevViewProj, DEFAULT_HIZ_EXPAND_MARGIN, nearPlane, DEFAULT_DEPTH_BIAS, reverseZ,
                hizW, hizH, prevOpaqueHiZ
        );
        if (passP1) {
            return new TwoPhaseResult(true, false, false);
        }

        // Deferred to Phase 2 queue -> retested against fresh current-frame opaque Hi-Z using currViewProj!
        boolean passP2 = testHiZ(
                sx, sy, sz,
                localMinX, localMinY, localMinZ, localMaxX, localMaxY, localMaxZ,
                aabbMinX, aabbMinY, aabbMinZ, aabbMaxX, aabbMaxY, aabbMaxZ,
                currCamIntX, currCamIntY, currCamIntZ, currCamFracX, currCamFracY, currCamFracZ,
                currViewProj, DEFAULT_HIZ_EXPAND_MARGIN, nearPlane, DEFAULT_DEPTH_BIAS, reverseZ,
                hizW, hizH, currOpaqueHiZ
        );
        return new TwoPhaseResult(false, true, passP2);
    }

    public record TwoPhaseResult(
            boolean drawnInPhase1,
            boolean queuedForPhase2,
            boolean drawnInPhase2
    ) {
        public boolean drawnInFrame() {
            return drawnInPhase1 || drawnInPhase2;
        }
    }

    /**
     * Builds a conservative NPOT Hi-Z pyramid identical to {@code native/shaders/hiz_downsample.comp}
     * (min reduction for reverse-Z, max reduction for standard-Z, extra odd-dimension texel sampling).
     */
    public static float[][] buildConservativeHiZPyramid(float[] depthMip0, int width, int height, boolean reverseZ) {
        int mipCount = computeMipCount(width, height);
        float[][] pyramid = new float[mipCount][];
        pyramid[0] = depthMip0.clone();

        int srcW = width;
        int srcH = height;
        for (int m = 1; m < mipCount; m++) {
            int dstW = Math.max(1, srcW >> 1);
            int dstH = Math.max(1, srcH >> 1);
            float[] src = pyramid[m - 1];
            float[] dst = new float[dstW * dstH];
            boolean oddX = (srcW & 1) != 0 && srcW > 1;
            boolean oddY = (srcH & 1) != 0 && srcH > 1;

            for (int y = 0; y < dstH; y++) {
                int sy = y << 1;
                int sy1 = Math.min(sy + 1, srcH - 1);
                boolean extraY = oddY && (y == dstH - 1);
                int sy2 = Math.min(sy + 2, srcH - 1);

                for (int x = 0; x < dstW; x++) {
                    int sx = x << 1;
                    int sx1 = Math.min(sx + 1, srcW - 1);
                    boolean extraX = oddX && (x == dstW - 1);
                    int sx2 = Math.min(sx + 2, srcW - 1);

                    float d00 = src[sy * srcW + sx];
                    float d10 = src[sy * srcW + sx1];
                    float d01 = src[sy1 * srcW + sx];
                    float d11 = src[sy1 * srcW + sx1];
                    float d = reduceDepth(reduceDepth(d00, d10, reverseZ), reduceDepth(d01, d11, reverseZ), reverseZ);

                    if (extraX) {
                        d = reduceDepth(d, src[sy * srcW + sx2], reverseZ);
                        d = reduceDepth(d, src[sy1 * srcW + sx2], reverseZ);
                    }
                    if (extraY) {
                        d = reduceDepth(d, src[sy2 * srcW + sx], reverseZ);
                        d = reduceDepth(d, src[sy2 * srcW + sx1], reverseZ);
                        if (extraX) {
                            d = reduceDepth(d, src[sy2 * srcW + sx2], reverseZ);
                        }
                    }
                    dst[y * dstW + x] = d;
                }
            }
            pyramid[m] = dst;
            srcW = dstW;
            srcH = dstH;
        }
        return pyramid;
    }

    public static int computeMipCount(int width, int height) {
        int m = Math.max(width, height);
        int count = 1;
        while (m > 1) {
            m >>= 1;
            count++;
        }
        return count;
    }

    /**
     * Exact Java mirror of {@code gd_calc_hiz_dims} in {@code native/src/vk_gpu_driven.c}:
     * halves {@code (depthWidth, depthHeight)} until both dimensions are {@code <= MAX_HIZ_DIM}
     * (512), preventing full-Retina 12-mip Hi-Z compute overhead while preserving chunk-level
     * occlusion precision.
     */
    public static int computeHiZWidth(int depthWidth, int depthHeight) {
        if (depthWidth <= 0 || depthHeight <= 0) {
            return 0;
        }
        int w = depthWidth;
        int h = depthHeight;
        while ((w > MAX_HIZ_DIM || h > MAX_HIZ_DIM) && (w > 1 || h > 1)) {
            w = (w > 1) ? (w >>> 1) : 1;
            h = (h > 1) ? (h >>> 1) : 1;
        }
        return w;
    }

    public static int computeHiZHeight(int depthWidth, int depthHeight) {
        if (depthWidth <= 0 || depthHeight <= 0) {
            return 0;
        }
        int w = depthWidth;
        int h = depthHeight;
        while ((w > MAX_HIZ_DIM || h > MAX_HIZ_DIM) && (w > 1 || h > 1)) {
            w = (w > 1) ? (w >>> 1) : 1;
            h = (h > 1) ? (h >>> 1) : 1;
        }
        return h;
    }

    /**
     * Exact CPU mirror of the conservative rational-interval mip-0 reduction in
     * {@code native/shaders/hiz_downsample.comp}.
     */
    public static float[] reduceDepthToHiZMip0(
            float[] srcDepth,
            int srcW,
            int srcH,
            int dstW,
            int dstH,
            boolean reverseZ
    ) {
        float[] dst = new float[dstW * dstH];
        int maxX = srcW - 1;
        int maxY = srcH - 1;
        for (int gy = 0; gy < dstH; gy++) {
            int y0 = (int) (((long) gy * srcH) / dstH);
            int y1 = Math.min(maxY, (int) ((((long) (gy + 1) * srcH + dstH - 1L) / dstH) - 1L));
            int dstRow = gy * dstW;
            for (int gx = 0; gx < dstW; gx++) {
                int x0 = (int) (((long) gx * srcW) / dstW);
                int x1 = Math.min(maxX, (int) ((((long) (gx + 1) * srcW + dstW - 1L) / dstW) - 1L));
                float acc = reverseZ ? 1.0f : 0.0f;
                for (int sy = y0; sy <= y1; sy++) {
                    int srcRow = sy * srcW;
                    for (int sx = x0; sx <= x1; sx++) {
                        acc = reduceDepth(acc, clamp01(srcDepth[srcRow + sx]), reverseZ);
                    }
                }
                dst[dstRow + gx] = acc;
            }
        }
        return dst;
    }

    /**
     * Exact CPU mirror of the in-section contiguous slice coalescer in {@code gpu_driven_cull.comp}.
     */
    public static int coalesceSectionSlices(
            int baseVertex,
            long facingList,
            int[] sliceVertexCounts7,
            int visibleFacings,
            int[] outIndexCounts4,
            int[] outVertexOffsets4
    ) {
        int emitCount = 0;
        int curVertex = baseVertex;
        int runVertices = 0;
        boolean inRun = false;

        for (int s = 0; s <= 7; s++) {
            boolean sliceVis = false;
            int vc = 0;
            if (s < 7) {
                vc = sliceVertexCounts7[s];
                if (vc > 0) {
                    int facing = (int) ((facingList >>> (s * 8)) & 0xFFL);
                    sliceVis = ((visibleFacings >>> facing) & 1) != 0;
                }
            }

            if (!sliceVis) {
                if (inRun) {
                    if (s < 7 && vc == 0) {
                        continue;
                    }
                    if (emitCount < 4) {
                        outIndexCounts4[emitCount] = (runVertices >>> 2) * 6;
                        outVertexOffsets4[emitCount] = curVertex;
                        emitCount++;
                    }
                    curVertex += runVertices;
                    runVertices = 0;
                }
                curVertex += vc;
            } else {
                runVertices += vc;
            }
            inRun = sliceVis;
        }
        return emitCount;
    }

    /**
     * Exact CPU simulation of the uniform-control-flow bounded-32-iter subgroup compaction loop in
     * {@code gpu_driven_cull.comp}.
     */
    public static CompactionResult simulateSubgroupCompaction(
            int[] laneBuckets,
            int[] laneEmitCounts,
            int subgroupSize,
            int maxDrawsPerBucket
    ) {
        int n = laneBuckets.length;
        int[] drawCounts = new int[MAX_BUCKETS];
        int[] laneBaseOut = new int[n];
        int atomicOps = 0;

        for (int sgStart = 0; sgStart < n; sgStart += subgroupSize) {
            int sgLen = Math.min(subgroupSize, n - sgStart);
            boolean[] pending = new boolean[sgLen];
            for (int l = 0; l < sgLen; l++) {
                pending[l] = laneEmitCounts[sgStart + l] > 0;
            }

            for (int iter = 0; iter < 32; iter++) {
                boolean anyPending = false;
                int targetBucket = Integer.MAX_VALUE;
                for (int l = 0; l < sgLen; l++) {
                    if (pending[l]) {
                        anyPending = true;
                        int b = laneBuckets[sgStart + l];
                        if (Integer.compareUnsigned(b, targetBucket) < 0) {
                            targetBucket = b;
                        }
                    }
                }
                if (!anyPending) {
                    break;
                }

                int totalEmit = 0;
                int[] laneOff = new int[sgLen];
                for (int l = 0; l < sgLen; l++) {
                    laneOff[l] = totalEmit;
                    if (pending[l] && laneBuckets[sgStart + l] == targetBucket) {
                        totalEmit += laneEmitCounts[sgStart + l];
                    }
                }

                int groupBase = drawCounts[targetBucket];
                drawCounts[targetBucket] = groupBase + totalEmit;
                atomicOps++;

                for (int l = 0; l < sgLen; l++) {
                    if (pending[l] && laneBuckets[sgStart + l] == targetBucket) {
                        laneBaseOut[sgStart + l] = groupBase + laneOff[l];
                        pending[l] = false;
                    }
                }
            }
        }

        int[] clampedDrawCounts = new int[MAX_BUCKETS];
        for (int b = 0; b < MAX_BUCKETS; b++) {
            clampedDrawCounts[b] = Math.min(drawCounts[b], maxDrawsPerBucket);
        }
        return new CompactionResult(drawCounts, clampedDrawCounts, laneBaseOut, atomicOps);
    }

    /**
     * Helper to rasterize an opaque box's frontmost depth into a software depth buffer for
     * deterministic end-to-end two-phase Hi-Z tests (supports standard-Z and reverse-Z).
     */
    public static void rasterizeOpaqueBoxDepth(
            float[] depthBuf,
            int w,
            int h,
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ,
            Matrix4fc viewProj,
            boolean reverseZ
    ) {
        float ndcMinX = 1e9f, ndcMinY = 1e9f;
        float ndcMaxX = -1e9f, ndcMaxY = -1e9f;
        float farCornerZ = reverseZ ? 1.0f : 0.0f;
        List<Float> zs = new ArrayList<>(8);

        for (int i = 0; i < 8; i++) {
            float cx = ((i & 1) != 0) ? maxX : minX;
            float cy = ((i & 2) != 0) ? maxY : minY;
            float cz = ((i & 4) != 0) ? maxZ : minZ;

            float clipX = viewProj.m00() * cx + viewProj.m10() * cy + viewProj.m20() * cz + viewProj.m30();
            float clipY = viewProj.m01() * cx + viewProj.m11() * cy + viewProj.m21() * cz + viewProj.m31();
            float clipZ = viewProj.m02() * cx + viewProj.m12() * cy + viewProj.m22() * cz + viewProj.m32();
            float clipW = viewProj.m03() * cx + viewProj.m13() * cy + viewProj.m23() * cz + viewProj.m33();
            if (clipW <= 1e-4f) {
                continue;
            }
            float invW = 1.0f / clipW;
            float nx = clipX * invW;
            float ny = clipY * invW;
            float nz = clamp01(clipZ * invW);
            ndcMinX = Math.min(ndcMinX, nx);
            ndcMinY = Math.min(ndcMinY, ny);
            ndcMaxX = Math.max(ndcMaxX, nx);
            ndcMaxY = Math.max(ndcMaxY, ny);
            zs.add(nz);
            farCornerZ = reverseZ ? Math.min(farCornerZ, nz) : Math.max(farCornerZ, nz);
        }
        if (zs.isEmpty()) {
            return;
        }
        int x0 = clampInt((int) Math.floor((ndcMinX * 0.5f + 0.5f) * w), 0, w - 1);
        int y0 = clampInt((int) Math.floor((ndcMinY * 0.5f + 0.5f) * h), 0, h - 1);
        int x1 = clampInt((int) Math.ceil((ndcMaxX * 0.5f + 0.5f) * w) - 1, 0, w - 1);
        int y1 = clampInt((int) Math.ceil((ndcMaxY * 0.5f + 0.5f) * h) - 1, 0, h - 1);
        for (int y = y0; y <= y1; y++) {
            int row = y * w;
            for (int x = x0; x <= x1; x++) {
                float cur = depthBuf[row + x];
                depthBuf[row + x] = reverseZ ? Math.max(cur, farCornerZ) : Math.min(cur, farCornerZ);
            }
        }
    }

    public record CompactionResult(
            int[] rawDrawCounts,
            int[] clampedDrawCounts,
            int[] laneBaseOffsets,
            int atomicAddCount
    ) {}

    private static float reduceDepth(float a, float b, boolean reverseZ) {
        return reverseZ ? Math.min(a, b) : Math.max(a, b);
    }

    private static int clampInt(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    private static float clamp01(float v) {
        if (v <= 0.0f) return 0.0f;
        if (v >= 1.0f) return 1.0f;
        return v;
    }
}
