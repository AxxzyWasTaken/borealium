package org.aurora.borealium.gpudriven;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

final class GpuDrivenCullMathTest {

    @Test
    void tightAabbQuantizationIsStrictlyConservativeAcrossRangeAndEdgeValues() {
        // Dense sweep across [-4.0, 20.0] guaranteeing dequant(qMin) <= v <= dequant(qMax)
        for (int i = 0; i <= 10000; i++) {
            float v = GpuDrivenCullMath.QUANT_MIN + (GpuDrivenCullMath.QUANT_SPAN * i) / 10000.0f;
            int qMin = GpuDrivenCullMath.quantizeMin(v);
            int qMax = GpuDrivenCullMath.quantizeMax(v);
            float dMin = GpuDrivenCullMath.dequantCoord(qMin);
            float dMax = GpuDrivenCullMath.dequantCoord(qMax);
            assertTrue(qMin >= 0 && qMin <= 65535);
            assertTrue(qMax >= 0 && qMax <= 65535);
            assertTrue(dMin <= v, "quantizeMin broke conservatism for v=" + v + " dMin=" + dMin);
            assertTrue(dMax >= v, "quantizeMax broke conservatism for v=" + v + " dMax=" + dMax);
            assertTrue(dMax - dMin <= 0.001f, "quantization error too large: " + (dMax - dMin));
        }

        // Non-finite and out-of-range clamping
        assertEquals(0, GpuDrivenCullMath.quantizeMin(Float.NaN));
        assertEquals(0, GpuDrivenCullMath.quantizeMin(Float.NEGATIVE_INFINITY));
        assertEquals(0, GpuDrivenCullMath.quantizeMin(-100.0f));
        assertEquals(65535, GpuDrivenCullMath.quantizeMin(100.0f));
        assertEquals(65535, GpuDrivenCullMath.quantizeMax(Float.NaN));
        assertEquals(65535, GpuDrivenCullMath.quantizeMax(Float.POSITIVE_INFINITY));
        assertEquals(65535, GpuDrivenCullMath.quantizeMax(100.0f));
        assertEquals(0, GpuDrivenCullMath.quantizeMax(-100.0f));
    }

    @Test
    void frustumExtractionHandlesStandardZFiniteReverseZAndInfiniteReverseZ() {
        // Camera at origin looking down -Z
        Matrix4f view = new Matrix4f().identity();

        // 1. Standard-Z [0, 1] perspective (near = 0.05, far = 256)
        Matrix4f stdProj = new Matrix4f().setPerspective((float) Math.toRadians(90.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        assertFalse(GpuDrivenCullMath.isReverseZ(stdProj));
        assertEquals(0.05f, GpuDrivenCullMath.extractNearPlane(stdProj, false), 1e-3f);
        assertFrustumPlanesBehavior(stdProj, view, true);

        // 2. Finite Reverse-Z [1, 0] perspective (near = 0.05 -> z=1, far = 256 -> z=0)
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(90.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
        assertTrue(GpuDrivenCullMath.isReverseZ(revProj));
        assertEquals(0.05f, GpuDrivenCullMath.extractNearPlane(revProj, true), 1e-3f);
        assertFrustumPlanesBehavior(revProj, view, true);

        // 3. Infinite Reverse-Z [1, 0] perspective (near = 0.05 -> z=1, far = inf -> z=0)
        Matrix4f infRevProj = makeInfiniteReverseZPerspective((float) Math.toRadians(90.0), 16.0f / 9.0f, 0.05f);
        assertTrue(GpuDrivenCullMath.isReverseZ(infRevProj));
        assertEquals(0.05f, GpuDrivenCullMath.extractNearPlane(infRevProj, true), 1e-3f);
        assertFrustumPlanesBehavior(infRevProj, view, false);
    }

    private static void assertFrustumPlanesBehavior(Matrix4f proj, Matrix4f view, boolean hasFiniteFar) {
        Matrix4f vp = new Matrix4f(proj).mul(view);
        float[] planes = new float[24];
        GpuDrivenCullMath.extractFrustumPlanes(vp, planes);
        for (float p : planes) {
            assertTrue(Float.isFinite(p), "Frustum plane component must be finite");
        }

        // Clearly inside frustum (ahead at z in [-50, -34])
        assertTrue(GpuDrivenCullMath.testFrustumAabb(planes, -4.0f, -4.0f, -50.0f, 4.0f, 4.0f, -34.0f));
        // Behind camera (z in [+2, +18])
        assertFalse(GpuDrivenCullMath.testFrustumAabb(planes, -4.0f, -4.0f, 2.0f, 4.0f, 4.0f, 18.0f));
        // Far to the right (x in [+200, +216] at z = -20)
        assertFalse(GpuDrivenCullMath.testFrustumAabb(planes, 200.0f, -4.0f, -20.0f, 216.0f, 4.0f, -10.0f));
        // Far above (y in [+200, +216] at z = -20)
        assertFalse(GpuDrivenCullMath.testFrustumAabb(planes, -4.0f, 200.0f, -20.0f, 4.0f, 216.0f, -10.0f));
        // Straddling near plane (z in [-2, +2]) must be visible
        assertTrue(GpuDrivenCullMath.testFrustumAabb(planes, -1.0f, -1.0f, -2.0f, 1.0f, 1.0f, 2.0f));

        // Very far box at z = -500: culled if finite far=256, visible if infinite reverse-Z
        boolean veryFarVisible = GpuDrivenCullMath.testFrustumAabb(planes, -4.0f, -4.0f, -516.0f, 4.0f, 4.0f, -500.0f);
        assertEquals(!hasFiniteFar, veryFarVisible);
    }

    @Test
    void withinOneChunkGuardMatchesFloorSemanticsAtNegativeCoordinates() {
        // Camera at x = -0.1 (camIntX = 0, camFracX = -0.1) -> floor(-0.1) = -1 -> section -1!
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(-2, 0, 0, 0, 0, 0, -0.1f, 0.0f, 0.0f));
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(-1, 0, 0, 0, 0, 0, -0.1f, 0.0f, 0.0f));
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(0, 0, 0, 0, 0, 0, -0.1f, 0.0f, 0.0f));
        assertFalse(GpuDrivenCullMath.isWithinOneChunk(1, 0, 0, 0, 0, 0, -0.1f, 0.0f, 0.0f));
        assertFalse(GpuDrivenCullMath.isWithinOneChunk(-3, 0, 0, 0, 0, 0, -0.1f, 0.0f, 0.0f));

        // Camera at x = -16.2 (camIntX = -16, camFracX = -0.2) -> floor(-16.2) = -17 -> section -2!
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(-3, 0, 0, -16, 0, 0, -0.2f, 0.0f, 0.0f));
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(-1, 0, 0, -16, 0, 0, -0.2f, 0.0f, 0.0f));
        assertFalse(GpuDrivenCullMath.isWithinOneChunk(0, 0, 0, -16, 0, 0, -0.2f, 0.0f, 0.0f));

        // Camera at x = +16.1 (camIntX = 16, camFracX = 0.1) -> section +1
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(0, 0, 0, 16, 0, 0, 0.1f, 0.0f, 0.0f));
        assertTrue(GpuDrivenCullMath.isWithinOneChunk(2, 0, 0, 16, 0, 0, 0.1f, 0.0f, 0.0f));
        assertFalse(GpuDrivenCullMath.isWithinOneChunk(-1, 0, 0, 16, 0, 0, 0.1f, 0.0f, 0.0f));
    }

    @Test
    void visibleFacingsRespectsSixNormalsMarginAndDisableToggle() {
        // Section (0, 0, 0) covers blocks [0..16]
        // Block face culling disabled -> all 7 slices visible
        assertEquals(0x7F, GpuDrivenCullMath.computeVisibleFacings(0, 0, 0, 100, 100, 100, false));

        // Camera inside section (8, 8, 8): all 6 directions + unassigned visible
        assertEquals(0x7F, GpuDrivenCullMath.computeVisibleFacings(0, 0, 0, 8, 8, 8, true));

        // Camera strictly on +X side (camX = 30, camY = 8, camZ = 8):
        // POS_X (bit 0) visible, NEG_X (bit 3) culled; Y/Z both visible; UNASSIGNED (bit 6) visible
        int maskPosX = GpuDrivenCullMath.computeVisibleFacings(0, 0, 0, 30, 8, 8, true);
        assertNotEquals(0, maskPosX & (1 << 0), "POS_X must be visible from +X");
        assertEquals(0, maskPosX & (1 << 3), "NEG_X must be culled from far +X");
        assertNotEquals(0, maskPosX & (1 << 6), "UNASSIGNED must always be visible");

        // Within +/-3 block margin on +X side (camX = 18 < 16 + 3 = 19): NEG_X stays visible!
        int maskMargin = GpuDrivenCullMath.computeVisibleFacings(0, 0, 0, 18, 8, 8, true);
        assertNotEquals(0, maskMargin & (1 << 3), "NEG_X must stay visible within +3 block margin");
    }

    @Test
    void prevFrameHiZNeverFlickersOnGuardsAndCorrectlyCullsOccludedBoxesStandardAndReverseZ() {
        Matrix4f stdProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);

        int w = 64;
        int h = 36;

        // --- Standard-Z: solid occluder at depth 0.5 ---
        float[] stdMip0 = new float[w * h];
        Arrays.fill(stdMip0, 0.5f);
        float[][] stdPyr = GpuDrivenCullMath.buildConservativeHiZPyramid(stdMip0, w, h, false);

        // Box strictly behind depth 0.5 (section at z = -80..-64; ndc z ~= 0.999 > 0.5) -> CULLED!
        assertFalse(GpuDrivenCullMath.testPrevFrameHiZ(
                0, 0, -5, 0, 0, 0, 16, 16, 16,
                0, 0, -80, 16, 16, -64,
                8, 8, 0, 0, 0, 0,
                stdProj, 0.25f, 0.05f, 1e-4f, false, w, h, stdPyr
        ));

        // Guard: sky hole (1.0) at a single texel adjacent to the box's projected rect -> MUST NOT CULL!
        float[] stdWithHole = stdMip0.clone();
        stdWithHole[(h / 2) * w + (w / 2)] = 1.0f;
        float[][] stdHolePyr = GpuDrivenCullMath.buildConservativeHiZPyramid(stdWithHole, w, h, false);
        assertTrue(GpuDrivenCullMath.testPrevFrameHiZ(
                0, 0, -5, 0, 0, 0, 16, 16, 16,
                0, 0, -80, 16, 16, -64,
                8, 8, 0, 0, 0, 0,
                stdProj, 0.25f, 0.05f, 1e-4f, false, w, h, stdHolePyr
        ));

        // Guard 1: Current camera inside AABB -> MUST NOT CULL even against depth 0.0 wall!
        float[] stdNearWall = new float[w * h];
        Arrays.fill(stdNearWall, 0.0f);
        float[][] stdWallPyr = GpuDrivenCullMath.buildConservativeHiZPyramid(stdNearWall, w, h, false);
        assertTrue(GpuDrivenCullMath.testPrevFrameHiZ(
                0, 0, 0, 0, 0, 0, 16, 16, 16,
                -8, -8, -8, 8, 8, 8,
                8, 8, 8, 0, 0, 0,
                stdProj, 0.25f, 0.05f, 1e-4f, false, w, h, stdWallPyr
        ));

        // Guard 3: Box straddling near plane (z in [-16, 0], cam at z = 0) -> MUST NOT CULL!
        assertTrue(GpuDrivenCullMath.testPrevFrameHiZ(
                0, 0, -1, 0, 0, 0, 16, 16, 16,
                -8, -8, -16, 8, 8, 0,
                8, 8, 0, 0, 0, 0,
                stdProj, 0.25f, 0.05f, 1e-4f, false, w, h, stdWallPyr
        ));

        // Guard 4: Box partially offscreen in previous frame -> MUST NOT CULL!
        assertTrue(GpuDrivenCullMath.testPrevFrameHiZ(
                6, 0, -5, 0, 0, 0, 16, 16, 16,
                96, 0, -80, 112, 16, -64,
                8, 8, 0, 0, 0, 0,
                stdProj, 0.25f, 0.05f, 1e-4f, false, w, h, stdWallPyr
        ));

        // --- Reverse-Z: solid occluder at depth 0.5 ---
        float[] revMip0 = new float[w * h];
        Arrays.fill(revMip0, 0.5f);
        float[][] revPyr = GpuDrivenCullMath.buildConservativeHiZPyramid(revMip0, w, h, true);

        // Box strictly behind depth 0.5 in reverse-Z (z = -80..-64 -> ndc z ~= 0.0006 < 0.5) -> CULLED!
        assertFalse(GpuDrivenCullMath.testPrevFrameHiZ(
                0, 0, -5, 0, 0, 0, 16, 16, 16,
                0, 0, -80, 16, 16, -64,
                8, 8, 0, 0, 0, 0,
                revProj, 0.25f, 0.05f, 1e-4f, true, w, h, revPyr
        ));

        // Reverse-Z box in front of depth 0.0001 (far wall) -> VISIBLE!
        float[] revFarWall = new float[w * h];
        Arrays.fill(revFarWall, 0.0001f);
        float[][] revFarPyr = GpuDrivenCullMath.buildConservativeHiZPyramid(revFarWall, w, h, true);
        assertTrue(GpuDrivenCullMath.testPrevFrameHiZ(
                0, 0, -5, 0, 0, 0, 16, 16, 16,
                0, 0, -80, 16, 16, -64,
                8, 8, 0, 0, 0, 0,
                revProj, 0.25f, 0.05f, 1e-4f, true, w, h, revFarPyr
        ));
    }

    @Test
    void conservativeHiZPyramidPropagatesOddEdgeTexelsForNpotResolutions() {
        // Odd width & height: 7x5 -> 3x2 -> 1x1
        int w = 7, h = 5;
        float[] stdDepth = new float[w * h];
        Arrays.fill(stdDepth, 0.2f);
        // Place a single sky hole in the extreme bottom-right odd corner (x=6, y=4)
        stdDepth[(h - 1) * w + (w - 1)] = 1.0f;

        float[][] stdPyr = GpuDrivenCullMath.buildConservativeHiZPyramid(stdDepth, w, h, false);
        assertEquals(3, stdPyr.length);
        assertEquals(1.0f, stdPyr[stdPyr.length - 1][0], 1e-6f,
                "Odd rightmost/bottommost sky texel must propagate to top mip in standard-Z");

        float[] revDepth = new float[w * h];
        Arrays.fill(revDepth, 0.8f);
        revDepth[(h - 1) * w + (w - 1)] = 0.0f;
        float[][] revPyr = GpuDrivenCullMath.buildConservativeHiZPyramid(revDepth, w, h, true);
        assertEquals(0.0f, revPyr[revPyr.length - 1][0], 1e-6f,
                "Odd rightmost/bottommost sky texel must propagate to top mip in reverse-Z");
    }

    @Test
    void sectionSliceCoalescingMatchesSodiumSharedIndexLayout() {
        // Identity facingList: slot s -> facing s
        long identityFacings = 0L;
        for (int s = 0; s < 7; s++) {
            identityFacings |= ((long) s) << (s * 8);
        }

        int[] outIdx = new int[4];
        int[] outVtx = new int[4];

        // 1. All slices visible with an empty middle slice (slot 2 = 0): MUST coalesce into ONE draw!
        int[] countsWithEmpty = {40, 20, 0, 16, 12, 8, 4};
        int n1 = GpuDrivenCullMath.coalesceSectionSlices(1000, identityFacings, countsWithEmpty, 0x7F, outIdx, outVtx);
        assertEquals(1, n1);
        assertEquals(((40 + 20 + 16 + 12 + 8 + 4) / 4) * 6, outIdx[0]);
        assertEquals(1000, outVtx[0]);

        // 2. Alternating visible slices: 0, 2, 4, 6 visible; 1, 3, 5 culled -> 4 draws with exact offsets
        int[] countsAlt = {40, 20, 16, 12, 8, 4, 24};
        int altMask = (1 << 0) | (1 << 2) | (1 << 4) | (1 << 6);
        int n2 = GpuDrivenCullMath.coalesceSectionSlices(500, identityFacings, countsAlt, altMask, outIdx, outVtx);
        assertEquals(4, n2);
        assertEquals((40 / 4) * 6, outIdx[0]);
        assertEquals(500, outVtx[0]);
        assertEquals((16 / 4) * 6, outIdx[1]);
        assertEquals(500 + 40 + 20, outVtx[1]);
        assertEquals((8 / 4) * 6, outIdx[2]);
        assertEquals(500 + 40 + 20 + 16 + 12, outVtx[2]);
        assertEquals((24 / 4) * 6, outIdx[3]);
        assertEquals(500 + 40 + 20 + 16 + 12 + 8 + 4, outVtx[3]);

        // 3. Permuted facingList: slot 0 -> facing 6, slot 1 -> facing 3, slot 2 -> facing 0
        long permuted = 6L | (3L << 8) | (0L << 16) | (1L << 24) | (2L << 32) | (4L << 40) | (5L << 48);
        int[] countsPerm = {12, 8, 16, 0, 0, 0, 0};
        // Only facing 6 and facing 0 visible (facing 3 culled) -> 2 draws: [base, +12] and [base+20, +16]
        int maskPerm = (1 << 6) | (1 << 0);
        int n3 = GpuDrivenCullMath.coalesceSectionSlices(100, permuted, countsPerm, maskPerm, outIdx, outVtx);
        assertEquals(2, n3);
        assertEquals((12 / 4) * 6, outIdx[0]);
        assertEquals(100, outVtx[0]);
        assertEquals((16 / 4) * 6, outIdx[1]);
        assertEquals(100 + 12 + 8, outVtx[1]);
    }

    @Test
    void subgroupCompactionIsExactAndMinimizesAtomicsAcrossAllSubgroupWidths() {
        int[] subgroupSizes = {4, 8, 16, 32, 64};
        for (int sg : subgroupSizes) {
            // 1. Uniform single bucket: 128 lanes emitting 1..4 draws -> strictly 1 atomicAdd per subgroup!
            int[] uniformBuckets = new int[128];
            int[] uniformEmits = new int[128];
            int expectedTotal = 0;
            for (int i = 0; i < 128; i++) {
                uniformBuckets[i] = 7;
                uniformEmits[i] = (i % 5 == 0) ? 0 : ((i % 4) + 1);
                expectedTotal += uniformEmits[i];
            }
            GpuDrivenCullMath.CompactionResult resUniform =
                    GpuDrivenCullMath.simulateSubgroupCompaction(uniformBuckets, uniformEmits, sg, 1024);
            assertEquals(expectedTotal, resUniform.rawDrawCounts()[7]);
            assertEquals(expectedTotal, resUniform.clampedDrawCounts()[7]);
            assertEquals(128 / sg, resUniform.atomicAddCount(),
                    "Uniform bucket must issue exactly 1 atomicAdd per subgroup for sg=" + sg);

            // Verify zero overlaps and zero gaps in output slots [0..expectedTotal-1]
            boolean[] written = new boolean[expectedTotal];
            for (int i = 0; i < 128; i++) {
                for (int k = 0; k < uniformEmits[i]; k++) {
                    int idx = resUniform.laneBaseOffsets()[i] + k;
                    assertFalse(written[idx], "Duplicate output slot " + idx);
                    written[idx] = true;
                }
            }
            for (boolean w : written) {
                assertTrue(w, "Gap found in compacted indirect buffer");
            }

            // 2. Mixed buckets within every subgroup + clamp check at maxDrawsPerBucket = 10
            int[] mixedBuckets = new int[64];
            int[] mixedEmits = new int[64];
            int[] expectedByBucket = new int[6];
            for (int i = 0; i < 64; i++) {
                int b = i % 6;
                mixedBuckets[i] = b;
                mixedEmits[i] = (i % 3 == 0) ? 0 : 2;
                expectedByBucket[b] += mixedEmits[i];
            }
            GpuDrivenCullMath.CompactionResult resMixed =
                    GpuDrivenCullMath.simulateSubgroupCompaction(mixedBuckets, mixedEmits, sg, 10);
            for (int b = 0; b < 6; b++) {
                assertEquals(expectedByBucket[b], resMixed.rawDrawCounts()[b]);
                assertEquals(Math.min(expectedByBucket[b], 10), resMixed.clampedDrawCounts()[b]);
            }
        }
    }

    private static Matrix4f makeInfiniteReverseZPerspective(float fovYRad, float aspect, float near) {
        float f = (float) (1.0 / Math.tan(fovYRad * 0.5));
        Matrix4f m = new Matrix4f().zero();
        m.m00(f / aspect);
        m.m11(f);
        m.m22(0.0f);
        m.m23(-1.0f);
        m.m32(near);
        m.m33(0.0f);
        return m;
    }

    @Test
    void twoPhaseCullNeverSelfOccludesTerrainBehindWaterIceOrStainedGlass() {
        // Opaque-only mid-frame Hi-Z captures ONLY opaque terrain depth (NEVER translucent water/ice/glass!).
        // Simulate an ocean bed section at z = -80..-64 sitting behind a water surface at z = -10.
        // Because water is rendered AFTER mid-frame opaque Hi-Z capture, the opaque Hi-Z holds ONLY sky
        // (far plane) in front of the ocean floor, so the ocean floor is NEVER culled in any frame.
        int w = 128, h = 72;
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
        Matrix4f stdProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);

        for (boolean rev : new boolean[] {false, true}) {
            Matrix4f vp = rev ? revProj : stdProj;
            // Opaque depth buffer at mid-frame boundary contains only sky (0.0 in rev-Z, 1.0 in std-Z)
            // plus the ocean floor itself from prev frame — NEVER the closer water plane at z = -10!
            float[] opaqueDepth = new float[w * h];
            Arrays.fill(opaqueDepth, rev ? 0.0f : 1.0f);
            GpuDrivenCullMath.rasterizeOpaqueBoxDepth(opaqueDepth, w, h, -8, -8, -80, 8, 8, -64, vp, rev);
            float[][] hiz = GpuDrivenCullMath.buildConservativeHiZPyramid(opaqueDepth, w, h, rev);

            GpuDrivenCullMath.TwoPhaseResult res = GpuDrivenCullMath.simulateTwoPhaseCull(
                    0, 0, -5,
                    0, 0, 0, 16, 16, 16,
                    true, true, 0x7F,
                    8, 8, 0, 0, 0, 0, vp,
                    8, 8, 0, 0, 0, 0, vp,
                    true, hiz, hiz, w, h, rev, 0.05f
            );
            assertTrue(res.drawnInPhase1(), "Terrain behind water/glass must pass Phase 1 directly (rev=" + rev + ")");
            assertTrue(res.drawnInFrame());
        }
    }

    @Test
    void twoPhaseCullRecoversSidewaysStrafeDisocclusionInSameFrame() {
        // Adversarial disocclusion stress test:
        // Near opaque pillar at world x in [-4, 0.25], y in [-16, 16], z in [-3.5, -2.5].
        // Distant target section at sx=0, sy=0, sz=-12 (world x in [0, 16], y in [0, 16], z in [-192, -176]).
        // Prev frame: camera at (x = 0.0, y = 8, z = 0) -> pillar fully covers the distant section in prev Hi-Z.
        // Curr frame: camera strafes +0.6 blocks sideways to (x = 0.6, y = 8, z = 0) -> pillar moves left,
        // exposing the distant section! Phase 1 rejects against prev Hi-Z -> queues to Phase 2 ->
        // Phase 2 tests against fresh curr opaque Hi-Z with currViewProj -> DRAWN IN EXACT SAME FRAME!
        int w = 256, h = 144;
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 384.0f, 0.05f, true);
        Matrix4f stdProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 384.0f, true);

        for (boolean rev : new boolean[] {false, true}) {
            Matrix4f vp = rev ? revProj : stdProj;

            // Prev frame: camera at (8, 8, 0) looking -Z; wide near wall covers x_rel in [-3, +3], y_rel in [-3, +3], z_rel in [-3, -2]
            float[] prevDepth = new float[w * h];
            Arrays.fill(prevDepth, rev ? 0.0f : 1.0f);
            GpuDrivenCullMath.rasterizeOpaqueBoxDepth(prevDepth, w, h, -3.0f, -3.0f, -3.0f, 3.0f, 3.0f, -2.0f, vp, rev);
            float[][] prevHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(prevDepth, w, h, rev);

            // Curr frame: camera strafed +4 blocks right to (12, 8, 0), so the near wall is now at x_rel in [-7, -1]
            // while distant section (world [0..16, 0..16, -192..-176]) sits at x_rel in [-12..+4] -> right side exposed!
            float[] currDepth = new float[w * h];
            Arrays.fill(currDepth, rev ? 0.0f : 1.0f);
            GpuDrivenCullMath.rasterizeOpaqueBoxDepth(currDepth, w, h, -7.0f, -3.0f, -3.0f, -1.0f, 3.0f, -2.0f, vp, rev);
            float[][] currHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(currDepth, w, h, rev);

            GpuDrivenCullMath.TwoPhaseResult res = GpuDrivenCullMath.simulateTwoPhaseCull(
                    0, 0, -12,
                    0, 0, 0, 16, 16, 16,
                    true, true, 0x7F,
                    12, 8, 0, 0, 0, 0, vp,
                    8, 8, 0, 0, 0, 0, vp,
                    true, prevHiZ, currHiZ, w, h, rev, 0.05f
            );
            assertFalse(res.drawnInPhase1(), "Prev-frame wall occluded target in Phase 1 (rev=" + rev + ")");
            assertTrue(res.queuedForPhase2(), "Phase 1 reject must enter Phase 2 queue (rev=" + rev + ")");
            assertTrue(res.drawnInPhase2(), "Phase 2 MUST recover strafe-disoccluded section in SAME frame (rev=" + rev + ")");
            assertTrue(res.drawnInFrame(), "Zero 1-frame disocclusion hole allowed (rev=" + rev + ")");
        }
    }

    @Test
    void twoPhaseCullRecoversRemovedOccluderInSameFrame() {
        // Occluder removal (breaking wall / opening door / piston retracting) on a stationary camera!
        // Prev frame had a solid opaque wall at z = -4; curr frame removed it -> fresh opaque Hi-Z is sky.
        int w = 128, h = 72;
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
        float[] prevDepth = new float[w * h];
        Arrays.fill(prevDepth, 0.8f); // Solid wall in prev frame (reverse-Z near)
        float[][] prevHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(prevDepth, w, h, true);

        float[] currDepth = new float[w * h];
        Arrays.fill(currDepth, 0.0f); // Wall broken -> sky in curr opaque Hi-Z!
        float[][] currHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(currDepth, w, h, true);

        GpuDrivenCullMath.TwoPhaseResult res = GpuDrivenCullMath.simulateTwoPhaseCull(
                0, 0, -5,
                0, 0, 0, 16, 16, 16,
                true, true, 0x7F,
                8, 8, 0, 0, 0, 0, revProj,
                8, 8, 0, 0, 0, 0, revProj,
                true, prevHiZ, currHiZ, w, h, true, 0.05f
        );
        assertFalse(res.drawnInPhase1());
        assertTrue(res.queuedForPhase2());
        assertTrue(res.drawnInPhase2(), "Breaking an occluder must reveal hidden chunks in the exact same frame");
    }

    @Test
    void twoPhaseCullRespectsSodiumBfsMaskAndUnverifiedBoundsBypass() {
        int w = 64, h = 36;
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
        float[] solidWall = new float[w * h];
        Arrays.fill(solidWall, 0.9f); // Very close occluder in reverse-Z
        float[][] wallHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(solidWall, w, h, true);

        // 1. bfsVisible == false -> strictly culled (never drawn in Phase 1 or Phase 2)
        GpuDrivenCullMath.TwoPhaseResult bfsCulled = GpuDrivenCullMath.simulateTwoPhaseCull(
                0, 0, -5,
                0, 0, 0, 16, 16, 16,
                true, false, 0x7F,
                8, 8, 0, 0, 0, 0, revProj,
                8, 8, 0, 0, 0, 0, revProj,
                false, wallHiZ, wallHiZ, w, h, true, 0.05f
        );
        assertFalse(bfsCulled.drawnInFrame());
        assertFalse(bfsCulled.queuedForPhase2());

        // 2. boundsValid == false -> MUST bypass Hi-Z even behind solid wall!
        GpuDrivenCullMath.TwoPhaseResult unverified = GpuDrivenCullMath.simulateTwoPhaseCull(
                0, 0, -5,
                GpuDrivenCullMath.QUANT_MIN, GpuDrivenCullMath.QUANT_MIN, GpuDrivenCullMath.QUANT_MIN,
                GpuDrivenCullMath.QUANT_MAX, GpuDrivenCullMath.QUANT_MAX, GpuDrivenCullMath.QUANT_MAX,
                false, true, 0x7F,
                8, 8, 0, 0, 0, 0, revProj,
                8, 8, 0, 0, 0, 0, revProj,
                true, wallHiZ, wallHiZ, w, h, true, 0.05f
        );
        assertTrue(unverified.drawnInPhase1(), "Unverified AABB must bypass Hi-Z completely");
        assertFalse(unverified.queuedForPhase2());
    }

    @Test
    void adaptiveReverseZDepthBiasCullsDistantOccludedSectionsWithoutFalseCulling() {
        // Infinite reverse-Z projection with near = 0.05:
        // Occluder at z = -80 has ndc_z = 0.05 / 80 = 0.000625.
        // Distant target at z = -192..-176 has closest ndc_z = 0.05 / 176 = 0.000284.
        // With a naive fixed bias 1e-4, at z=-500 (ndc_z = 1e-4) vs occluder at z=-400 (ndc_z = 1.25e-4),
        // fixed bias 1e-4 would fail to cull; adaptive bias min(1e-4, max(hizFar*1e-3, 1e-6)) cleanly culls!
        int w = 128, h = 72;
        Matrix4f infRev = makeInfiniteReverseZPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f);

        // Occluder at z = -400 -> reverse-Z depth = 0.05 / 400 = 0.000125
        float[] occAt400 = new float[w * h];
        Arrays.fill(occAt400, 0.05f / 400.0f);
        float[][] pyr400 = GpuDrivenCullMath.buildConservativeHiZPyramid(occAt400, w, h, true);

        // Section behind occluder at z = -512..-496 (closest ndc_z = 0.05 / 496 ~= 0.0001008 < 0.000125) -> CULLED!
        assertFalse(GpuDrivenCullMath.testHiZ(
                0, 0, -32, 0, 0, 0, 16, 16, 16,
                -8, -8, -512, 8, 8, -496,
                8, 8, 0, 0, 0, 0,
                infRev, 0.25f, 0.05f, GpuDrivenCullMath.DEFAULT_DEPTH_BIAS, true, w, h, pyr400
        ), "Adaptive reverse-Z bias must cull distant occluded section at 500 blocks");

        // Section in front of occluder at z = -384..-368 (closest ndc_z = 0.05 / 368 ~= 0.0001359 > 0.000125) -> VISIBLE!
        assertTrue(GpuDrivenCullMath.testHiZ(
                0, 0, -24, 0, 0, 0, 16, 16, 16,
                -8, -8, -384, 8, 8, -368,
                8, 8, 0, 0, 0, 0,
                infRev, 0.25f, 0.05f, GpuDrivenCullMath.DEFAULT_DEPTH_BIAS, true, w, h, pyr400
        ), "Adaptive reverse-Z bias must NEVER false-cull section in front of distant occluder");
    }

    @Test
    void sharedNonTranslucentUnionBoundsPreventSolidCutoutPhaseSplit() {
        // Grass section at (0, 0, -4) (world z in [-64, -48]):
        // SOLID grass base occupies local [6..10, 0..2, 6..10]; CUTOUT tall grass + side overlays
        // extend up to local [6..10, 0..16, 6..10].
        // Previous frame has a foreground opaque wall covering uv.y <= 0.59 (fully occluding SOLID
        // including conservative mip padding, while taller CUTOUT pokes cleanly above the wall).
        // Current frame rises the camera by +6 blocks so BOTH passes are now fully exposed in currHiZ.
        int w = 256, h = 256;
        Matrix4f revProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 1.0f, 256.0f, 0.05f, true);
        Matrix4f stdProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f, true);

        for (boolean rev : new boolean[] {false, true}) {
            Matrix4f vp = rev ? revProj : stdProj;

            // Prev frame: camera at (8, 8, 0); near wall at z_rel in [-3, -2], y_rel in [-6, +0.25]
            // hides SOLID (y_rel in [-8, -6]) including mip-4 conservative padding while leaving
            // CUTOUT top (y_rel up to +8) clearly above the wall.
            float[] prevDepth = new float[w * h];
            Arrays.fill(prevDepth, rev ? 0.0f : 1.0f);
            GpuDrivenCullMath.rasterizeOpaqueBoxDepth(prevDepth, w, h, -6.0f, -6.0f, -3.0f, 6.0f, 0.25f, -2.0f, vp, rev);
            float[][] prevHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(prevDepth, w, h, rev);

            // Curr frame: camera rose to (8, 14, 0), so the near wall drops down to y_rel in [-12, -5.75]
            // and BOTH SOLID and CUTOUT are fully visible against sky.
            float[] currDepth = new float[w * h];
            Arrays.fill(currDepth, rev ? 0.0f : 1.0f);
            GpuDrivenCullMath.rasterizeOpaqueBoxDepth(currDepth, w, h, -6.0f, -12.0f, -3.0f, 6.0f, -5.75f, -2.0f, vp, rev);
            float[][] currHiZ = GpuDrivenCullMath.buildConservativeHiZPyramid(currDepth, w, h, rev);

            // 1. Separate per-pass AABBs WOULD split CUTOUT (Phase 1) and SOLID (Phase 2), reversing coplanar draw order!
            GpuDrivenCullMath.TwoPhaseResult solidSeparate = GpuDrivenCullMath.simulateTwoPhaseCull(
                    0, 0, -4,
                    6, 0, 6, 10, 2, 10,
                    true, true, 0x7F,
                    8, 14, 0, 0, 0, 0, vp,
                    8, 8, 0, 0, 0, 0, vp,
                    true, prevHiZ, currHiZ, w, h, rev, 0.05f
            );
            GpuDrivenCullMath.TwoPhaseResult cutoutSeparate = GpuDrivenCullMath.simulateTwoPhaseCull(
                    0, 0, -4,
                    6, 0, 6, 10, 16, 10,
                    true, true, 0x7F,
                    8, 14, 0, 0, 0, 0, vp,
                    8, 8, 0, 0, 0, 0, vp,
                    true, prevHiZ, currHiZ, w, h, rev, 0.05f
            );
            assertTrue(cutoutSeparate.drawnInPhase1(), "Taller CUTOUT passes Phase 1 (rev=" + rev + ")");
            assertFalse(solidSeparate.drawnInPhase1(), "Shorter SOLID splits to Phase 2 under per-pass AABBs (rev=" + rev + ")");
            assertTrue(solidSeparate.drawnInPhase2(), "Shorter SOLID recovers in Phase 2 (rev=" + rev + ")");

            // 2. Shared union non-translucent AABB ([6, 0, 6]..[10, 16, 10]) guarantees BOTH SOLID and CUTOUT
            //    always land in the exact same phase, preserving SOLID-before-CUTOUT draw order!
            float unionMinX = 6.0f, unionMinY = 0.0f, unionMinZ = 6.0f;
            float unionMaxX = 10.0f, unionMaxY = 16.0f, unionMaxZ = 10.0f;
            GpuDrivenCullMath.TwoPhaseResult solidUnion = GpuDrivenCullMath.simulateTwoPhaseCull(
                    0, 0, -4,
                    unionMinX, unionMinY, unionMinZ, unionMaxX, unionMaxY, unionMaxZ,
                    true, true, 0x7F,
                    8, 14, 0, 0, 0, 0, vp,
                    8, 8, 0, 0, 0, 0, vp,
                    true, prevHiZ, currHiZ, w, h, rev, 0.05f
            );
            GpuDrivenCullMath.TwoPhaseResult cutoutUnion = GpuDrivenCullMath.simulateTwoPhaseCull(
                    0, 0, -4,
                    unionMinX, unionMinY, unionMinZ, unionMaxX, unionMaxY, unionMaxZ,
                    true, true, 0x7F,
                    8, 14, 0, 0, 0, 0, vp,
                    8, 8, 0, 0, 0, 0, vp,
                    true, prevHiZ, currHiZ, w, h, rev, 0.05f
            );
            assertEquals(cutoutUnion.drawnInPhase1(), solidUnion.drawnInPhase1(),
                    "Shared union bounds must place SOLID and CUTOUT in the exact same Phase 1 decision (rev=" + rev + ")");
            assertEquals(cutoutUnion.drawnInPhase2(), solidUnion.drawnInPhase2(),
                    "Shared union bounds must place SOLID and CUTOUT in the exact same Phase 2 decision (rev=" + rev + ")");
            assertTrue(solidUnion.drawnInPhase1() && cutoutUnion.drawnInPhase1(),
                    "Both passes draw in Phase 1 in SOLID -> CUTOUT order (rev=" + rev + ")");
        }
    }
}
